package com.example.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.DexClassInfo
import com.example.model.DexEditorState
import com.example.model.DexReferenceHit
import com.example.model.DexSearchScope
import com.example.ui.theme.JetBrainsMonoFamily
import kotlin.math.abs
import kotlin.math.min

data class DexPackageFolderItem(
  val name: String,
  val fullPackagePath: String,
  val totalClasses: Int,
  val patchedCount: Int,
)

data class DexFolderListing(
  val folders: List<DexPackageFolderItem>,
  val classes: List<DexClassInfo>,
)

data class DexSearchMatch(
  val cls: DexClassInfo,
  val matchedClass: Boolean,
  val matchedMethods: List<String>,
  val matchedFields: List<String> = emptyList(),
  val rank: Int,
)

private fun boundedLevenshtein(a: String, b: String, maxDist: Int): Int? {
  if (abs(a.length - b.length) > maxDist) return null
  val n = a.length
  val m = b.length
  var prev = IntArray(m + 1) { it }
  var curr = IntArray(m + 1)
  for (i in 1..n) {
    curr[0] = i
    var rowMin = curr[0]
    val ca = a[i - 1].lowercaseChar()
    for (j in 1..m) {
      val cost = if (ca == b[j - 1].lowercaseChar()) 0 else 1
      val del = prev[j] + 1
      val ins = curr[j - 1] + 1
      val sub = prev[j - 1] + cost
      val v = min(del, min(ins, sub))
      curr[j] = v
      if (v < rowMin) rowMin = v
    }
    if (rowMin > maxDist) return null
    val tmp = prev
    prev = curr
    curr = tmp
  }
  return prev[m].takeIf { it <= maxDist }
}

private fun scoreIdentifierMatch(candidate: String, query: String, tokens: List<String>): Int? {
  if (tokens.size > 1) {
    return if (tokens.all { candidate.contains(it, ignoreCase = true) }) 2 else null
  }
  if (candidate.equals(query, ignoreCase = true)) return 0
  if (candidate.startsWith(query, ignoreCase = true)) return 1
  if (candidate.contains(query, ignoreCase = true)) return 2
  val maxFuzzyDist = when {
    query.length >= 7 -> 2
    query.length >= 4 -> 1
    else -> 0
  }
  if (maxFuzzyDist > 0 && boundedLevenshtein(candidate, query, maxFuzzyDist) != null) {
    return 3
  }
  return null
}

fun searchDexClasses(
  classes: List<DexClassInfo>,
  rawQuery: String,
  scope: DexSearchScope,
): List<DexSearchMatch> {
  val query = rawQuery.trim()
  if (query.isEmpty()) return emptyList()
  val tokens = query.split(Regex("\\s+")).filter { it.isNotEmpty() }

  val matches = ArrayList<DexSearchMatch>()
  for (cls in classes) {
    var bestRank = Int.MAX_VALUE
    var matchedClass = false

    if (scope == DexSearchScope.ALL || scope == DexSearchScope.CLASSES) {
      val simpleRank = scoreIdentifierMatch(cls.simpleName, query, tokens)
      val fullRank = if (simpleRank != null) simpleRank else {
        if (tokens.all { cls.fullName.contains(it, ignoreCase = true) }) 2 else null
      }
      if (fullRank != null) {
        matchedClass = true
        if (fullRank < bestRank) bestRank = fullRank
      }
    }

    val matchedMethods = mutableListOf<String>()
    if (scope == DexSearchScope.ALL || scope == DexSearchScope.METHODS) {
      val scoredMethods = mutableListOf<Pair<Int, String>>()
      for (methodName in cls.methodNames) {
        val mRank = scoreIdentifierMatch(methodName, query, tokens)
        if (mRank != null) {
          scoredMethods += (mRank to methodName)
          if (mRank < bestRank) bestRank = mRank
        }
      }
      if (scoredMethods.isNotEmpty()) {
        scoredMethods.sortWith(compareBy({ it.first }, { it.second.lowercase() }))
        for ((_, name) in scoredMethods) {
          matchedMethods += name
        }
      }
    }

    val matchedFields = mutableListOf<String>()
    if (scope == DexSearchScope.ALL || scope == DexSearchScope.FIELDS) {
      val scoredFields = mutableListOf<Pair<Int, String>>()
      for (fieldName in cls.fieldNames) {
        val fRank = scoreIdentifierMatch(fieldName, query, tokens)
        if (fRank != null) {
          scoredFields += (fRank to fieldName)
          if (fRank < bestRank) bestRank = fRank
        }
      }
      if (scoredFields.isNotEmpty()) {
        scoredFields.sortWith(compareBy({ it.first }, { it.second.lowercase() }))
        for ((_, name) in scoredFields) {
          matchedFields += name
        }
      }
    }

    if (matchedClass || matchedMethods.isNotEmpty() || matchedFields.isNotEmpty()) {
      matches += DexSearchMatch(
        cls = cls,
        matchedClass = matchedClass,
        matchedMethods = matchedMethods,
        matchedFields = matchedFields,
        rank = bestRank,
      )
    }
  }

  matches.sortWith(
    compareBy<DexSearchMatch>(
      { it.rank },
      { if (it.matchedClass) 0 else 1 },
      { it.cls.simpleName.lowercase() },
    )
  )
  return matches
}

