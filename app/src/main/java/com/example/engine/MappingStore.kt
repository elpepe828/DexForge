package com.example.engine

import com.example.model.DeobfuscationSuggestion
import com.example.model.DeobfuscationSymbolKind
import java.io.File
import java.nio.charset.StandardCharsets

data class ClassSymbolMapping(
  val originalClassName: String,
  val mappedClassName: String,
  val members: LinkedHashMap<String, String> = linkedMapOf(), // originalMember -> mappedMember
)

/**
 * Persistent ProGuard/R8-compatible mapping.txt store per target APK/DEX.
 * Remembers accepted AI/manual renames so reopening classes keeps readable names
 * and cross-class AI analysis stays consistent.
 */
object MappingStore {

  fun mappingFileFor(storageDir: File, targetKey: String): File {
    storageDir.mkdirs()
    val safeKey = targetKey
      .replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
      .take(96)
      .ifBlank { "default" }
    return File(storageDir, "${safeKey}.mapping.txt")
  }

  fun parseMappingText(text: String): LinkedHashMap<String, ClassSymbolMapping> {
    val result = linkedMapOf<String, ClassSymbolMapping>()
    var current: ClassSymbolMapping? = null

    for (rawLine in text.lineSequence()) {
      val trimmed = rawLine.trim()
      if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

      val isIndented = rawLine.firstOrNull()?.isWhitespace() == true
      if (!isIndented && "->" in trimmed) {
        val parts = trimmed.removeSuffix(":").split("->", limit = 2)
        if (parts.size == 2) {
          val orig = parts[0].trim()
          val mapped = parts[1].trim()
          if (orig.isNotEmpty() && mapped.isNotEmpty()) {
            val existing = result[orig]
            current = if (existing != null) {
              existing.copy(mappedClassName = mapped).also { result[orig] = it }
            } else {
              ClassSymbolMapping(orig, mapped).also { result[orig] = it }
            }
          }
        }
      } else if (isIndented && current != null && "->" in trimmed) {
        val parts = trimmed.split("->", limit = 2)
        if (parts.size == 2) {
          val left = parts[0].trim()
          val mapped = parts[1].trim()
          if (mapped.isNotEmpty()) {
            // Supports both simplified `f1a -> items` and full ProGuard `1:2:boolean m1a(java.lang.String,double) -> addItem`
            val afterColon = left.substringAfterLast(':')
            val withoutParams = afterColon.substringBefore('(').trim()
            val origName = withoutParams.substringAfterLast(' ').trim()
            if (origName.isNotEmpty()) {
              current.members[origName] = mapped
            }
          }
        }
      }
    }
    return result
  }

  fun formatMappingText(mappings: Map<String, ClassSymbolMapping>): String {
    val sb = StringBuilder()
    sb.appendLine("# DexForge ProGuard/R8 Deobfuscation Mapping")
    for (entry in mappings.values.sortedBy { it.originalClassName }) {
      sb.append(entry.originalClassName).append(" -> ").append(entry.mappedClassName).append(":\n")
      for ((orig, mapped) in entry.members) {
        sb.append("    ").append(orig).append(" -> ").append(mapped).append('\n')
      }
    }
    return sb.toString()
  }

  fun load(storageDir: File, targetKey: String): LinkedHashMap<String, ClassSymbolMapping> {
    val file = mappingFileFor(storageDir, targetKey)
    if (!file.exists()) return linkedMapOf()
    return runCatching {
      parseMappingText(file.readText(StandardCharsets.UTF_8))
    }.getOrDefault(linkedMapOf())
  }

  fun save(storageDir: File, targetKey: String, mappings: Map<String, ClassSymbolMapping>) {
    val file = mappingFileFor(storageDir, targetKey)
    if (mappings.isEmpty()) {
      if (file.exists()) file.delete()
      return
    }
    file.writeText(formatMappingText(mappings), StandardCharsets.UTF_8)
  }

