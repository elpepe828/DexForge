package com.example.engine

import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.DexFile
import com.android.tools.smali.dexlib2.iface.Method
import com.example.model.DexClassInfo
import jadx.api.JadxArgs
import jadx.api.JadxDecompiler
import jadx.api.JavaClass
import jadx.api.impl.InMemoryCodeCache
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

class JavaDecompilerSession(
  private val cacheRoot: File,
  private val dexFile: File,
  private val dexEntryName: String,
) : AutoCloseable {

  private val jadxExecutor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "dexforge-jadx-warmup").apply { isDaemon = true }
  }

  private val lock = Any()
  @Volatile
  private var closed = false

  @Volatile
  private var cachedDexFile: DexFile = DexFileFactory.loadDexFile(dexFile, null)

  @Volatile
  private var cachedClasses: List<DexClassInfo> = buildClassIndex(cachedDexFile)

  @Volatile
  private var jadxSessionDir: File? = null

  @Volatile
  private var jadxFuture: Future<JadxHandle> = startJadxWarmupAsync()

  private val javaCache = ConcurrentHashMap<String, String>()
  private val smaliCache = ConcurrentHashMap<String, String>()

  private class JadxHandle(
    val outDir: File,
    val decompiler: JadxDecompiler,
    val classMap: Map<String, JavaClass>,
  ) : AutoCloseable {
    override fun close() {
      runCatching { decompiler.close() }
      runCatching { outDir.deleteRecursively() }
    }
  }

  private fun startJadxWarmupAsync(): Future<JadxHandle> {
    val snapshotOutDir = File(cacheRoot, "jadx_out_${System.nanoTime()}").apply { mkdirs() }
    jadxSessionDir = snapshotOutDir
    return jadxExecutor.submit<JadxHandle> {
      val args = JadxArgs().apply {
        setInputFile(dexFile)
        outDir = snapshotOutDir
        isSkipResources = true
        isShowInconsistentCode = true
        isDeobfuscationOn = false
        isUseImports = true
        codeCache = InMemoryCodeCache()
        threadsCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
      }
      val decompiler = JadxDecompiler(args)
      decompiler.load()
      val map = decompiler.classes.associateBy { it.fullName }
      JadxHandle(snapshotOutDir, decompiler, map)
    }
  }

  private fun buildClassIndex(loadedDex: DexFile): List<DexClassInfo> {
    val allTypes = HashSet<String>(loadedDex.classes.size)
    for (cls in loadedDex.classes) {
      allTypes += cls.type
    }

    // Collect method names keyed by the top-level outer descriptor so inner/anonymous class
    // methods are also searchable under the outer .java file they belong to.
    val methodsByOuterType = HashMap<String, LinkedHashSet<String>>(loadedDex.classes.size)
    val fieldsByOuterType = HashMap<String, LinkedHashSet<String>>(loadedDex.classes.size)
    for (cls in loadedDex.classes) {
      val rawType = cls.type
      if (!rawType.startsWith("L") || !rawType.endsWith(";")) continue
      val internal = rawType.substring(1, rawType.length - 1)
      val dollarIdx = internal.indexOf('$')
      val targetType = if (dollarIdx > 0) {
        val outerDescriptor = "L${internal.substring(0, dollarIdx)};"
        if (outerDescriptor in allTypes) outerDescriptor else rawType
      } else {
        rawType
      }
      val mBucket = methodsByOuterType.getOrPut(targetType) { LinkedHashSet() }
      for (m in cls.methods) {
        val name = m.name
        if (name != "<init>" && name != "<clinit>") {
          mBucket += name
        }
      }
      val fBucket = fieldsByOuterType.getOrPut(targetType) { LinkedHashSet() }
      for (f in cls.fields) {
        fBucket += f.name
      }
    }

    val result = ArrayList<DexClassInfo>(loadedDex.classes.size)
    for (cls in loadedDex.classes) {
      val rawType = cls.type
      if (!rawType.startsWith("L") || !rawType.endsWith(";")) continue
      val internal = rawType.substring(1, rawType.length - 1)

      // Match Jadx's top-level compilation units: inner/anonymous classes live inside their outer .java
      val dollarIdx = internal.indexOf('$')
      if (dollarIdx > 0) {
        val outerDescriptor = "L${internal.substring(0, dollarIdx)};"
        if (outerDescriptor in allTypes) continue
      }

      val fullName = internal.replace('/', '.')
      val lastDot = fullName.lastIndexOf('.')
      val pkg = if (lastDot > 0) fullName.substring(0, lastDot) else "(default)"
      val simple = if (lastDot > 0) fullName.substring(lastDot + 1) else fullName
      val flags = cls.accessFlags
      val collectedMethods = methodsByOuterType[rawType]?.toList().orEmpty()
      val collectedFields = fieldsByOuterType[rawType]?.toList().orEmpty()

      result += DexClassInfo(
        fullName = fullName,
        packageName = pkg,
        simpleName = simple,
        dexEntryName = dexEntryName,
        methodCount = cls.methods.count(),
        fieldCount = cls.fields.count(),
        isInterface = (flags and 0x0200) != 0,
        isEnum = (flags and 0x4000) != 0,
        methodNames = collectedMethods,
        fieldNames = collectedFields,
      )
    }

    result.sortWith(compareBy({ it.packageName }, { it.simpleName }))
    return result
  }

  fun listClasses(): List<DexClassInfo> = cachedClasses

  fun isClassCached(fullClassName: String): Boolean = javaCache.containsKey(fullClassName)

  fun decompileClassToJava(fullClassName: String): String {
    javaCache[fullClassName]?.let { return it }

    val handle = jadxFuture.get()
    val cls = handle.classMap[fullClassName]
      ?: run {
        val outer = fullClassName.substringBefore('$')
        if (outer != fullClassName) handle.classMap[outer] else null
      }
      ?: throw IllegalArgumentException("Clase '$fullClassName' no encontrada en $dexEntryName")

    cls.decompile()
    val code = cls.code.orEmpty().ifBlank {
      "// Jadx no pudo generar código Java para $fullClassName"
    }
    javaCache[fullClassName] = code
    return code
  }

  fun disassembleClassSummary(fullClassName: String): String {
    smaliCache[fullClassName]?.let { return it }

    val descriptor = "L${fullClassName.replace('.', '/')};"
    val classDef = cachedDexFile.classes.firstOrNull { it.type == descriptor }
      ?: return "# Clase no encontrada en DEX: $descriptor"

    val formatted = runCatching {
      SmaliCompiler.disassembleClass(classDef)
    }.getOrElse {
      formatDexlibClass(classDef)
    }
    smaliCache[fullClassName] = formatted
    return formatted
  }

  /**
   * Searches string literals across all classes in the loaded DEX bytecode.
   */
  fun searchStrings(query: String, maxResults: Int = 200): List<com.example.model.DexReferenceHit> {
    val q = query.trim()
    if (q.isEmpty()) return emptyList()
    val hits = ArrayList<com.example.model.DexReferenceHit>()
    val seen = HashSet<String>()

    for (cls in cachedDexFile.classes) {
      val ownerName = descriptorToTopLevelFullName(cls.type)
      for (m in cls.methods) {
        val impl = m.implementation ?: continue
        for (ins in impl.instructions) {
          val ref = (ins as? com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction)?.reference
          if (ref is com.android.tools.smali.dexlib2.iface.reference.StringReference) {
            val s = ref.string
            if (s.contains(q, ignoreCase = true)) {
              val key = "$ownerName|${m.name}|$s"
              if (seen.add(key)) {
                hits += com.example.model.DexReferenceHit(
                  ownerClassFullName = ownerName,
                  ownerMethodName = m.name,
                  kind = com.example.model.DexReferenceKind.STRING,
                  detail = "\"${s.replace('\n', ' ').take(120)}\"",
                )
                if (hits.size >= maxResults) return hits
              }
            }
          }
        }
      }
    }
    return hits
  }

  /**
   * Searches references (method calls, field accesses, type references, and string literals)
   * matching the given symbol or query across the entire DEX.
   */
  fun findUsages(query: String, maxResults: Int = 250): List<com.example.model.DexReferenceHit> {
    val q = query.trim()
    if (q.isEmpty()) return emptyList()
    val hits = ArrayList<com.example.model.DexReferenceHit>()
    val seen = HashSet<String>()

    for (cls in cachedDexFile.classes) {
      val ownerName = descriptorToTopLevelFullName(cls.type)
      for (m in cls.methods) {
        val impl = m.implementation ?: continue
        for (ins in impl.instructions) {
          val ref = (ins as? com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction)?.reference
            ?: continue
          val hit = when (ref) {
            is com.android.tools.smali.dexlib2.iface.reference.MethodReference -> {
              val defClass = descriptorToDisplayName(ref.definingClass)
              if (ref.name.contains(q, ignoreCase = true) ||
                defClass.contains(q, ignoreCase = true)
              ) {
                com.example.model.DexReferenceHit(
                  ownerClassFullName = ownerName,
                  ownerMethodName = m.name,
                  kind = com.example.model.DexReferenceKind.METHOD_CALL,
                  detail = "$defClass.${ref.name}(...)",
                )
              } else null
            }
            is com.android.tools.smali.dexlib2.iface.reference.FieldReference -> {
              val defClass = descriptorToDisplayName(ref.definingClass)
              if (ref.name.contains(q, ignoreCase = true) ||
                defClass.contains(q, ignoreCase = true)
              ) {
                com.example.model.DexReferenceHit(
                  ownerClassFullName = ownerName,
                  ownerMethodName = m.name,
                  kind = com.example.model.DexReferenceKind.FIELD_ACCESS,
                  detail = "$defClass.${ref.name}",
                )
              } else null
            }
            is com.android.tools.smali.dexlib2.iface.reference.TypeReference -> {
              val typeDisplay = descriptorToDisplayName(ref.type)
              if (typeDisplay.contains(q, ignoreCase = true)) {
                com.example.model.DexReferenceHit(
                  ownerClassFullName = ownerName,
                  ownerMethodName = m.name,
                  kind = com.example.model.DexReferenceKind.TYPE_REF,
                  detail = typeDisplay,
                )
              } else null
            }
            is com.android.tools.smali.dexlib2.iface.reference.StringReference -> {
              if (ref.string.contains(q, ignoreCase = true)) {
                com.example.model.DexReferenceHit(
                  ownerClassFullName = ownerName,
                  ownerMethodName = m.name,
                  kind = com.example.model.DexReferenceKind.STRING,
                  detail = "\"${ref.string.replace('\n', ' ').take(120)}\"",
                )
              } else null
            }
            else -> null
          }
          if (hit != null) {
            val key = "${hit.ownerClassFullName}|${hit.ownerMethodName}|${hit.kind}|${hit.detail}"
            if (seen.add(key)) {
              hits += hit
              if (hits.size >= maxResults) return hits
            }
          }
        }
      }
    }
    return hits
  }

  /**
   * Captures current ClassDef objects for a top-level class and its inner classes
   * so the user can revert a single patched class without resetting the whole APK.
   */
  fun captureClassDefs(fullClassName: String): List<ClassDef> {
    val targetDescriptor = "L${fullClassName.replace('.', '/')};"
    val innerPrefix = targetDescriptor.removeSuffix(";") + "$"
    return cachedDexFile.classes.filter { it.type == targetDescriptor || it.type.startsWith(innerPrefix) }
  }

  /**
   * Restores previously captured ClassDef objects back into the working DEX file.
   */
  fun restoreClassDefs(fullClassName: String, originalDefs: List<ClassDef>) {
    if (originalDefs.isEmpty()) return
    val targetDescriptor = "L${fullClassName.replace('.', '/')};"
    val innerPrefix = targetDescriptor.removeSuffix(";") + "$"
    val restoreTypes = originalDefs.map { it.type }.toSet()
    val dexPool = com.android.tools.smali.dexlib2.writer.pool.DexPool(cachedDexFile.opcodes)
    for (cls in cachedDexFile.classes) {
      if (cls.type in restoreTypes || cls.type == targetDescriptor || cls.type.startsWith(innerPrefix)) {
        continue
      }
      dexPool.internClass(cls)
    }
    for (orig in originalDefs) {
      dexPool.internClass(orig)
    }
    val tmp = File(dexFile.parentFile, ".revert_${System.nanoTime()}.dex")
    dexPool.writeTo(com.android.tools.smali.dexlib2.writer.io.FileDataStore(tmp))
    tmp.copyTo(dexFile, overwrite = true)
    tmp.delete()
    reloadAfterPatch(fullClassName)
  }

  /**
   * Builds a concise summary of related/referenced classes from the same DEX
   * (plus previously accepted mappings) to improve cross-class AI deobfuscation consistency.
   */
  fun buildRelatedClassSignatures(
    fullClassName: String,
    javaSource: String,
    mappings: Map<String, ClassSymbolMapping>,
    maxClasses: Int = 8,
  ): String {
    val pkg = fullClassName.substringBeforeLast('.', "")
    val related = LinkedHashSet<ClassDef>()
    val bySimple = HashMap<String, MutableList<ClassDef>>()
    for (cls in cachedDexFile.classes) {
      if (!cls.type.startsWith("L") || !cls.type.endsWith(";")) continue
      val display = descriptorToDisplayName(cls.type)
      if (display == fullClassName || display.startsWith("$fullClassName\$")) continue
      val simple = display.substringAfterLast('.')
      bySimple.getOrPut(simple) { mutableListOf() }.add(cls)
    }

    // Prioritize classes referenced by name in the Java source.
    val tokenRegex = Regex("""\b[A-Za-z_][A-Za-z0-9_]*\b""")
    val seenTokens = HashSet<String>()
    for (m in tokenRegex.findAll(javaSource)) {
      val tok = m.value
      if (!seenTokens.add(tok)) continue
      val matches = bySimple[tok] ?: continue
      for (cls in matches) {
        related += cls
        if (related.size >= maxClasses) break
      }
      if (related.size >= maxClasses) break
    }

    // Fill remaining slots with classes from the same package.
    if (related.size < maxClasses && pkg.isNotEmpty()) {
      val pkgPrefix = "L${pkg.replace('.', '/')}/"
      for (cls in cachedDexFile.classes) {
        if (!cls.type.startsWith(pkgPrefix)) continue
        val display = descriptorToDisplayName(cls.type)
        if (display == fullClassName || display.startsWith("$fullClassName\$")) continue
        related += cls
        if (related.size >= maxClasses) break
      }
    }

    val sb = StringBuilder()
    val mappingHint = MappingStore.formatRelatedMappingsHint(mappings, fullClassName)
    if (mappingHint.isNotBlank()) {
      sb.appendLine("Existing accepted renames:")
      sb.appendLine(mappingHint)
    }
    if (related.isNotEmpty()) {
      sb.appendLine("Related classes in same DEX:")
      for (cls in related.take(maxClasses)) {
        val display = descriptorToDisplayName(cls.type)
        val fields = cls.fields.take(6).joinToString(", ") { "${it.name}:${shortDescriptor(it.type)}" }
        val methods = cls.methods.filter { it.name != "<clinit>" }.take(8).joinToString(", ") {
          "${it.name}(${it.parameterTypes.joinToString(",") { p -> shortDescriptor(p.toString()) }}):${shortDescriptor(it.returnType)}"
        }
        sb.append("- ").append(display)
        if (fields.isNotEmpty()) sb.append(" | F: ").append(fields)
        if (methods.isNotEmpty()) sb.append(" | M: ").append(methods)
        sb.append('\n')
      }
    }
    return sb.toString().trim().take(2_000)
  }

  private fun descriptorToTopLevelFullName(descriptor: String): String {
    val clean = descriptorToDisplayName(descriptor)
    return clean.substringBefore('$')
  }

  private fun descriptorToDisplayName(descriptor: String): String {
    if (!descriptor.startsWith("L") || !descriptor.endsWith(";")) return descriptor
    return descriptor.substring(1, descriptor.length - 1).replace('/', '.')
  }

  private fun shortDescriptor(desc: String): String = when {
    desc == "V" -> "void"
    desc == "I" -> "int"
    desc == "Z" -> "bool"
    desc == "J" -> "long"
    desc == "D" -> "double"
    desc == "F" -> "float"
    desc == "B" -> "byte"
    desc == "S" -> "short"
    desc == "C" -> "char"
    desc.startsWith("[") -> "${shortDescriptor(desc.substring(1))}[]"
    desc.startsWith("L") && desc.endsWith(";") -> desc.substring(1, desc.length - 1).substringAfterLast('/')
    else -> desc
  }

  /**
   * Reloads the dexlib2 index immediately (~30ms) and restarts Jadx warmup asynchronously
   * after the DEX file has been patched on disk.
   */
  fun reloadAfterPatch(patchedClassName: String? = null) {
    synchronized(lock) {
      if (closed) return
      if (patchedClassName != null) {
        javaCache.remove(patchedClassName)
        smaliCache.remove(patchedClassName)
      } else {
        javaCache.clear()
        smaliCache.clear()
      }

      val oldFuture = jadxFuture
      if (!oldFuture.isDone) {
        oldFuture.cancel(true)
      }
      cachedDexFile = DexFileFactory.loadDexFile(dexFile, null)
      cachedClasses = buildClassIndex(cachedDexFile)
      jadxFuture = startJadxWarmupAsync()

      if (oldFuture.isDone && !oldFuture.isCancelled) {
        jadxExecutor.execute {
          runCatching { oldFuture.get().close() }
        }
      }
    }
  }

  private fun formatDexlibClass(cls: ClassDef): String {
    val sb = StringBuilder(2048)
    sb.append(".class ").append(formatAccess(cls.accessFlags)).append(cls.type).append('\n')
    cls.superclass?.let { sb.append(".super ").append(it).append('\n') }
    cls.sourceFile?.let { sb.append(".source \"").append(it).append("\"\n") }
    cls.interfaces.forEach { sb.append(".implements ").append(it).append('\n') }
    sb.append('\n')

    if (cls.staticFields.iterator().hasNext() || cls.instanceFields.iterator().hasNext()) {
      sb.append("# Campos\n")
      for (f in cls.staticFields) {
        sb.append(".field ").append(formatAccess(f.accessFlags))
          .append(f.name).append(':').append(f.type).append('\n')
      }
      for (f in cls.instanceFields) {
        sb.append(".field ").append(formatAccess(f.accessFlags))
          .append(f.name).append(':').append(f.type).append('\n')
      }
      sb.append('\n')
    }

    sb.append("# Métodos\n")
    for (m in cls.methods) {
      appendMethod(sb, m)
    }
    return sb.toString()
  }

  private fun appendMethod(sb: StringBuilder, m: Method) {
    sb.append(".method ").append(formatAccess(m.accessFlags))
      .append(m.name)
      .append('(').append(m.parameterTypes.joinToString("")).append(')')
      .append(m.returnType)
      .append('\n')

    val impl = m.implementation
    if (impl != null) {
      sb.append("    .registers ").append(impl.registerCount).append('\n')
      for (ins in impl.instructions) {
        sb.append("    ").append(ins.opcode.name)
        sb.append('\n')
      }
    }
    sb.append(".end method\n\n")
  }

  private fun formatAccess(flags: Int): String {
    val parts = mutableListOf<String>()
    if ((flags and 0x0001) != 0) parts += "public"
    if ((flags and 0x0002) != 0) parts += "private"
    if ((flags and 0x0004) != 0) parts += "protected"
    if ((flags and 0x0008) != 0) parts += "static"
    if ((flags and 0x0010) != 0) parts += "final"
    if ((flags and 0x0200) != 0) parts += "interface"
    if ((flags and 0x0400) != 0) parts += "abstract"
    if ((flags and 0x10000) != 0) parts += "constructor"
    return if (parts.isEmpty()) "" else parts.joinToString(" ") + " "
  }

  override fun close() {
    synchronized(lock) {
      if (closed) return
      closed = true
      val future = jadxFuture
      val dir = jadxSessionDir
      runCatching {
        if (future.isDone) {
          future.get().close()
        } else {
          future.cancel(true)
        }
      }
      runCatching { jadxExecutor.shutdownNow() }
      runCatching { dir?.deleteRecursively() }
    }
  }
}

object JavaDecompilerEngine {

  fun openDexSession(
    cacheRoot: File,
    sourceDexFile: File,
    dexEntryName: String,
  ): JavaDecompilerSession {
    return JavaDecompilerSession(
      cacheRoot = cacheRoot,
      dexFile = sourceDexFile,
      dexEntryName = dexEntryName,
    )
  }
}