fun buildDexFolderListing(
  allClasses: List<DexClassInfo>,
  currentPackagePath: String,
  patchedClassNames: Set<String>,
): DexFolderListing {
  val prefix = if (currentPackagePath.isEmpty()) "" else "$currentPackagePath."
  val folderBuckets = linkedMapOf<String, MutableList<DexClassInfo>>()
  val directClasses = mutableListOf<DexClassInfo>()

  for (cls in allClasses) {
    val pkg = cls.packageName
    if (pkg == currentPackagePath) {
      directClasses += cls
    } else if (currentPackagePath.isEmpty() && pkg.isNotEmpty()) {
      val topSeg = pkg.substringBefore('.')
      folderBuckets.getOrPut(topSeg) { mutableListOf() }.add(cls)
    } else if (prefix.isNotEmpty() && pkg.startsWith(prefix)) {
      val remainder = pkg.removePrefix(prefix)
      if (remainder.isNotEmpty()) {
        val nextSeg = remainder.substringBefore('.')
        folderBuckets.getOrPut(nextSeg) { mutableListOf() }.add(cls)
      }
    }
  }

  val folders = folderBuckets.entries
    .map { (segName, bucket) ->
      val fullPkg = if (currentPackagePath.isEmpty()) segName else "$currentPackagePath.$segName"
      DexPackageFolderItem(
        name = segName,
        fullPackagePath = fullPkg,
        totalClasses = bucket.size,
        patchedCount = bucket.count { it.fullName in patchedClassNames },
      )
    }
    .sortedBy { it.name.lowercase() }

  return DexFolderListing(
    folders = folders,
    classes = directClasses.sortedBy { it.simpleName.lowercase() },
  )
}