  fun recordSuggestions(
    storageDir: File,
    targetKey: String,
    fullClassName: String,
    simpleClassName: String,
    suggestions: List<DeobfuscationSuggestion>,
  ): LinkedHashMap<String, ClassSymbolMapping> {
    val active = suggestions.filter { it.selected && JavaSymbolRenamer.isValidJavaIdentifier(it.suggestedName) }
    val all = load(storageDir, targetKey)
    if (active.isEmpty()) return all

    val pkg = fullClassName.substringBeforeLast('.', "")
    val existing = all[fullClassName] ?: ClassSymbolMapping(fullClassName, fullClassName)
    var updatedClassName = existing.mappedClassName
    val updatedMembers = LinkedHashMap(existing.members)

    for (s in active) {
      when {
        s.kind == DeobfuscationSymbolKind.CLASS && s.originalName == simpleClassName -> {
          updatedClassName = if (pkg.isEmpty()) s.suggestedName else "$pkg.${s.suggestedName}"
        }
        s.kind == DeobfuscationSymbolKind.FIELD || s.kind == DeobfuscationSymbolKind.METHOD -> {
          updatedMembers[s.originalName] = s.suggestedName
        }
        s.kind == DeobfuscationSymbolKind.CLASS -> {
          val nestedOrig = "$fullClassName\$${s.originalName}"
          val nestedMapped = "$fullClassName\$${s.suggestedName}"
          all[nestedOrig] = ClassSymbolMapping(nestedOrig, nestedMapped)
          updatedMembers[s.originalName] = s.suggestedName
        }
        else -> {
          // Local/param renames are saved lightly under the class so re-opening preserves readability.
          updatedMembers[s.originalName] = s.suggestedName
        }
      }
    }

    all[fullClassName] = ClassSymbolMapping(fullClassName, updatedClassName, updatedMembers)
    save(storageDir, targetKey, all)
    return all
  }

  fun applyMappingsToJava(
    fullClassName: String,
    simpleClassName: String,
    javaSource: String,
    mappings: Map<String, ClassSymbolMapping>,
  ): String {
    val clsMapping = mappings[fullClassName] ?: return javaSource
    val suggestions = mutableListOf<DeobfuscationSuggestion>()
    val mappedSimple = clsMapping.mappedClassName.substringAfterLast('.')
    if (mappedSimple.isNotEmpty() && mappedSimple != simpleClassName) {
      suggestions += DeobfuscationSuggestion(
        originalName = simpleClassName,
        suggestedName = mappedSimple,
        kind = DeobfuscationSymbolKind.CLASS,
        reason = "mapping",
        selected = true,
      )
    }
    for ((orig, mapped) in clsMapping.members) {
      if (orig != mapped && JavaSymbolRenamer.isValidJavaIdentifier(orig) && JavaSymbolRenamer.isValidJavaIdentifier(mapped)) {
        suggestions += DeobfuscationSuggestion(
          originalName = orig,
          suggestedName = mapped,
          kind = DeobfuscationSymbolKind.METHOD,
          reason = "mapping",
          selected = true,
        )
      }
    }
    if (suggestions.isEmpty()) return javaSource
    return JavaSymbolRenamer.applyRenames(
      javaSource = javaSource,
      suggestions = suggestions,
      enclosingClassSimpleName = simpleClassName,
    )
  }

  fun totalSymbolCount(mappings: Map<String, ClassSymbolMapping>): Int {
    var count = 0
    for (entry in mappings.values) {
      if (entry.originalClassName != entry.mappedClassName) count++
      count += entry.members.size
    }
    return count
  }

  fun formatRelatedMappingsHint(
    mappings: Map<String, ClassSymbolMapping>,
    currentFullClassName: String,
    maxEntries: Int = 12,
  ): String {
    val lines = mutableListOf<String>()
    for ((origCls, entry) in mappings) {
      if (origCls == currentFullClassName) continue
      val parts = mutableListOf<String>()
      if (entry.originalClassName != entry.mappedClassName) {
        parts += "${origCls.substringAfterLast('.')}->${entry.mappedClassName.substringAfterLast('.')}"
      }
      entry.members.entries.take(4).forEach { (k, v) -> parts += "$k->$v" }
      if (parts.isNotEmpty()) {
        lines += "$origCls: ${parts.joinToString(", ")}"
        if (lines.size >= maxEntries) break
      }
    }
    return lines.joinToString("\n")
  }
}
