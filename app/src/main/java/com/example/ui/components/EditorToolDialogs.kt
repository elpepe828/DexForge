package com.example.ui.components

import android.graphics.BitmapFactory
import android.graphics.Typeface
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Difference
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FindInPage
import androidx.compose.material.icons.filled.FontDownload
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.engine.CodeDiff
import com.example.engine.DiffLineKind
import com.example.model.AssetPreviewKind
import com.example.model.AssetPreviewState
import com.example.model.DecompilerMode
import com.example.model.DexReferenceHit
import com.example.model.DexReferenceKind
import com.example.model.PatchHistoryEntry
import com.example.ui.formatSize
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.SyntaxColors
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun CodeDiffDialog(
  title: String,
  beforeCode: String,
  afterCode: String,
  onDismiss: () -> Unit,
) {
  val diff = remember(beforeCode, afterCode) {
    CodeDiff.computeUnifiedDiff(beforeCode, afterCode, contextLines = 2)
  }

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Surface(
      modifier = Modifier
        .fillMaxWidth(0.95f)
        .heightIn(max = 640.dp),
      shape = MaterialTheme.shapes.extraLarge,
      color = MaterialTheme.colorScheme.surface,
      tonalElevation = 6.dp,
    ) {
      Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(Icons.Default.Difference, null, tint = MaterialTheme.colorScheme.primary)
          Spacer(Modifier.width(8.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
              text = stringResource(R.string.diff_stats_summary, diff.addedCount, diff.removedCount),
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.action_close))
          }
        }

        HorizontalDivider()

        if (diff.lines.isEmpty()) {
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .padding(vertical = 32.dp),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              text = stringResource(R.string.diff_no_changes),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        } else {
          Surface(
            shape = RoundedCornerShape(10.dp),
            color = SyntaxColors.EditorBackground,
            modifier = Modifier
              .fillMaxWidth()
              .weight(1f, fill = false)
              .heightIn(max = 460.dp),
          ) {
            LazyColumn(
              modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 6.dp),
            ) {
              items(diff.lines) { line ->
                val bgColor = when (line.kind) {
                  DiffLineKind.ADDED -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)
                  DiffLineKind.REMOVED -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                  DiffLineKind.CONTEXT -> SyntaxColors.EditorBackground
                }
                val prefix = when (line.kind) {
                  DiffLineKind.ADDED -> "+"
                  DiffLineKind.REMOVED -> "-"
                  DiffLineKind.CONTEXT -> " "
                }
                val lineNum = (line.newLineNumber ?: line.oldLineNumber)?.toString()?.padStart(4, ' ') ?: "    "
                val textColor = when (line.kind) {
                  DiffLineKind.ADDED -> MaterialTheme.colorScheme.tertiary
                  DiffLineKind.REMOVED -> MaterialTheme.colorScheme.error
                  DiffLineKind.CONTEXT -> SyntaxColors.PlainText.copy(alpha = 0.85f)
                }
                Text(
                  text = "$lineNum $prefix ${line.text}",
                  fontFamily = JetBrainsMonoFamily,
                  fontSize = 11.5.sp,
                  lineHeight = 16.sp,
                  color = textColor,
                  modifier = Modifier
                    .fillMaxWidth()
                    .background(bgColor)
                    .padding(horizontal = 8.dp, vertical = 1.dp),
                )
              }
            }
          }
        }

        if (diff.truncated) {
          Text(
            text = stringResource(R.string.diff_truncated_notice),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
          Button(onClick = onDismiss, modifier = Modifier.testTag("diff_close_btn")) {
            Text(stringResource(R.string.action_close))
          }
        }
      }
    }
  }
}

@Composable
fun PatchHistoryDialog(
  entries: List<PatchHistoryEntry>,
  onOpenClass: (String) -> Unit,
  onRevertClass: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    icon = { Icon(Icons.Default.History, null, tint = MaterialTheme.colorScheme.primary) },
    title = { Text(stringResource(R.string.dialog_patch_history_title)) },
    text = {
      if (entries.isEmpty()) {
        Text(
          text = stringResource(R.string.patch_history_empty),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      } else {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 360.dp)
            .verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          entries.sortedByDescending { it.timestampMillis }.forEach { entry ->
            val timeStr = remember(entry.timestampMillis) {
              SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(entry.timestampMillis))
            }
            val modeLabel = if (entry.mode == DecompilerMode.SMALI_INFO) "Smali" else "Java"
            Surface(
              shape = RoundedCornerShape(10.dp),
              color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
              modifier = Modifier
                .fillMaxWidth()
                .clickable {
                  onOpenClass(entry.classFullName)
                  onDismiss()
                },
            ) {
              Row(
                modifier = Modifier.padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = entry.classFullName.substringAfterLast('.'),
                    style = MaterialTheme.typography.titleSmall,
                    fontFamily = JetBrainsMonoFamily,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                  Text(
                    text = "${entry.dexEntryName} • $modeLabel • $timeStr",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
                TextButton(
                  onClick = { onRevertClass(entry.classFullName) },
                  modifier = Modifier.heightIn(min = 48.dp).testTag("revert_patch_${entry.classFullName.substringAfterLast('.')}"),
                ) {
                  Icon(Icons.Default.Restore, null, modifier = Modifier.size(16.dp))
                  Spacer(Modifier.width(4.dp))
                  Text(stringResource(R.string.btn_revert))
                }
              }
            }
          }
        }
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
    },
  )
}

