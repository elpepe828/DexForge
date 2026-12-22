package com.example.engine

import com.android.tools.smali.baksmali.BaksmaliOptions
import com.android.tools.smali.baksmali.Adaptors.ClassDefinition
import com.android.tools.smali.baksmali.formatter.BaksmaliWriter
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.writer.builder.DexBuilder
import com.android.tools.smali.dexlib2.writer.io.FileDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.android.tools.smali.smali.smaliFlexLexer
import com.android.tools.smali.smali.smaliParser
import com.android.tools.smali.smali.smaliTreeWalker
import com.example.model.CompilePatchResult
import com.example.model.DiagnosticSeverity
import com.example.model.EditorDiagnostic
import org.antlr.runtime.CommonTokenStream
import org.antlr.runtime.RecognitionException
import org.antlr.runtime.tree.CommonTree
import org.antlr.runtime.tree.CommonTreeNodeStream
import java.io.File
import java.io.StringReader
import java.io.StringWriter

/**
 * Genuine Smali disassembler (baksmali) and assembler (smali) powered by com.android.tools.smali 3.0.10.
 * Enables full round-trip Smali editing when complex JADX Java output cannot be recompiled cleanly.
 */
object SmaliCompiler {

  fun disassembleClass(classDef: ClassDef): String {
    val options = BaksmaliOptions().apply {
      localsDirective = true
      sequentialLabels = true
      debugInfo = true
      codeOffsets = false
      registerInfo = 0
    }
    val stringWriter = StringWriter(4096)
    BaksmaliWriter(stringWriter, if (options.implicitReferences) classDef.type else null).use { writer ->
      val adaptor = ClassDefinition(options, classDef)
      adaptor.writeTo(writer)
    }
    return stringWriter.toString()
  }

  fun assembleSmaliAndPatchDex(
    workRoot: File,
    targetDexFile: File,
    fullClassName: String,
    smaliSource: String,
  ): CompilePatchResult {
    val logs = mutableListOf<String>()
    val diagnostics = mutableListOf<EditorDiagnostic>()
    val workDir = File(workRoot, "smali_compile_${System.nanoTime()}").apply { mkdirs() }
    val patchDexFile = File(workDir, "smali_patch.dex")
    val mergedDexFile = File(workDir, "smali_merged.dex")

    return try {
      logs += "1/3 Analizando sintaxis Smali..."
      val originalDex = DexFileFactory.loadDexFile(targetDexFile, null)
      val opcodes = originalDex.opcodes ?: Opcodes.getDefault()
      val dexBuilder = DexBuilder(opcodes)

      val reader = StringReader(smaliSource)
      val lexer = smaliFlexLexer(reader, opcodes.api).apply {
        setSourceFile(File("${fullClassName.replace('.', '/')}.smali"))
        setSuppressErrors(true)
      }

      val tokens = CommonTokenStream(lexer)
      val parser = object : smaliParser(tokens) {
        override fun displayRecognitionError(tokenNames: Array<out String>?, e: RecognitionException?) {
          val line = (e?.line ?: 1).coerceAtLeast(1)
          val col = ((e?.charPositionInLine ?: 0) + 1).coerceAtLeast(1)
          val msg = getErrorMessage(e, tokenNames) ?: "Error de sintaxis Smali"
          diagnostics += EditorDiagnostic(line, col, DiagnosticSeverity.ERROR, msg)
        }
      }
      parser.setApiLevel(opcodes.api)
      parser.setAllowOdex(false)
      parser.setVerboseErrors(true)

      val result = parser.smali_file()
      if (parser.numberOfSyntaxErrors > 0 || lexer.numberOfSyntaxErrors > 0 || diagnostics.isNotEmpty()) {
        diagnostics.forEach { logs += "[Línea ${it.line}] ${it.message}" }
        return CompilePatchResult(
          success = false,
          diagnostics = diagnostics.ifEmpty {
            listOf(EditorDiagnostic(1, 1, DiagnosticSeverity.ERROR, "Error de sintaxis Smali"))
          },
          logs = logs,
        )
      }

      logs += "2/3 Ensamblando bytecode DEX con smaliTreeWalker..."
      val tree = result.tree as CommonTree
      val treeStream = CommonTreeNodeStream(tree)
      treeStream.tokenStream = tokens

      val walker = object : smaliTreeWalker(treeStream) {
        override fun displayRecognitionError(tokenNames: Array<out String>?, e: RecognitionException?) {
          val line = (e?.line ?: 1).coerceAtLeast(1)
          val col = ((e?.charPositionInLine ?: 0) + 1).coerceAtLeast(1)
          val msg = getErrorMessage(e, tokenNames) ?: "Error ensamblando Smali"
          diagnostics += EditorDiagnostic(line, col, DiagnosticSeverity.ERROR, msg)
        }
      }
      walker.setApiLevel(opcodes.api)
      walker.setDexBuilder(dexBuilder)
      walker.smali_file()

      if (walker.numberOfSyntaxErrors > 0 || diagnostics.isNotEmpty()) {
        diagnostics.forEach { logs += "[Línea ${it.line}] ${it.message}" }
        return CompilePatchResult(
          success = false,
          diagnostics = diagnostics.ifEmpty {
            listOf(EditorDiagnostic(1, 1, DiagnosticSeverity.ERROR, "Error ensamblando instrucciones Smali"))
          },
          logs = logs,
        )
      }

      dexBuilder.writeTo(FileDataStore(patchDexFile))

      logs += "3/3 Fusionando clase Smali en ${targetDexFile.name}..."
      val patchDex = DexFileFactory.loadDexFile(patchDexFile, null)
      val patchTypes = patchDex.classes.map { it.type }.toSet()
      val targetDescriptor = "L${fullClassName.replace('.', '/')};"

      if (patchTypes.isEmpty()) {
        return CompilePatchResult(
          success = false,
          diagnostics = listOf(EditorDiagnostic(1, 1, DiagnosticSeverity.ERROR, "Smali no generó ninguna clase DEX")),
          logs = logs,
        )
      }

      val dexPool = DexPool(opcodes)
      for (origCls in originalDex.classes) {
        if (origCls.type in patchTypes || origCls.type == targetDescriptor) continue
        dexPool.internClass(origCls)
      }
      for (patchedCls in patchDex.classes) {
        dexPool.internClass(patchedCls)
      }
      dexPool.writeTo(FileDataStore(mergedDexFile))
      mergedDexFile.copyTo(targetDexFile, overwrite = true)

      logs += "¡Smali ensamblado y parcheado en ${targetDexFile.name}!"
      CompilePatchResult(
        success = true,
        diagnostics = emptyList(),
        logs = logs,
        updatedDexFilePath = targetDexFile.absolutePath,
        compiledClassesCount = patchDex.classes.size,
      )
    } catch (t: Throwable) {
      val msg = "${t::class.java.simpleName}: ${t.message ?: "Error ensamblando Smali"}"
      logs += msg
      CompilePatchResult(
        success = false,
        diagnostics = listOf(EditorDiagnostic(1, 1, DiagnosticSeverity.ERROR, msg)),
        logs = logs,
      )
    } finally {
      runCatching { workDir.deleteRecursively() }
    }
  }
}