@Composable
fun DexClassExplorerView(
  state: DexEditorState,
  onSelectClass: (DexClassInfo) -> Unit,
  onOpenPackageFolder: (String) -> Unit,
  onNavigateUpFolder: () -> Unit,
  onSwitchDexEntry: (String) -> Unit,
  onSearchQueryChange: (String) -> Unit,
  onSearchScopeChange: (DexSearchScope) -> Unit,
  onSelectReferenceHit: (DexReferenceHit) -> Unit = {},
  onOpenMappingManager: () -> Unit = {},
  onOpenPatchHistory: () -> Unit = {},
  onReturnToOpenClass: () -> Unit,
  onRequestSaveAndSign: () -> Unit,
  onCloseEditor: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var showExitConfirm by remember { mutableStateOf(false) }

  val handleSystemBack = {
    if (state.currentPackagePath.isNotEmpty()) {
      onNavigateUpFolder()
    } else if (state.hasUncommittedDexChanges) {
      showExitConfirm = true
    } else {
      onCloseEditor()
    }
  }
  BackHandler(onBack = handleSystemBack)

  Column(modifier = modifier.fillMaxSize()) {
    // Top Header
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
      Column {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          IconButton(
            onClick = {
              if (state.hasUncommittedDexChanges) showExitConfirm = true
              else onCloseEditor()
            },
            modifier = Modifier.size(48.dp).testTag("dex_explorer_close_btn"),
          ) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.desc_close_explorer))
          }

          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = stringResource(R.string.explorer_title),
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.Bold,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            val modifSuffix = if (state.patchedClassNames.isNotEmpty()) {
              stringResource(R.string.explorer_modif_suffix, state.patchedClassNames.size)
            } else {
              ""
            }
            Text(
              text = "${state.targetDisplayName} • ${state.activeDexEntry}$modifSuffix",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }

          IconButton(
            onClick = onOpenMappingManager,
            modifier = Modifier.size(48.dp).testTag("explorer_mapping_btn"),
          ) {
            Icon(
              Icons.Default.SwapHoriz,
              contentDescription = stringResource(R.string.dialog_mapping_title),
              tint = if (state.mappingCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }

          IconButton(
            onClick = onOpenPatchHistory,
            modifier = Modifier.size(48.dp).testTag("explorer_history_btn"),
          ) {
            Icon(
              Icons.Default.History,
              contentDescription = stringResource(R.string.dialog_patch_history_title),
              tint = if (state.patchHistory.isNotEmpty()) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }

          Button(
            onClick = onRequestSaveAndSign,
            enabled = !state.isCompiling && !state.isLoadingIndex,
            colors = ButtonDefaults.buttonColors(
              containerColor = MaterialTheme.colorScheme.tertiary,
              contentColor = MaterialTheme.colorScheme.onTertiary,
            ),
            contentPadding = PaddingValues(horizontal = 12.dp),
            modifier = Modifier.height(38.dp).testTag("explorer_save_and_sign_btn"),
          ) {
            Icon(
              imageVector = if (state.targetApkPath != null) Icons.Default.VerifiedUser else Icons.Default.Save,
              contentDescription = null,
              modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
              text = stringResource(if (state.targetApkPath != null) R.string.btn_confirm_and_sign else R.string.btn_save_dex),
              style = MaterialTheme.typography.labelLarge,
            )
          }
        }

        // Multi-DEX switcher + quick return to last opened Java class
        if (state.dexEntries.size > 1 || state.selectedClass != null) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .horizontalScroll(rememberScrollState())
              .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            state.dexEntries.forEach { entry ->
              FilterChip(
                selected = entry == state.activeDexEntry,
                onClick = { if (entry != state.activeDexEntry) onSwitchDexEntry(entry) },
                label = { Text(entry) },
                modifier = Modifier.height(34.dp),
              )
            }

            state.selectedClass?.let { openCls ->
              OutlinedButton(
                onClick = onReturnToOpenClass,
                contentPadding = PaddingValues(horizontal = 10.dp),
                modifier = Modifier.height(34.dp).testTag("explorer_resume_class_btn"),
              ) {
                Icon(Icons.Default.Code, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                  text = stringResource(R.string.btn_resume_class, openCls.simpleName),
                  style = MaterialTheme.typography.labelMedium,
                  maxLines = 1,
                )
              }
            }
          }
        }
      }
    }

    HorizontalDivider()

    if (state.isLoadingIndex) {
      Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          CircularProgressIndicator()
          Text(
            text = stringResource(R.string.loading_dex_packages, state.activeDexEntry),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    } else {
      DexPackageBrowserContent(
        classes = state.classes,
        currentPackagePath = state.currentPackagePath,
        selectedClass = state.selectedClass,
        patchedClassNames = state.patchedClassNames,
        searchQuery = state.searchQuery,
        searchScope = state.searchScope,
        referenceHits = state.referenceHits,
        isSearchingReferences = state.isSearchingReferences,
        activeDexEntry = state.activeDexEntry,
        onSearchChange = onSearchQueryChange,
        onSearchScopeChange = onSearchScopeChange,
        onSelectReferenceHit = onSelectReferenceHit,
        onOpenPackageFolder = onOpenPackageFolder,
        onNavigateUpFolder = onNavigateUpFolder,
        onSelectClass = onSelectClass,
        modifier = Modifier.weight(1f),
      )
    }
  }

  if (showExitConfirm) {
    AlertDialog(
      onDismissRequest = { showExitConfirm = false },
      title = { Text(stringResource(R.string.dialog_unapplied_title)) },
      text = {
        Text(stringResource(R.string.dialog_unapplied_body, state.patchedClassNames.size))
      },
      confirmButton = {
        Button(
          onClick = {
            showExitConfirm = false
            onRequestSaveAndSign()
          }
        ) {
          Text(stringResource(if (state.targetApkPath != null) R.string.btn_confirm_and_sign else R.string.btn_save_dex))
        }
      },
      dismissButton = {
        Row {
          TextButton(
            onClick = {
              showExitConfirm = false
              onCloseEditor()
            }
          ) {
            Text(stringResource(R.string.btn_exit_without_saving))
          }
          TextButton(onClick = { showExitConfirm = false }) {
            Text(stringResource(R.string.action_cancel))
          }
        }
      },
    )
  }
}