@Composable
fun MappingManagerDialog(
  mappingCount: Int,
  mappingText: String,
  onRequestImportFile: () -> Unit,
  onImportPastedText: (String) -> Unit,
  onExportMapping: () -> Unit,
  onClearMapping: () -> Unit,
  onDismiss: () -> Unit,
) {
  var showPasteBox by remember { mutableStateOf(false) }
  var pastedText by remember { mutableStateOf("") }

  AlertDialog(
    onDismissRequest = onDismiss,
    icon = { Icon(Icons.Default.SwapHoriz, null, tint = MaterialTheme.colorScheme.primary) },
    title = { Text(stringResource(R.string.dialog_mapping_title)) },
    text = {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(max = 400.dp)
          .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Text(
          text = stringResource(R.string.mapping_summary_count, mappingCount),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          OutlinedButton(
            onClick = onRequestImportFile,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("mapping_import_file_btn"),
          ) {
            Icon(Icons.Default.Upload, null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.action_import))
          }
          OutlinedButton(
            onClick = onExportMapping,
            enabled = mappingCount > 0,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("mapping_export_btn"),
          ) {
            Icon(Icons.Default.Download, null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.btn_export))
          }
        }

        TextButton(onClick = { showPasteBox = !showPasteBox }) {
          Text(stringResource(if (showPasteBox) R.string.btn_hide_paste_mapping else R.string.btn_paste_mapping))
        }

        if (showPasteBox) {
          OutlinedTextField(
            value = pastedText,
            onValueChange = { pastedText = it },
            placeholder = { Text("p000a.C0001a -> com.app.Cart:\n    f1a -> items") },
            minLines = 4,
            maxLines = 8,
            modifier = Modifier.fillMaxWidth().testTag("mapping_paste_input"),
          )
          Button(
            onClick = {
              if (pastedText.isNotBlank()) {
                onImportPastedText(pastedText)
                pastedText = ""
                showPasteBox = false
              }
            },
            enabled = pastedText.isNotBlank(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
          ) {
            Text(stringResource(R.string.btn_apply_mapping_text))
          }
        }

        if (mappingText.isNotBlank()) {
          Surface(
            shape = RoundedCornerShape(8.dp),
            color = SyntaxColors.EditorBackground,
            modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp),
          ) {
            Text(
              text = mappingText,
              fontFamily = JetBrainsMonoFamily,
              fontSize = 11.sp,
              color = SyntaxColors.PlainText,
              modifier = Modifier
                .padding(8.dp)
                .horizontalScroll(rememberScrollState()),
            )
          }
        }
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
    },
    dismissButton = if (mappingCount > 0) {
      {
        TextButton(onClick = onClearMapping) {
          Icon(Icons.Default.DeleteOutline, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
          Spacer(Modifier.width(4.dp))
          Text(stringResource(R.string.btn_clear_mapping), color = MaterialTheme.colorScheme.error)
        }
      }
    } else null,
  )
}

@Composable
fun UsagesResultsDialog(
  initialQuery: String,
  hits: List<DexReferenceHit>,
  isLoading: Boolean,
  onSearchQuery: (String) -> Unit,
  onOpenHit: (DexReferenceHit) -> Unit,
  onDismiss: () -> Unit,
) {
  var query by remember(initialQuery) { mutableStateOf(initialQuery) }

  AlertDialog(
    onDismissRequest = onDismiss,
    icon = { Icon(Icons.Default.FindInPage, null, tint = MaterialTheme.colorScheme.primary) },
    title = { Text(stringResource(R.string.dialog_usages_title)) },
    text = {
      Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            label = { Text(stringResource(R.string.hint_usages_symbol)) },
            modifier = Modifier.weight(1f).testTag("usages_query_input"),
          )
          Button(
            onClick = { onSearchQuery(query) },
            enabled = query.trim().length >= 2 && !isLoading,
            modifier = Modifier.heightIn(min = 48.dp).testTag("usages_search_go_btn"),
          ) {
            Text(stringResource(R.string.btn_go))
          }
        }

        if (isLoading) {
          Box(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            contentAlignment = Alignment.Center,
          ) {
            CircularProgressIndicator()
          }
        } else if (hits.isEmpty()) {
          Text(
            text = stringResource(R.string.empty_usages_results, query),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        } else {
          Text(
            text = stringResource(R.string.usages_count_found, hits.size),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )
          LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            items(hits) { hit ->
              DexReferenceHitRow(hit = hit, onClick = { onOpenHit(hit) })
            }
          }
        }
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
    },
  )
}

