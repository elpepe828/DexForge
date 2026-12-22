package com.example.engine

enum class DiffLineKind {
  CONTEXT,
  ADDED,
  REMOVED,
}

data class DiffLine(
  val kind: DiffLineKind,
  val text: String,
  val oldLineNumber: Int? = null,
  val newLineNumber: Int? = null,
)

data class DiffResult(
  val lines: List<DiffLine>,
  val addedCount: Int,
  val removedCount: Int,
  val truncated: Boolean = false,
)

/**
 * Computes a clean, compact line-based unified diff for previewing AI deobfuscation renames
 * and manual Java/Smali edits before committing changes.
 */
object CodeDiff {

  private const val MAX_LCS_CELLS = 250_000

  fun computeUnifiedDiff(
    before: String,
    after: String,
    contextLines: Int = 2,
  ): DiffResult {
    if (before == after) {
      return DiffResult(lines = emptyList(), addedCount = 0, removedCount = 0)
    }
    val oldLines = before.split('\n')
    val newLines = after.split('\n')

    // Trim identical prefix/suffix first to keep LCS fast even on large files.
    var prefix = 0
    val minLen = minOf(oldLines.size, newLines.size)
    while (prefix < minLen && oldLines[prefix] == newLines[prefix]) {
      prefix++
    }
    var oldEnd = oldLines.size
    var newEnd = newLines.size
    while (oldEnd > prefix && newEnd > prefix && oldLines[oldEnd - 1] == newLines[newEnd - 1]) {
      oldEnd--
      newEnd--
    }

    val midOld = oldLines.subList(prefix, oldEnd)
    val midNew = newLines.subList(prefix, newEnd)

    val allDiffs = ArrayList<DiffLine>()
    // Leading context
    val leadStart = (prefix - contextLines).coerceAtLeast(0)
    for (i in leadStart until prefix) {
      allDiffs += DiffLine(DiffLineKind.CONTEXT, oldLines[i], i + 1, i + 1)
    }

    var added = 0
    var removed = 0
    var truncated = false

    if (midOld.size.toLong() * midNew.size.toLong() > MAX_LCS_CELLS) {
      // Fallback for huge diffs: show side-by-side removed then added block up to a sensible limit.
      val cap = 200
      for (i in 0 until minOf(midOld.size, cap)) {
        allDiffs += DiffLine(DiffLineKind.REMOVED, midOld[i], prefix + i + 1, null)
        removed++
      }
      for (j in 0 until minOf(midNew.size, cap)) {
        allDiffs += DiffLine(DiffLineKind.ADDED, midNew[j], null, prefix + j + 1)
        added++
      }
      if (midOld.size > cap || midNew.size > cap) {
        truncated = true
      }
    } else {
      val n = midOld.size
      val m = midNew.size
      val dp = Array(n + 1) { IntArray(m + 1) }
      for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
          dp[i][j] = if (midOld[i] == midNew[j]) {
            dp[i + 1][j + 1] + 1
          } else {
            maxOf(dp[i + 1][j], dp[i][j + 1])
          }
        }
      }

      var i = 0
      var j = 0
      val rawMid = ArrayList<DiffLine>()
      while (i < n || j < m) {
        when {
          i < n && j < m && midOld[i] == midNew[j] -> {
            rawMid += DiffLine(DiffLineKind.CONTEXT, midOld[i], prefix + i + 1, prefix + j + 1)
            i++
            j++
          }
          i < n && (j == m || dp[i + 1][j] >= dp[i][j + 1]) -> {
            rawMid += DiffLine(DiffLineKind.REMOVED, midOld[i], prefix + i + 1, null)
            removed++
            i++
          }
          else -> {
            rawMid += DiffLine(DiffLineKind.ADDED, midNew[j], null, prefix + j + 1)
            added++
            j++
          }
        }
      }

      // Filter context lines to only those adjacent to edits.
      val keep = BooleanArray(rawMid.size)
      for (idx in rawMid.indices) {
        if (rawMid[idx].kind != DiffLineKind.CONTEXT) {
          val from = (idx - contextLines).coerceAtLeast(0)
          val to = (idx + contextLines).coerceAtMost(rawMid.lastIndex)
          for (k in from..to) keep[k] = true
        }
      }
      var lastKept = -1
      for (idx in rawMid.indices) {
        if (keep[idx]) {
          if (lastKept != -1 && idx - lastKept > 1) {
            allDiffs += DiffLine(DiffLineKind.CONTEXT, "···", null, null)
          }
          allDiffs += rawMid[idx]
          lastKept = idx
        }
      }
    }

    // Trailing context
    val trailEnd = (oldEnd + contextLines).coerceAtMost(oldLines.size)
    for (k in 0 until (trailEnd - oldEnd)) {
      allDiffs += DiffLine(DiffLineKind.CONTEXT, oldLines[oldEnd + k], oldEnd + k + 1, newEnd + k + 1)
    }

    return DiffResult(
      lines = allDiffs,
      addedCount = added,
      removedCount = removed,
      truncated = truncated,
    )
  }
}