@Composable
fun DexPackageBrowserContent(
  classes: List<DexClassInfo>,
  currentPackagePath: String,
  selectedClass: DexClassInfo?,
  patchedClassNames: Set<String>,
  searchQuery: String,
  searchScope: DexSearchScope,
  referenceHits: List<DexReferenceHit> = emptyList(),
  isSearchingReferences: Boolean = false,
  activeDexEntry: String,
  onSearchChange: (String) -> Unit,
  onSearchScopeChange: (DexSearchScope) -> Unit,
  onSelectReferenceHit: (DexReferenceHit) -> Unit = {},
  onOpenPackageFolder: (String) -> Unit,
  onNavigateUpFolder: () -> Unit,
  onSelectClass: (DexClassInfo) -> Unit,
  modifier: Modifier = Modifier,
) {
  val trimmedQuery = searchQuery.trim()
  val isSearching = trimmedQuery.isNotEmpty()
  val isReferenceScope = searchScope == DexSearchScope.STRINGS || searchScope == DexSearchScope.USAGES

  val searchMatches = remember(classes, trimmedQuery, searchScope) {
    if (isReferenceScope) emptyList()
    else searchDexClasses(classes, trimmedQuery, searchScope)
  }

  val listing = remember(classes, currentPackagePath, patchedClassNames) {
    buildDexFolderListing(classes, currentPackagePath, patchedClassNames)
  }

  Column(modifier = modifier.fillMaxSize()) {
    // Search Bar
    OutlinedTextField(
      value = searchQuery,
      onValueChange = onSearchChange,
      placeholder = {
        Text(
          stringResource(
            when (searchScope) {
              DexSearchScope.ALL -> R.string.hint_search_all
              DexSearchScope.CLASSES -> R.string.hint_search_class_or_pkg
              DexSearchScope.METHODS -> R.string.hint_search_methods
              DexSearchScope.FIELDS -> R.string.hint_search_fields
              DexSearchScope.STRINGS -> R.string.hint_search_strings
              DexSearchScope.USAGES -> R.string.hint_search_usages
            }
          )
        )
      },
      leadingIcon = { Icon(Icons.Default.Search, null) },
      trailingIcon = {
        if (searchQuery.isNotEmpty()) {
          IconButton(onClick = { onSearchChange("") }) {
            Icon(Icons.Default.Close, stringResource(R.string.desc_clear_search))
          }
        }
      },
      singleLine = true,
      modifier = Modifier
        .fillMaxWidth()
        .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp)
        .testTag("dex_class_search_input"),
    )

    // Search Scope Selector (All / Classes / Methods / Fields / Strings / Usages)
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState())
        .padding(horizontal = 12.dp, vertical = 2.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      FilterChip(
        selected = searchScope == DexSearchScope.ALL,
        onClick = { onSearchScopeChange(DexSearchScope.ALL) },
        label = { Text(stringResource(R.string.search_scope_all)) },
        modifier = Modifier.height(34.dp).testTag("dex_search_scope_all"),
      )
      FilterChip(
        selected = searchScope == DexSearchScope.CLASSES,
        onClick = { onSearchScopeChange(DexSearchScope.CLASSES) },
        label = { Text(stringResource(R.string.search_scope_classes)) },
        modifier = Modifier.height(34.dp).testTag("dex_search_scope_classes"),
      )
      FilterChip(
        selected = searchScope == DexSearchScope.METHODS,
        onClick = { onSearchScopeChange(DexSearchScope.METHODS) },
        label = { Text(stringResource(R.string.search_scope_methods)) },
        modifier = Modifier.height(34.dp).testTag("dex_search_scope_methods"),
      )
      FilterChip(
        selected = searchScope == DexSearchScope.FIELDS,
        onClick = { onSearchScopeChange(DexSearchScope.FIELDS) },
        label = { Text(stringResource(R.string.search_scope_fields)) },
        modifier = Modifier.height(34.dp).testTag("dex_search_scope_fields"),
      )
      FilterChip(
        selected = searchScope == DexSearchScope.STRINGS,
        onClick = { onSearchScopeChange(DexSearchScope.STRINGS) },
        label = { Text(stringResource(R.string.search_scope_strings)) },
        modifier = Modifier.height(34.dp).testTag("dex_search_scope_strings"),
      )
      FilterChip(
        selected = searchScope == DexSearchScope.USAGES,
        onClick = { onSearchScopeChange(DexSearchScope.USAGES) },
        label = { Text(stringResource(R.string.search_scope_usages)) },
        modifier = Modifier.height(34.dp).testTag("dex_search_scope_usages"),
      )
    }

    if (!isSearching) {
      // Breadcrumb path bar (like MT Manager path navigation)
      val segments = remember(currentPackagePath) {
        if (currentPackagePath.isEmpty()) emptyList()
        else currentPackagePath.split('.')
      }

      Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 6.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          BreadcrumbChip(
            label = activeDexEntry,
            isCurrent = currentPackagePath.isEmpty(),
            onClick = { onOpenPackageFolder("") },
          )

          var cumulative = ""
          segments.forEachIndexed { idx, seg ->
            cumulative = if (cumulative.isEmpty()) seg else "$cumulative.$seg"
            val targetPath = cumulative
            Icon(
              imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(16.dp),
            )
            BreadcrumbChip(
              label = seg,
              isCurrent = idx == segments.lastIndex,
              onClick = { onOpenPackageFolder(targetPath) },
            )
          }
        }
      }
    } else {
      val count = if (isReferenceScope) referenceHits.size else searchMatches.size
      Text(
        text = stringResource(R.string.search_matches_count, count, activeDexEntry),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
      )
    }

    HorizontalDivider()

    LazyColumn(
      modifier = Modifier.fillMaxSize().testTag("dex_package_browser_list"),
    ) {
      if (isSearching && isReferenceScope) {
        if (isSearchingReferences) {
          item {
            Box(
              modifier = Modifier.fillMaxWidth().padding(32.dp),
              contentAlignment = Alignment.Center,
            ) {
              CircularProgressIndicator()
            }
          }
        } else if (trimmedQuery.length < 2) {
          item {
            EmptyBrowserNotice(stringResource(R.string.search_min_chars_notice))
          }
        } else if (referenceHits.isEmpty()) {
          item {
            EmptyBrowserNotice(stringResource(R.string.empty_usages_results, trimmedQuery))
          }
        } else {
          items(referenceHits) { hit ->
            DexReferenceHitRow(hit = hit, onClick = { onSelectReferenceHit(hit) })
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
          }
        }
      } else if (isSearching) {
        if (searchMatches.isEmpty()) {
          item {
            EmptyBrowserNotice(
              stringResource(
                when (searchScope) {
                  DexSearchScope.METHODS -> R.string.empty_search_methods
                  DexSearchScope.FIELDS -> R.string.empty_search_fields
                  else -> R.string.empty_search_classes
                },
                trimmedQuery,
              )
            )
          }
        } else {
          items(searchMatches, key = { it.cls.fullName }) { match ->
            DexClassRow(
              cls = match.cls,
              showFullPackage = true,
              isSelected = match.cls.fullName == selectedClass?.fullName,
              isPatched = match.cls.fullName in patchedClassNames,
              matchedMethods = match.matchedMethods,
              matchedFields = match.matchedFields,
              onClick = { onSelectClass(match.cls) },
            )
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
          }
        }
      } else {
        // Parent ".." row
        if (currentPackagePath.isNotEmpty()) {
          item(key = "__parent_up__") {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onNavigateUpFolder)
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .testTag("dex_folder_up_row"),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.size(36.dp),
              ) {
                Box(contentAlignment = Alignment.Center) {
                  Icon(
                    imageVector = Icons.Default.ArrowUpward,
                    contentDescription = stringResource(R.string.desc_up_folder),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                  )
                }
              }
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "..",
                  style = MaterialTheme.typography.bodyLarge,
                  fontWeight = FontWeight.Bold,
                  fontFamily = JetBrainsMonoFamily,
                )
                Text(
                  text = stringResource(R.string.up_folder_subtitle),
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
          }
        }

        // Package Folders
        items(listing.folders, key = { "dir:${it.fullPackagePath}" }) { folder ->
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clickable { onOpenPackageFolder(folder.fullPackagePath) }
              .padding(horizontal = 14.dp, vertical = 11.dp)
              .testTag("dex_folder_${folder.name}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Surface(
              shape = RoundedCornerShape(8.dp),
              color = MaterialTheme.colorScheme.secondaryContainer,
              modifier = Modifier.size(36.dp),
            ) {
              Box(contentAlignment = Alignment.Center) {
                Icon(
                  imageVector = Icons.Default.Folder,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.secondary,
                  modifier = Modifier.size(22.dp),
                )
              }
            }

            Column(modifier = Modifier.weight(1f)) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                Text(
                  text = folder.name,
                  style = MaterialTheme.typography.bodyLarge,
                  fontWeight = FontWeight.SemiBold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                if (folder.patchedCount > 0) {
                  Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                  ) {
                    Text(
                      text = stringResource(R.string.badge_modified_count, folder.patchedCount),
                      style = MaterialTheme.typography.labelSmall,
                      color = MaterialTheme.colorScheme.onTertiaryContainer,
                      modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                  }
                }
              }
              Text(
                text = stringResource(R.string.folder_classes_count, folder.totalClasses),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }

            Icon(
              imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
        }

        // Classes directly in current package
        items(listing.classes, key = { "cls:${it.fullName}" }) { cls ->
          DexClassRow(
            cls = cls,
            showFullPackage = false,
            isSelected = cls.fullName == selectedClass?.fullName,
            isPatched = cls.fullName in patchedClassNames,
            onClick = { onSelectClass(cls) },
          )
          HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
        }

        if (listing.folders.isEmpty() && listing.classes.isEmpty()) {
          item {
            EmptyBrowserNotice(stringResource(R.string.empty_folder_dex_classes))
          }
        }
      }
    }
  }
}