@Composable
fun DexReferenceHitRow(
  hit: DexReferenceHit,
  onClick: () -> Unit,
) {
  val kindBadge = when (hit.kind) {
    DexReferenceKind.STRING -> "STR"
    DexReferenceKind.METHOD_CALL -> "CALL"
    DexReferenceKind.FIELD_ACCESS -> "FLD"
    DexReferenceKind.TYPE_REF -> "TYPE"
  }
  val badgeBg = when (hit.kind) {
    DexReferenceKind.STRING -> MaterialTheme.colorScheme.tertiaryContainer
    DexReferenceKind.METHOD_CALL -> MaterialTheme.colorScheme.primaryContainer
    DexReferenceKind.FIELD_ACCESS -> MaterialTheme.colorScheme.secondaryContainer
    DexReferenceKind.TYPE_REF -> MaterialTheme.colorScheme.surfaceVariant
  }

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clickable(onClick = onClick)
      .padding(horizontal = 12.dp, vertical = 9.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Surface(shape = RoundedCornerShape(5.dp), color = badgeBg) {
      Text(
        text = kindBadge,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
      )
    }
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = hit.detail,
        style = MaterialTheme.typography.bodySmall,
        fontFamily = JetBrainsMonoFamily,
        fontWeight = FontWeight.SemiBold,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = "${hit.ownerClassFullName.substringAfterLast('.')} • ${hit.ownerMethodName}()",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
fun AssetPreviewDialog(
  preview: AssetPreviewState,
  onDismiss: () -> Unit,
) {
  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Surface(
      modifier = Modifier
        .fillMaxWidth(0.92f)
        .heightIn(max = 560.dp),
      shape = MaterialTheme.shapes.extraLarge,
      color = MaterialTheme.colorScheme.surface,
      tonalElevation = 6.dp,
    ) {
      Column(
        modifier = Modifier.padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(
            imageVector = if (preview.kind == AssetPreviewKind.IMAGE) Icons.Default.Image else Icons.Default.FontDownload,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
          )
          Spacer(Modifier.width(8.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = preview.title.substringAfterLast('/'),
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.Bold,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            val dims = if (preview.kind == AssetPreviewKind.IMAGE && preview.imageWidth > 0) {
              "${preview.imageWidth}×${preview.imageHeight} px • "
            } else ""
            Text(
              text = "$dims${formatSize(preview.sizeBytes)}",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.action_close))
          }
        }

        HorizontalDivider()

        when (preview.kind) {
          AssetPreviewKind.IMAGE -> {
            val bitmap = remember(preview.tempFilePath) {
              runCatching { BitmapFactory.decodeFile(preview.tempFilePath)?.asImageBitmap() }.getOrNull()
            }
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)),
              contentAlignment = Alignment.Center,
            ) {
              if (bitmap != null) {
                Image(
                  bitmap = bitmap,
                  contentDescription = preview.title,
                  contentScale = ContentScale.Fit,
                  modifier = Modifier.padding(16.dp),
                )
              } else {
                Text(
                  text = stringResource(R.string.asset_preview_unsupported),
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
          AssetPreviewKind.FONT -> {
            val customFamily = remember(preview.tempFilePath) {
              runCatching {
                val tf = Typeface.createFromFile(File(preview.tempFilePath))
                FontFamily(tf)
              }.getOrNull()
            }
            Surface(
              shape = RoundedCornerShape(12.dp),
              color = MaterialTheme.colorScheme.surfaceVariant,
              modifier = Modifier.fillMaxWidth(),
            ) {
              Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Text(
                  text = "Aa Bb Cc 0123456789",
                  fontFamily = customFamily ?: FontFamily.Default,
                  fontSize = 26.sp,
                )
                Text(
                  text = "The quick brown fox jumps over the lazy dog.\nEl veloz murciélago hindú comía feliz.",
                  fontFamily = customFamily ?: FontFamily.Default,
                  fontSize = 16.sp,
                  lineHeight = 24.sp,
                )
              }
            }
          }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
          Button(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        }
      }
    }
  }
}
