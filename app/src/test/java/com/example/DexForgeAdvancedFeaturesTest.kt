package com.example

import com.example.engine.ApkArchiveEngine
import com.example.engine.AxmlDecoder
import com.example.engine.CodeDiff
import com.example.engine.DiffLineKind
import com.example.engine.JavaDecompilerEngine
import com.example.engine.JavaToDexCompiler
import com.example.engine.MappingStore
import com.example.engine.SmaliCompiler
import com.example.engine.X509CertGenerator
import com.example.model.DeobfuscationSuggestion
import com.example.model.DeobfuscationSymbolKind
import com.example.model.DexClassInfo
import com.example.model.DexReferenceKind
import com.example.model.DexSearchScope
import com.example.model.KeystoreProfile
import com.example.ui.components.searchDexClasses
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DexForgeAdvancedFeaturesTest {

  @Test
  fun codeDiff_detectsAddedRemovedAndNoChanges() {
    val identical = CodeDiff.computeUnifiedDiff("a\nb\nc", "a\nb\nc")
    assertEquals(0, identical.addedCount)
    assertEquals(0, identical.removedCount)
    assertTrue(identical.lines.isEmpty())

    val changed = CodeDiff.computeUnifiedDiff(
      before = "line1\nline2\noldValue = 1;\nline4",
      after = "line1\nline2\nnewValue = 2;\nextraLine();\nline4",
      contextLines = 1,
    )
    assertEquals(2, changed.addedCount)
    assertEquals(1, changed.removedCount)
    assertTrue(changed.lines.any { it.kind == DiffLineKind.REMOVED && it.text.contains("oldValue") })
    assertTrue(changed.lines.any { it.kind == DiffLineKind.ADDED && it.text.contains("newValue") })
    assertTrue(changed.lines.any { it.kind == DiffLineKind.CONTEXT && it.text == "line2" })
  }

  @Test
  fun mappingStore_persistsParsesAndAppliesRenames() {
    val dir = createTempDirectory("mapping_test").toFile()
    try {
      val sampleMapping = """
        # ProGuard mapping
        p000a.C0001a -> com.demo.CartCalculator:
            java.lang.String f1a -> discountCode
            int m2b(int) -> applyDiscount
      """.trimIndent()

      val parsed = MappingStore.parseMappingText(sampleMapping)
      assertEquals(1, parsed.size)
      assertEquals(3, MappingStore.totalSymbolCount(parsed))

      MappingStore.save(dir, "demo_apk", parsed)
      val reloaded = MappingStore.load(dir, "demo_apk")
      assertEquals(3, MappingStore.totalSymbolCount(reloaded))

      val rawJava = """
        package p000a;
        public class C0001a {
            private String f1a = "SAVE10";
            public int m2b(int total) {
                return total - 10;
            }
        }
      """.trimIndent()
      val applied = MappingStore.applyMappingsToJava(
        fullClassName = "p000a.C0001a",
        simpleClassName = "C0001a",
        javaSource = rawJava,
        mappings = reloaded,
      )
      assertTrue(applied.contains("discountCode"))
      assertTrue(applied.contains("applyDiscount"))

      val updated = MappingStore.recordSuggestions(
        storageDir = dir,
        targetKey = "demo_apk",
        fullClassName = "p000a.C0001a",
        simpleClassName = "C0001a",
        suggestions = listOf(
          DeobfuscationSuggestion("f2b", "minOrderAmount", DeobfuscationSymbolKind.FIELD, "Threshold")
        ),
      )
      assertEquals(4, MappingStore.totalSymbolCount(updated))
      val hint = MappingStore.formatRelatedMappingsHint(updated, "com.demo.OtherClass")
      assertTrue(hint.contains("discountCode"))
      assertTrue(hint.contains("minOrderAmount"))
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun searchDexClasses_matchesFieldsScope() {
    val classes = listOf(
      DexClassInfo(
        fullName = "com.app.Config",
        packageName = "com.app",
        simpleName = "Config",
        dexEntryName = "classes.dex",
        methodCount = 1,
        fieldCount = 2,
        isInterface = false,
        isEnum = false,
        methodNames = listOf("init"),
        fieldNames = listOf("apiBaseUrl", "maxRetries"),
      ),
      DexClassInfo(
        fullName = "com.app.Helper",
        packageName = "com.app",
        simpleName = "Helper",
        dexEntryName = "classes.dex",
        methodCount = 1,
        fieldCount = 1,
        isInterface = false,
        isEnum = false,
        methodNames = listOf("run"),
        fieldNames = listOf("isEnabled"),
      ),
    )

    val fieldHits = searchDexClasses(classes, "maxRetries", DexSearchScope.FIELDS)
    assertEquals(1, fieldHits.size)
    assertEquals("Config", fieldHits.first().cls.simpleName)
    assertEquals(listOf("maxRetries"), fieldHits.first().matchedFields)
  }

  @Test
  fun smaliRoundTrip_searchStringsUsages_revert_and_axmlRecompile() {
    val root = createTempDirectory("dexforge_adv_test").toFile()
    try {
      val ksFile = File(root, "test.p12")
      val mat = X509CertGenerator.createPkcs12Keystore(
        outputFile = ksFile,
        alias = "dexforge",
        storePassword = "android",
        keyPassword = "android",
        commonName = "DexForge Test",
        organization = "DexForge",
      )
      val profile = KeystoreProfile(
        id = "test",
        displayName = "Test",
        filePath = ksFile.absolutePath,
        storeType = "PKCS12",
        alias = mat.alias,
        storePassword = "android",
        keyPassword = "android",
        subjectDn = mat.certificate.subjectX500Principal.name,
      )

      val sampleApk = File(root, "sample.apk")
      JavaToDexCompiler.createSampleApk(root, sampleApk, profile)

      // 1. AXML decode -> edit -> encode -> decode round-trip
      val origManifestBytes = ApkArchiveEngine.readArchiveEntryBytes(sampleApk, "AndroidManifest.xml")
      assertTrue(AxmlDecoder.isBinaryXml(origManifestBytes))
      val decodedXml = AxmlDecoder.decode(origManifestBytes)
      assertTrue(decodedXml.contains("DemoSandbox"))
      val editedXml = decodedXml.replace("DemoSandbox", "DexForgeEdited")
      val reencodedBytes = AxmlDecoder.encode(editedXml, origManifestBytes)
      assertTrue(AxmlDecoder.isBinaryXml(reencodedBytes))
      val redecodedXml = AxmlDecoder.decode(reencodedBytes)
      assertTrue(redecodedXml.contains("DexForgeEdited"))

      // 2. ZipAlign verify + align
      val alignedApk = File(root, "aligned.apk")
      val alignReport = ApkArchiveEngine.zipAlignApk(sampleApk, alignedApk)
      assertTrue(alignReport.isAligned4Byte)
      val verifyReport = ApkArchiveEngine.verifyZipAlignment(alignedApk)
      assertTrue(verifyReport.isAligned4Byte)

      // 3. Split APK bundle merge (.xapk)
      val splitApk = File(root, "split_config.arm64.apk")
      val extraDex = File(root, "classes.dex")
      ApkArchiveEngine.extractArchiveEntry(sampleApk, "classes.dex", extraDex)
      ZipOutputStream(FileOutputStream(splitApk)).use { zos ->
        zos.putNextEntry(ZipEntry("classes.dex"))
        zos.write(extraDex.readBytes())
        zos.closeEntry()
        zos.putNextEntry(ZipEntry("assets/split_marker.txt"))
        zos.write("ok".toByteArray())
        zos.closeEntry()
      }
      val bundleFile = File(root, "demo.xapk")
      ZipOutputStream(FileOutputStream(bundleFile)).use { zos ->
        zos.putNextEntry(ZipEntry("base.apk"))
        zos.write(sampleApk.readBytes())
        zos.closeEntry()
        zos.putNextEntry(ZipEntry("split_config.arm64.apk"))
        zos.write(splitApk.readBytes())
        zos.closeEntry()
      }
      val mergedApk = File(root, "merged.apk")
      val mergedCount = ApkArchiveEngine.mergeSplitApkBundle(bundleFile, mergedApk, root)
      assertEquals(2, mergedCount)
      ZipFile(mergedApk).use { zf ->
        assertTrue(zf.getEntry("classes.dex") != null)
        assertTrue(zf.getEntry("classes2.dex") != null)
        assertTrue(zf.getEntry("assets/split_marker.txt") != null)
      }

      // 4. DEX string search, usages, snapshot/revert, cross-class context, and Smali round-trip
      val dexFile = File(root, "work_classes.dex")
      ApkArchiveEngine.extractArchiveEntry(sampleApk, "classes.dex", dexFile)
      JavaDecompilerEngine.openDexSession(root, dexFile, "classes.dex").use { session ->
        val classes = session.listClasses()
        val obfCls = classes.first { it.fullName == "p000a.C0001a" }
        assertTrue(obfCls.fieldNames.contains("f1a"))

        val stringHits = session.searchStrings("SAVE10")
        assertTrue(stringHits.any { it.kind == DexReferenceKind.STRING && it.ownerClassFullName == "p000a.C0001a" })

        val usageHits = session.findUsages("SAVE10")
        assertTrue(usageHits.isNotEmpty())

        val smaliText = session.disassembleClassSummary("p000a.C0001a")
        assertTrue("Expected real baksmali output, got:\n$smaliText", smaliText.contains(".class"))
        assertTrue(smaliText.contains("SAVE10"))

        val relatedCtx = session.buildRelatedClassSignatures(
          fullClassName = "p000a.C0001a",
          javaSource = "public class C0001a { LicenseCalculator c; }",
          mappings = mapOf(
            "com.dexforge.demo.LicenseCalculator" to com.example.engine.ClassSymbolMapping(
              originalClassName = "com.dexforge.demo.LicenseCalculator",
              mappedClassName = "com.dexforge.demo.LicenseVerifier",
            )
          ),
        )
        assertTrue(relatedCtx.contains("LicenseVerifier"))

        // Snapshot before Smali edit
        val origDefs = session.captureClassDefs("p000a.C0001a")
        assertTrue(origDefs.isNotEmpty())

        val editedSmali = smaliText.replace("SAVE10", "VIP20")
        val smaliResult = SmaliCompiler.assembleSmaliAndPatchDex(
          workRoot = root,
          targetDexFile = dexFile,
          fullClassName = "p000a.C0001a",
          smaliSource = editedSmali,
        )
        assertTrue("Smali assemble failed: ${smaliResult.logs} / ${smaliResult.diagnostics}", smaliResult.success)

        session.reloadAfterPatch("p000a.C0001a")
        val afterSmali = session.disassembleClassSummary("p000a.C0001a")
        assertTrue(afterSmali.contains("VIP20"))

        // Revert single class back to original bytecode
        session.restoreClassDefs("p000a.C0001a", origDefs)
        val afterRevert = session.disassembleClassSummary("p000a.C0001a")
        assertTrue(afterRevert.contains("SAVE10"))
        assertFalse(afterRevert.contains("VIP20"))
      }
    } finally {
      root.deleteRecursively()
    }
  }
}