@Composable
private fun BreadcrumbChip(
  label: String,
  isCurrent: Boolean,
  onClick: () -> Unit,
) {
  Surface(
    shape = RoundedCornerShape(6.dp),
    color = if (isCurrent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
    modifier = Modifier.clickable(onClick = onClick),
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium,
      fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
      color = if (isCurrent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
    )
  }
}

@Composable
private fun DexClassRow(
  cls: DexClassInfo,
  showFullPackage: Boolean,
  isSelected: Boolean,
  isPatched: Boolean,
  matchedMethods: List<String> = emptyList(),
  matchedFields: List<String> = emptyList(),
  onClick: () -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .background(
        if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
        else MaterialTheme.colorScheme.surface
      )
      .clickable(onClick = onClick)
      .padding(horizontal = 14.dp, vertical = 11.dp)
      .testTag("dex_class_row_${cls.simpleName}"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Surface(
      shape = RoundedCornerShape(8.dp),
      color = when {
        cls.isInterface -> MaterialTheme.colorScheme.secondaryContainer
        cls.isEnum -> MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.primaryContainer
      },
      modifier = Modifier.size(36.dp),
    ) {
      Box(contentAlignment = Alignment.Center) {
        Text(
          text = when {
            cls.isInterface -> "I"
            cls.isEnum -> "E"
            else -> "C"
          },
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.Bold,
          color = when {
            cls.isInterface -> MaterialTheme.colorScheme.onSecondaryContainer
            cls.isEnum -> MaterialTheme.colorScheme.onTertiaryContainer
            else -> MaterialTheme.colorScheme.onPrimaryContainer
          },
        )
      }
    }

    Column(modifier = Modifier.weight(1f)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(
          text = "${cls.simpleName}.java",
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.SemiBold,
          fontFamily = JetBrainsMonoFamily,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f, fill = false),
        )
        if (isPatched) {
          Surface(
            shape = RoundedCornerShape(4.dp),
            color = MaterialTheme.colorScheme.tertiaryContainer,
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
              Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(11.dp),
              )
              Text(
                text = stringResource(R.string.badge_modified),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
              )
            }
          }
        }
      }

      val metricsText = stringResource(R.string.class_metrics, cls.methodCount, cls.fieldCount)
      Text(
        text = if (showFullPackage && cls.packageName.isNotEmpty()) {
          "${cls.packageName} • $metricsText"
        } else {
          metricsText
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )

      if (matchedMethods.isNotEmpty()) {
        val preview = matchedMethods.take(4).joinToString(", ") { "$it()" } +
          if (matchedMethods.size > 4) " (+${matchedMethods.size - 4})" else ""
        Text(
          text = stringResource(R.string.matched_methods_preview, preview),
          style = MaterialTheme.typography.labelSmall,
          fontFamily = JetBrainsMonoFamily,
          color = MaterialTheme.colorScheme.primary,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.padding(top = 2.dp),
        )
      }

      if (matchedFields.isNotEmpty()) {
        val preview = matchedFields.take(4).joinToString(", ") +
          if (matchedFields.size > 4) " (+${matchedFields.size - 4})" else ""
        Text(
          text = stringResource(R.string.matched_fields_preview, preview),
          style = MaterialTheme.typography.labelSmall,
          fontFamily = JetBrainsMonoFamily,
          color = MaterialTheme.colorScheme.tertiary,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.padding(top = 2.dp),
        )
      }
    }

    Surface(
      shape = RoundedCornerShape(6.dp),
      color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
      Text(
        text = stringResource(R.string.tab_java),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
      )
    }
  }
}

@Composable
private fun EmptyBrowserNotice(message: String) {
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .padding(32.dp),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text = message,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}
