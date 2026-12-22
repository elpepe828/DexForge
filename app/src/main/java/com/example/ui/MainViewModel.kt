package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.data.WorkspaceRepository
import com.example.engine.AiDeobfuscationEngine
import com.example.engine.ApkArchiveEngine
import com.example.engine.AxmlDecoder
import com.example.engine.ClassSymbolMapping
import com.example.engine.DeobfuscationPlan
import com.example.engine.DeobfuscationProgress
import com.example.engine.JavaDecompilerEngine
import com.example.engine.JavaDecompilerSession
import com.example.engine.JavaSymbolRenamer
import com.example.engine.JavaToDexCompiler
import com.example.engine.MappingStore
import com.example.engine.SmaliCompiler
import com.example.model.ApkMetadataSummary
import com.example.model.AssetPreviewKind
import com.example.model.AssetPreviewState
import com.example.model.DecompilerMode
import com.example.model.DeobfuscationPhase
import com.example.model.DeobfuscationUiState
import com.example.model.DexClassInfo
import com.example.model.DexEditorState
import com.example.model.DexSearchScope
import com.example.model.FileEntry
import com.example.model.KeystoreProfile
import com.example.model.PaneSourceType
import com.example.model.PaneState
import com.example.model.PatchHistoryEntry
import com.example.model.SignatureReport
import com.example.model.ZipAlignReport
import com.example.util.LocaleManager
import com.android.tools.smali.dexlib2.iface.ClassDef
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class MainNavDestination {
  DUAL_FILES,
  SIGNER_STUDIO,
}

data class TextEditorModalState(
  val title: String,
  val content: String,
  val originalContent: String,
  val filePath: String?,
  val archivePath: String?,
  val archiveEntryPath: String?,
  val isReadOnly: Boolean = false,
  val isBinaryXml: Boolean = false,
  val originalBinaryBytes: ByteArray? = null,
)

data class MainUiState(
  val destination: MainNavDestination = MainNavDestination.DUAL_FILES,
  val activePaneId: Int = 0,
  val leftPane: PaneState = PaneState(paneId = 0, title = "Workspace"),
  val rightPane: PaneState = PaneState(paneId = 1, title = "Exportados"),
  val apkInspector: ApkMetadataSummary? = null,
  val dexEditor: DexEditorState? = null,
  val textEditor: TextEditorModalState? = null,
  val assetPreview: AssetPreviewState? = null,
  val keystoreProfiles: List<KeystoreProfile> = emptyList(),
  val selectedKeystoreId: String? = null,
  val signerApkPath: String? = null,
  val signerVerification: SignatureReport? = null,
  val signerZipAlign: ZipAlignReport? = null,
  val isSigning: Boolean = false,
  val signV1: Boolean = true,
  val signV2: Boolean = true,
  val signV3: Boolean = true,
  val statusMessage: String? = null,
  val isBusy: Boolean = false,
  val pendingExportFile: File? = null,
  val appLanguageTag: String = "",
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

  private val repo = WorkspaceRepository(application)
  private val _uiState = MutableStateFlow(
    MainUiState(appLanguageTag = LocaleManager.getSavedLanguageTag(application))
  )
  val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

  private var activeDecompilerSession: JavaDecompilerSession? = null
  private var activeDexWorkingDir: File? = null
  private val activeDexWorkingFiles = ConcurrentHashMap<String, File>()
  private val modifiedDexEntries = ConcurrentHashMap.newKeySet<String>()
  private val originalClassSnapshots = ConcurrentHashMap<String, List<ClassDef>>()
  private var activeMappings = linkedMapOf<String, ClassSymbolMapping>()
  private var activeMappingKey: String = ""
  private var siblingDexExtractionJob: Job? = null
  private var refSearchJob: Job? = null
  private var deobfuscationJob: Job? = null
  private var deobfuscationTickerJob: Job? = null
  private val nextDeobfuscationPromptAtSeconds = AtomicInteger(DEFAULT_DEOBFUSCATION_CHECK_IN_SECONDS)

  internal var deobfuscationCheckInIntervalSeconds: Int = DEFAULT_DEOBFUSCATION_CHECK_IN_SECONDS
  internal var deobfuscationIoDispatcher: CoroutineDispatcher = Dispatchers.IO
  internal var deobfuscationAnalyzer: suspend (
    fullClassName: String,
    simpleClassName: String,
    javaSource: String,
    languageTag: String,
    useFastModel: Boolean,
    onProgress: (DeobfuscationProgress) -> Unit,
  ) -> DeobfuscationPlan = { full, simple, code, lang, fast, onProgress ->
    val relatedCtx = runCatching {
      activeDecompilerSession?.buildRelatedClassSignatures(full, code, activeMappings).orEmpty()
    }.getOrDefault("")
    AiDeobfuscationEngine.analyzeClassForDeobfuscation(
      context = getApplication(),
      fullClassName = full,
      simpleClassName = simple,
      javaSource = code,
      languageTag = lang,
      useFastModel = fast,
      relatedClassContext = relatedCtx,
      onProgress = onProgress,
    )
  }

  companion object {
    const val DEFAULT_DEOBFUSCATION_CHECK_IN_SECONDS = 90
  }

  init {
    viewModelScope.launch(Dispatchers.IO) {
      val profiles = repo.ensureInitialized()
      _uiState.update {
        it.copy(
          keystoreProfiles = profiles,
          selectedKeystoreId = profiles.firstOrNull()?.id,
          leftPane = it.leftPane.copy(
            currentPath = repo.apksDir.absolutePath,
            title = str(R.string.quick_folder_apks),
          ),
          rightPane = it.rightPane.copy(
            currentPath = repo.exportsDir.absolutePath,
            title = str(R.string.quick_folder_exports),
          ),
        )
      }
      refreshPane(0)
      refreshPane(1)
    }
  }

  private fun str(@StringRes resId: Int, vararg formatArgs: Any): String {
    val localized = LocaleManager.createLocalizedContext(getApplication(), _uiState.value.appLanguageTag)
    return if (formatArgs.isEmpty()) {
      localized.getString(resId)
    } else {
      localized.getString(resId, *formatArgs)
    }
  }

  private fun localizedQuickFolderTitle(folderKey: String): String {
    return when (folderKey) {
      "APKs" -> str(R.string.quick_folder_apks)
      "Proyectos" -> str(R.string.quick_folder_projects)
      "Firmas" -> str(R.string.quick_folder_keystores)
      "Exportados" -> str(R.string.quick_folder_exports)
      else -> "Workspace"
    }
  }

  private fun relocalizePaneTitleIfKnown(pane: PaneState): PaneState {
    if (pane.sourceType == PaneSourceType.SAF_TREE && pane.safCurrentUri == pane.safRootUri) {
      return pane.copy(title = str(R.string.label_saf_folder))
    }
    if (pane.sourceType != PaneSourceType.LOCAL_WORKSPACE) return pane
    val path = pane.currentPath
    val title = when (path) {
      repo.apksDir.absolutePath -> str(R.string.quick_folder_apks)
      repo.projectsDir.absolutePath -> str(R.string.quick_folder_projects)
      repo.keystoresDir.absolutePath -> str(R.string.quick_folder_keystores)
      repo.exportsDir.absolutePath -> str(R.string.quick_folder_exports)
      repo.workspaceRoot.absolutePath -> "Workspace"
      else -> pane.title
    }
    return pane.copy(title = title)
  }

  fun setAppLanguage(tag: String) {
    LocaleManager.saveLanguageTag(getApplication(), tag)
    _uiState.update { state ->
      state.copy(
        appLanguageTag = tag,
        leftPane = relocalizePaneTitleIfKnown(state.leftPane),
        rightPane = relocalizePaneTitleIfKnown(state.rightPane),
      )
    }
    postMessage(str(R.string.msg_language_updated))
  }

  fun setDestination(dest: MainNavDestination) {
    _uiState.update { it.copy(destination = dest) }
  }

  fun setActivePane(paneId: Int) {
    _uiState.update { it.copy(activePaneId = paneId) }
  }

  fun clearStatusMessage() {
    _uiState.update { it.copy(statusMessage = null) }
  }

  fun postMessage(msg: String) {
    _uiState.update { it.copy(statusMessage = msg) }
  }

  fun refreshBothPanes() {
    refreshPane(0)
    refreshPane(1)
  }

  fun refreshPane(paneId: Int) {
    viewModelScope.launch(Dispatchers.IO) {
      val pane = if (paneId == 0) _uiState.value.leftPane else _uiState.value.rightPane
      updatePane(paneId) { it.copy(isLoading = true) }

      val entries = when (pane.sourceType) {
        PaneSourceType.LOCAL_WORKSPACE -> {
          val dir = File(pane.currentPath.ifBlank { repo.workspaceRoot.absolutePath })
          repo.listLocalDirectory(dir)
        }
        PaneSourceType.ARCHIVE_APK -> {
          val archFile = pane.archiveFilePath?.let { File(it) }
          if (archFile != null && archFile.exists()) {
            ApkArchiveEngine.listArchiveDirectory(archFile, pane.archiveInternalDir)
          } else {
            emptyList()
          }
        }
        PaneSourceType.SAF_TREE -> {
          val uri = pane.safCurrentUri ?: pane.safRootUri
          if (uri != null) repo.listSafDirectory(uri) else emptyList()
        }
      }

      val canUp = when (pane.sourceType) {
        PaneSourceType.LOCAL_WORKSPACE -> {
          val curr = File(pane.currentPath).canonicalPath
          curr != repo.workspaceRoot.canonicalPath
        }
        PaneSourceType.ARCHIVE_APK -> true
        PaneSourceType.SAF_TREE -> pane.safCurrentUri != null && pane.safCurrentUri != pane.safRootUri
      }

      updatePane(paneId) {
        it.copy(
          entries = entries,
          isLoading = false,
          canNavigateUp = canUp,
          selectedPaths = emptySet(),
        )
      }
    }
  }

  fun navigateInto(paneId: Int, entry: FileEntry) {
    val pane = if (paneId == 0) _uiState.value.leftPane else _uiState.value.rightPane
    when {
      entry.isArchiveEntry && entry.isDirectory -> {
        updatePane(paneId) {
          it.copy(
            archiveInternalDir = entry.path,
            title = "${File(it.archiveFilePath ?: "").name}/${entry.name}",
          )
        }
        refreshPane(paneId)
      }
      entry.isArchiveEntry && !entry.isDirectory -> {
        val archPath = pane.archiveFilePath ?: return
        if (entry.isDex) {
          openDexEntryFromApk(archPath, entry.path)
        } else if (entry.isImage || entry.isFont) {
          openArchiveAssetPreview(archPath, entry.path, if (entry.isImage) AssetPreviewKind.IMAGE else AssetPreviewKind.FONT)
        } else if (entry.isEditableText || entry.extension == "xml") {
          openArchiveTextEntry(archPath, entry.path)
        } else {
          postMessage(str(R.string.msg_internal_archive_file, entry.name, formatSize(entry.sizeBytes)))
        }
      }
      entry.isSafEntry && entry.isDirectory -> {
        updatePane(paneId) {
          it.copy(safCurrentUri = entry.safUri, title = entry.name)
        }
        refreshPane(paneId)
      }
      entry.isSafEntry && !entry.isDirectory -> {
        entry.safUri?.let { uri ->
          importUriToPane(paneId, uri, openIfApk = true)
        }
      }
      entry.isDirectory -> {
        updatePane(paneId) {
          it.copy(
            sourceType = PaneSourceType.LOCAL_WORKSPACE,
            currentPath = entry.path,
            title = entry.name,
          )
        }
        refreshPane(paneId)
      }
      entry.isApk -> {
        inspectApk(File(entry.path))
      }
      entry.isSplitBundle -> {
        mergeSplitBundle(File(entry.path))
      }
      entry.isZipLike -> {
        openArchiveInPane(paneId, File(entry.path))
      }
      entry.isDex -> {
        openStandaloneDex(File(entry.path))
      }
      entry.isImage || entry.isFont -> {
        openLocalAssetPreview(File(entry.path), if (entry.isImage) AssetPreviewKind.IMAGE else AssetPreviewKind.FONT)
      }
      entry.isEditableText -> {
        openLocalTextFile(File(entry.path))
      }
      else -> {
        postMessage(str(R.string.msg_file_info, entry.name, formatSize(entry.sizeBytes)))
      }
    }
  }

  fun navigateUp(paneId: Int) {
    val pane = if (paneId == 0) _uiState.value.leftPane else _uiState.value.rightPane
    when (pane.sourceType) {
      PaneSourceType.ARCHIVE_APK -> {
        val internal = pane.archiveInternalDir.trim('/')
        if (internal.isEmpty()) {
          val archFile = pane.archiveFilePath?.let { File(it) }
          val parentDir = archFile?.parentFile ?: repo.workspaceRoot
          updatePane(paneId) {
            it.copy(
              sourceType = PaneSourceType.LOCAL_WORKSPACE,
              currentPath = parentDir.absolutePath,
              archiveFilePath = null,
              archiveInternalDir = "",
              title = parentDir.name.ifEmpty { "Workspace" },
            )
          }
        } else {
          val parentInternal = internal.substringBeforeLast('/', "")
          updatePane(paneId) {
            it.copy(
              archiveInternalDir = parentInternal,
              title = File(it.archiveFilePath ?: "").name + if (parentInternal.isEmpty()) "" else "/$parentInternal",
            )
          }
        }
        refreshPane(paneId)
      }
      PaneSourceType.LOCAL_WORKSPACE -> {
        val current = File(pane.currentPath)
        if (current.canonicalPath == repo.workspaceRoot.canonicalPath) return
        val parent = current.parentFile ?: repo.workspaceRoot
        updatePane(paneId) {
          it.copy(
            currentPath = parent.absolutePath,
            title = if (parent.canonicalPath == repo.workspaceRoot.canonicalPath) "Workspace" else parent.name,
          )
        }
        refreshPane(paneId)
      }
      PaneSourceType.SAF_TREE -> {
        updatePane(paneId) {
          it.copy(safCurrentUri = it.safRootUri, title = str(R.string.label_saf_folder))
        }
        refreshPane(paneId)
      }
    }
  }

  fun switchPaneToWorkspaceQuickFolder(paneId: Int, folderName: String) {
    val target = when (folderName) {
      "APKs" -> repo.apksDir
      "Proyectos" -> repo.projectsDir
      "Firmas" -> repo.keystoresDir
      "Exportados" -> repo.exportsDir
      else -> repo.workspaceRoot
    }
    updatePane(paneId) {
      it.copy(
        sourceType = PaneSourceType.LOCAL_WORKSPACE,
        currentPath = target.absolutePath,
        archiveFilePath = null,
        archiveInternalDir = "",
        safRootUri = null,
        safCurrentUri = null,
        title = localizedQuickFolderTitle(folderName),
      )
    }
    refreshPane(paneId)
  }

  fun mountSafTreeInPane(paneId: Int, treeUri: Uri) {
    updatePane(paneId) {
      it.copy(
        sourceType = PaneSourceType.SAF_TREE,
        safRootUri = treeUri,
        safCurrentUri = treeUri,
        archiveFilePath = null,
        title = str(R.string.label_saf_folder),
      )
    }
    refreshPane(paneId)
  }

  fun updatePaneSearch(paneId: Int, query: String) {
    updatePane(paneId) { it.copy(searchQuery = query) }
  }

  fun toggleEntrySelection(paneId: Int, entryPath: String) {
    updatePane(paneId) { pane ->
      val next = if (entryPath in pane.selectedPaths) {
        pane.selectedPaths - entryPath
      } else {
        pane.selectedPaths + entryPath
      }
      pane.copy(selectedPaths = next)
    }
  }

  fun clearSelection(paneId: Int) {
    updatePane(paneId) { it.copy(selectedPaths = emptySet()) }
  }

  fun openArchiveInPane(paneId: Int, archiveFile: File) {
    updatePane(paneId) {
      it.copy(
        sourceType = PaneSourceType.ARCHIVE_APK,
        archiveFilePath = archiveFile.absolutePath,
        archiveInternalDir = "",
        title = archiveFile.name,
      )
    }
    refreshPane(paneId)
  }

  fun importUriToPane(paneId: Int, uri: Uri, openIfApk: Boolean = false) {
    viewModelScope.launch(Dispatchers.IO) {
      updatePane(paneId) { it.copy(isLoading = true) }
      runCatching {
        val pane = if (paneId == 0) _uiState.value.leftPane else _uiState.value.rightPane
        val targetDir = if (pane.sourceType == PaneSourceType.LOCAL_WORKSPACE) {
          File(pane.currentPath)
        } else {
          repo.apksDir
        }
        val imported = repo.importDocumentUri(uri, targetDir)
        refreshBothPanes()
        if (openIfApk && imported.extension.equals("apk", ignoreCase = true)) {
          inspectApk(imported)
        }
        postMessage(str(R.string.msg_imported, imported.name))
      }.onFailure { e ->
        updatePane(paneId) { it.copy(isLoading = false) }
        postMessage(str(R.string.msg_import_error, e.message.orEmpty()))
      }
    }
  }

  fun createSampleApkInActivePane() {
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { it.copy(isBusy = true) }
      runCatching {
        val profile = currentSelectedKeystore()
          ?: throw IllegalStateException(str(R.string.msg_no_keystore_available))
        val targetDir = repo.apksDir
        val outFile = File(targetDir, "Sandbox_${System.currentTimeMillis() % 10000}.apk")
        JavaToDexCompiler.createSampleApk(repo.cacheDir, outFile, profile)
        refreshBothPanes()
        postMessage(str(R.string.msg_apk_saved_signed, outFile.name))
      }.onFailure { e ->
        postMessage(str(R.string.msg_error_creating_apk, e.message.orEmpty()))
      }
      _uiState.update { it.copy(isBusy = false) }
    }
  }

  fun createNewItem(paneId: Int, name: String, isDirectory: Boolean) {
    val cleanName = name.trim().replace(Regex("""[/\\]"""), "")
    if (cleanName.isEmpty()) return
    viewModelScope.launch(Dispatchers.IO) {
      val pane = if (paneId == 0) _uiState.value.leftPane else _uiState.value.rightPane
      if (pane.sourceType != PaneSourceType.LOCAL_WORKSPACE) {
        postMessage(str(R.string.msg_switch_to_local_to_create))
        return@launch
      }
      val target = File(pane.currentPath, cleanName)
      if (isDirectory) {
        target.mkdirs()
      } else {
        target.parentFile?.mkdirs()
        target.writeText("")
      }
      refreshPane(paneId)
      postMessage(str(R.string.msg_created, cleanName))
    }
  }

  fun renameEntry(paneId: Int, entry: FileEntry, newName: String) {
    val clean = newName.trim().replace(Regex("""[/\\]"""), "")
    if (clean.isEmpty()) return
    viewModelScope.launch(Dispatchers.IO) {
      val pane = if (paneId == 0) _uiState.value.leftPane else _uiState.value.rightPane
      if (pane.sourceType == PaneSourceType.LOCAL_WORKSPACE) {
        val src = File(entry.path)
        val dst = File(src.parentFile, clean)
        if (src.renameTo(dst)) {
          refreshBothPanes()
          postMessage(str(R.string.msg_renamed, clean))
        } else {
          postMessage(str(R.string.msg_rename_failed, entry.name))
        }
      }
    }
  }

  fun deleteSelected(paneId: Int) {
    viewModelScope.launch(Dispatchers.IO) {
      val pane = if (paneId == 0) _uiState.value.leftPane else _uiState.value.rightPane
      if (pane.selectedPaths.isEmpty()) return@launch
      when (pane.sourceType) {
        PaneSourceType.LOCAL_WORKSPACE -> {
          var count = 0
          for (p in pane.selectedPaths) {
            val f = File(p)
            if (f.deleteRecursively()) count++
          }
          refreshBothPanes()
          postMessage(str(R.string.msg_deleted_count, count))
        }
        PaneSourceType.ARCHIVE_APK -> {
          val archPath = pane.archiveFilePath ?: return@launch
          val archFile = File(archPath)
          ApkArchiveEngine.replaceOrAddEntries(
            sourceArchive = archFile,
            outputArchive = archFile,
            replacements = emptyMap(),
            deletions = pane.selectedPaths,
            stripSignatures = archFile.extension.equals("apk", true),
          )
          refreshPane(paneId)
          postMessage(str(R.string.msg_deleted_from_archive))
        }
        PaneSourceType.SAF_TREE -> {
          postMessage(str(R.string.msg_saf_delete_hint))
        }
      }
    }
  }

  fun transferSelectedToOtherPane(sourcePaneId: Int, move: Boolean) {
    viewModelScope.launch(Dispatchers.IO) {
      val srcPane = if (sourcePaneId == 0) _uiState.value.leftPane else _uiState.value.rightPane
      val dstPane = if (sourcePaneId == 0) _uiState.value.rightPane else _uiState.value.leftPane
      if (srcPane.selectedPaths.isEmpty()) {
        postMessage(str(R.string.msg_select_items_first))
        return@launch
      }

      // Case 1: Local -> Local
      if (srcPane.sourceType == PaneSourceType.LOCAL_WORKSPACE && dstPane.sourceType == PaneSourceType.LOCAL_WORKSPACE) {
        val dstDir = File(dstPane.currentPath)
        var count = 0
        for (p in srcPane.selectedPaths) {
          repo.copyLocalItem(File(p), dstDir, move)
          count++
        }
        refreshBothPanes()
        postMessage(
          str(if (move) R.string.msg_moved_count else R.string.msg_copied_count, count, dstPane.title)
        )
        return@launch
      }

      // Case 2: Archive -> Local (Extract)
      if (srcPane.sourceType == PaneSourceType.ARCHIVE_APK && dstPane.sourceType == PaneSourceType.LOCAL_WORKSPACE) {
        val archFile = File(srcPane.archiveFilePath ?: return@launch)
        val dstDir = File(dstPane.currentPath)
        var count = 0
        for (entryPath in srcPane.selectedPaths) {
          val entry = srcPane.entries.firstOrNull { it.path == entryPath } ?: continue
          if (entry.isDirectory) {
            count += ApkArchiveEngine.extractArchiveDirectory(archFile, entry.path, File(dstDir, entry.name))
          } else {
            ApkArchiveEngine.extractArchiveEntry(archFile, entry.path, File(dstDir, entry.name))
            count++
          }
        }
        refreshBothPanes()
        postMessage(str(R.string.msg_extracted_count, count, dstPane.title))
        return@launch
      }

      // Case 3: Local -> Archive (Inject/Replace into APK/ZIP)
      if (srcPane.sourceType == PaneSourceType.LOCAL_WORKSPACE && dstPane.sourceType == PaneSourceType.ARCHIVE_APK) {
        val archFile = File(dstPane.archiveFilePath ?: return@launch)
        val prefix = dstPane.archiveInternalDir.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        val replacements = mutableMapOf<String, ByteArray>()
        for (p in srcPane.selectedPaths) {
          val f = File(p)
          if (f.isFile) {
            replacements["$prefix${f.name}"] = f.readBytes()
          }
        }
        if (replacements.isNotEmpty()) {
          ApkArchiveEngine.replaceOrAddEntries(
            sourceArchive = archFile,
            outputArchive = archFile,
            replacements = replacements,
            stripSignatures = archFile.extension.equals("apk", true),
          )
          refreshBothPanes()
          postMessage(str(R.string.msg_added_to_archive, replacements.size, archFile.name))
        }
      }
    }
  }

  fun zipSelectedInPane(paneId: Int) {
    viewModelScope.launch(Dispatchers.IO) {
      val pane = if (paneId == 0) _uiState.value.leftPane else _uiState.value.rightPane
      if (pane.sourceType != PaneSourceType.LOCAL_WORKSPACE || pane.selectedPaths.isEmpty()) return@launch
      val files = pane.selectedPaths.map { File(it) }
      val dest = File(pane.currentPath, "${files.first().nameWithoutExtension}.zip")
      repo.zipFiles(files, dest)
      refreshPane(paneId)
      postMessage(str(R.string.msg_zipped_to, dest.name))
    }
  }

  // --- APK Inspector ---

  fun inspectApk(apkFile: File) {
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { it.copy(isBusy = true) }
      runCatching {
        val summary = ApkArchiveEngine.inspectApk(apkFile)
        _uiState.update { it.copy(apkInspector = summary, isBusy = false) }
      }.onFailure { e ->
        _uiState.update { it.copy(isBusy = false) }
        postMessage(str(R.string.msg_apk_open_error, e.message.orEmpty()))
      }
    }
  }

  fun dismissApkInspector() {
    _uiState.update { it.copy(apkInspector = null) }
  }

  fun openApkInsidePane(apkPath: String) {
    val paneId = _uiState.value.activePaneId
    _uiState.update { it.copy(apkInspector = null) }
    openArchiveInPane(paneId, File(apkPath))
  }

  fun sendApkToSigner(apkPath: String) {
    viewModelScope.launch(Dispatchers.IO) {
      val file = File(apkPath)
      val report = ApkArchiveEngine.verifyApkSignature(file)
      val align = ApkArchiveEngine.verifyZipAlignment(file)
      _uiState.update {
        it.copy(
          apkInspector = null,
          destination = MainNavDestination.SIGNER_STUDIO,
          signerApkPath = apkPath,
          signerVerification = report,
          signerZipAlign = align,
        )
      }
    }
  }

  // --- Asset Preview (Images & Fonts) ---

  fun openLocalAssetPreview(file: File, kind: AssetPreviewKind) {
    viewModelScope.launch(Dispatchers.IO) {
      val (w, h) = if (kind == AssetPreviewKind.IMAGE) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }
        opts.outWidth.coerceAtLeast(0) to opts.outHeight.coerceAtLeast(0)
      } else 0 to 0
      _uiState.update {
        it.copy(
          assetPreview = AssetPreviewState(
            title = file.name,
            kind = kind,
            tempFilePath = file.absolutePath,
            sizeBytes = file.length(),
            imageWidth = w,
            imageHeight = h,
          )
        )
      }
    }
  }

  fun openArchiveAssetPreview(archivePath: String, entryPath: String, kind: AssetPreviewKind) {
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        val ext = entryPath.substringAfterLast('.', "bin")
        val tmp = File(repo.cacheDir, "preview_${System.nanoTime()}.$ext")
        ApkArchiveEngine.extractArchiveEntry(File(archivePath), entryPath, tmp)
        val (w, h) = if (kind == AssetPreviewKind.IMAGE) {
          val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
          BitmapFactory.decodeFile(tmp.absolutePath, opts)
          opts.outWidth.coerceAtLeast(0) to opts.outHeight.coerceAtLeast(0)
        } else 0 to 0
        _uiState.update {
          it.copy(
            assetPreview = AssetPreviewState(
              title = entryPath,
              kind = kind,
              tempFilePath = tmp.absolutePath,
              sizeBytes = tmp.length(),
              imageWidth = w,
              imageHeight = h,
            )
          )
        }
      }.onFailure { e ->
        postMessage(str(R.string.msg_asset_preview_error, e.message.orEmpty()))
      }
    }
  }

  fun closeAssetPreview() {
    val curr = _uiState.value.assetPreview
    if (curr != null && curr.tempFilePath.startsWith(repo.cacheDir.absolutePath)) {
      runCatching { File(curr.tempFilePath).delete() }
    }
    _uiState.update { it.copy(assetPreview = null) }
  }

  // --- Split APK Bundle Merger & ZipAlign ---

  fun mergeSplitBundle(bundleFile: File) {
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { it.copy(isBusy = true) }
      runCatching {
        val outApk = File(repo.exportsDir, "${bundleFile.nameWithoutExtension}_merged.apk")
        val count = ApkArchiveEngine.mergeSplitApkBundle(
          bundleFile = bundleFile,
          outputApk = outApk,
          workRoot = repo.cacheDir,
        )
        refreshBothPanes()
        postMessage(str(R.string.msg_split_merged, count, outApk.name))
        inspectApk(outApk)
      }.onFailure { e ->
        postMessage(str(R.string.msg_split_merge_error, e.message.orEmpty()))
      }
      _uiState.update { it.copy(isBusy = false) }
    }
  }

  fun zipAlignCurrentTargetApk() {
    val apkPath = _uiState.value.signerApkPath ?: return
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { it.copy(isSigning = true) }
      runCatching {
        val input = File(apkPath)
        val out = File(repo.exportsDir, "${input.nameWithoutExtension.removeSuffix("_aligned")}_aligned.apk")
        val report = ApkArchiveEngine.zipAlignApk(input, out)
        val sig = ApkArchiveEngine.verifyApkSignature(out)
        refreshBothPanes()
        _uiState.update {
          it.copy(
            isSigning = false,
            signerApkPath = out.absolutePath,
            signerZipAlign = report,
            signerVerification = sig,
          )
        }
        postMessage(str(R.string.msg_zipalign_done, out.name))
      }.onFailure { e ->
        _uiState.update { it.copy(isSigning = false) }
        postMessage(str(R.string.msg_zipalign_error, e.message.orEmpty()))
      }
    }
  }

  // --- Text File Editor ---

  fun openLocalTextFile(file: File) {
    viewModelScope.launch(Dispatchers.IO) {
      if (file.length() > 1_500_000L) {
        postMessage(str(R.string.msg_file_too_large_text))
        return@launch
      }
      val text = file.readText(StandardCharsets.UTF_8)
      _uiState.update {
        it.copy(
          textEditor = TextEditorModalState(
            title = file.name,
            content = text,
            originalContent = text,
            filePath = file.absolutePath,
            archivePath = null,
            archiveEntryPath = null,
          )
        )
      }
    }
  }

  fun openArchiveTextEntry(archivePath: String, entryPath: String) {
    viewModelScope.launch(Dispatchers.IO) {
      val raw = ApkArchiveEngine.readArchiveEntryBytes(File(archivePath), entryPath)
      val isBinaryXml = entryPath.endsWith(".xml", true) && AxmlDecoder.isBinaryXml(raw)
      val decoded = if (isBinaryXml) {
        AxmlDecoder.decode(raw)
      } else {
        String(raw, StandardCharsets.UTF_8)
      }
      _uiState.update {
        it.copy(
          textEditor = TextEditorModalState(
            title = if (isBinaryXml) str(R.string.label_axml_decoded, entryPath) else entryPath,
            content = decoded,
            originalContent = decoded,
            filePath = null,
            archivePath = archivePath,
            archiveEntryPath = entryPath,
            isReadOnly = false,
            isBinaryXml = isBinaryXml,
            originalBinaryBytes = if (isBinaryXml) raw else null,
          )
        )
      }
    }
  }

  fun updateTextEditorContent(newText: String) {
    _uiState.update { state ->
      state.copy(textEditor = state.textEditor?.copy(content = newText))
    }
  }

  fun saveTextEditor() {
    val editor = _uiState.value.textEditor ?: return
    if (editor.isReadOnly) {
      _uiState.update { it.copy(textEditor = null) }
      return
    }
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        if (editor.filePath != null) {
          File(editor.filePath).writeText(editor.content, StandardCharsets.UTF_8)
          refreshBothPanes()
          postMessage(str(R.string.msg_saved_file, editor.title))
        } else if (editor.archivePath != null && editor.archiveEntryPath != null) {
          val arch = File(editor.archivePath)
          val bytesToWrite = if (editor.isBinaryXml) {
            AxmlDecoder.encode(editor.content, editor.originalBinaryBytes)
          } else {
            editor.content.toByteArray(StandardCharsets.UTF_8)
          }
          ApkArchiveEngine.replaceOrAddEntries(
            sourceArchive = arch,
            outputArchive = arch,
            replacements = mapOf(editor.archiveEntryPath to bytesToWrite),
            stripSignatures = arch.extension.equals("apk", true),
          )
          refreshBothPanes()
          postMessage(
            if (editor.isBinaryXml) str(R.string.msg_axml_recompiled_saved, editor.archiveEntryPath, arch.name)
            else str(R.string.msg_saved_in_archive_resign, arch.name)
          )
        }
        _uiState.update { it.copy(textEditor = null) }
      }.onFailure { e ->
        postMessage(str(R.string.msg_save_error, e.message.orEmpty()))
      }
    }
  }

  fun closeTextEditor() {
    _uiState.update { it.copy(textEditor = null) }
  }

  // --- DEX -> Java Editor ---

  fun openApkInDexEditor(apkPath: String, initialDexName: String? = null) {
    viewModelScope.launch(Dispatchers.IO) {
      closeDexEditorInternal()
      val apkFile = File(apkPath)
      val dexFiles = ApkArchiveEngine.listDexFilesFast(apkFile)
      if (dexFiles.isEmpty()) {
        postMessage(str(R.string.msg_apk_no_dex))
        return@launch
      }

      val workDir = File(repo.cacheDir, "dex_edit_${System.nanoTime()}").apply { mkdirs() }
      activeDexWorkingDir = workDir
      val targetDexName = initialDexName?.takeIf { it in dexFiles } ?: dexFiles.first()
      val primaryDexOut = File(workDir, targetDexName)
      ApkArchiveEngine.extractArchiveEntry(apkFile, targetDexName, primaryDexOut)
      activeDexWorkingFiles[targetDexName] = primaryDexOut

      val remainingDexNames = dexFiles.filter { it != targetDexName }
      if (remainingDexNames.isNotEmpty()) {
        siblingDexExtractionJob = viewModelScope.launch(Dispatchers.IO) {
          val extractedSiblings = ApkArchiveEngine.extractDexEntriesToDir(apkFile, remainingDexNames, workDir)
          activeDexWorkingFiles.putAll(extractedSiblings)
        }
      }

      _uiState.update {
        it.copy(
          apkInspector = null,
          dexEditor = DexEditorState(
            targetFilePath = primaryDexOut.absolutePath,
            targetApkPath = apkFile.absolutePath,
            targetDisplayName = apkFile.name,
            dexEntries = dexFiles,
            activeDexEntry = targetDexName,
            isLoadingIndex = true,
          ),
        )
      }
      loadDexSessionIntoEditor(primaryDexOut, targetDexName)
    }
  }

  fun openDexEntryFromApk(apkPath: String, dexEntryName: String) {
    openApkInDexEditor(apkPath, initialDexName = dexEntryName)
  }

  fun openStandaloneDex(dexFile: File) {
    viewModelScope.launch(Dispatchers.IO) {
      closeDexEditorInternal()
      val workDir = File(repo.cacheDir, "dex_edit_${System.nanoTime()}").apply { mkdirs() }
      val workingDex = File(workDir, dexFile.name)
      dexFile.copyTo(workingDex, overwrite = true)
      activeDexWorkingDir = workDir
      activeDexWorkingFiles[dexFile.name] = workingDex

      _uiState.update {
        it.copy(
          dexEditor = DexEditorState(
            targetFilePath = workingDex.absolutePath,
            targetApkPath = null,
            targetDisplayName = dexFile.name,
            dexEntries = listOf(dexFile.name),
            activeDexEntry = dexFile.name,
            isLoadingIndex = true,
          )
        )
      }
      loadDexSessionIntoEditor(workingDex, dexFile.name)
    }
  }

  private fun loadDexSessionIntoEditor(dexFile: File, dexEntryName: String) {
    runCatching {
      activeDecompilerSession?.close()
      val session = JavaDecompilerEngine.openDexSession(repo.cacheDir, dexFile, dexEntryName)
      activeDecompilerSession = session
      val classes = session.listClasses()

      activeMappingKey = _uiState.value.dexEditor?.targetDisplayName ?: dexEntryName
      activeMappings = MappingStore.load(repo.mappingsDir, activeMappingKey)
      val mappingCount = MappingStore.totalSymbolCount(activeMappings)
      val mappingText = if (mappingCount > 0) MappingStore.formatMappingText(activeMappings) else ""

      _uiState.update { state ->
        state.copy(
          dexEditor = state.dexEditor?.copy(
            targetFilePath = dexFile.absolutePath,
            activeDexEntry = dexEntryName,
            classes = classes,
            currentPackagePath = "",
            showClassBrowser = true,
            searchQuery = "",
            referenceHits = emptyList(),
            isSearchingReferences = false,
            isLoadingIndex = false,
            selectedClass = null,
            javaCode = "",
            originalJavaCode = "",
            smaliCode = "",
            originalSmaliCode = "",
            isDirty = false,
            isSmaliDirty = false,
            undoStack = emptyList(),
            redoStack = emptyList(),
            mappingCount = mappingCount,
            mappingSummaryText = mappingText,
          )
        )
      }
    }.onFailure { e ->
      _uiState.update { state ->
        state.copy(dexEditor = state.dexEditor?.copy(isLoadingIndex = false))
      }
      postMessage(str(R.string.msg_dex_load_error, e.message.orEmpty()))
    }
  }

  fun switchActiveDexEntry(dexEntryName: String) {
    viewModelScope.launch(Dispatchers.IO) {
      siblingDexExtractionJob?.join()
      val workingDex = activeDexWorkingFiles[dexEntryName] ?: return@launch
      _uiState.update { state ->
        state.copy(dexEditor = state.dexEditor?.copy(isLoadingIndex = true))
      }
      loadDexSessionIntoEditor(workingDex, dexEntryName)
    }
  }

  fun openDexPackageFolder(packagePath: String) {
    _uiState.update { state ->
      state.copy(
        dexEditor = state.dexEditor?.copy(
          currentPackagePath = packagePath,
          searchQuery = "",
        )
      )
    }
  }

  fun navigateUpDexPackageFolder() {
    _uiState.update { state ->
      val ed = state.dexEditor ?: return@update state
      if (ed.currentPackagePath.isEmpty()) return@update state
      val parent = ed.currentPackagePath.substringBeforeLast('.', "")
      state.copy(dexEditor = ed.copy(currentPackagePath = parent))
    }
  }

  fun openClassBrowser() {
    _uiState.update { state ->
      val ed = state.dexEditor ?: return@update state
      val pkg = ed.selectedClass?.packageName ?: ed.currentPackagePath
      state.copy(
        dexEditor = ed.copy(
          showClassBrowser = true,
          currentPackagePath = pkg,
        )
      )
    }
  }

  fun returnToCodeEditorFromBrowser() {
    _uiState.update { state ->
      val ed = state.dexEditor ?: return@update state
      if (ed.selectedClass == null) return@update state
      state.copy(dexEditor = ed.copy(showClassBrowser = false))
    }
  }

  fun discardEditsAndReturnToClassBrowser() {
    _uiState.update { state ->
      val ed = state.dexEditor ?: return@update state
      state.copy(
        dexEditor = ed.copy(
          javaCode = ed.originalJavaCode,
          smaliCode = ed.originalSmaliCode,
          isDirty = false,
          isSmaliDirty = false,
          undoStack = emptyList(),
          redoStack = emptyList(),
          showClassBrowser = true,
        )
      )
    }
  }

  fun selectDexClass(cls: DexClassInfo) {
    val session = activeDecompilerSession ?: return
    val alreadyCached = session.isClassCached(cls.fullName)
    deobfuscationTickerJob?.cancel()
    deobfuscationTickerJob = null
    deobfuscationJob?.cancel()
    deobfuscationJob = null
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { state ->
        state.copy(
          dexEditor = state.dexEditor?.copy(
            selectedClass = cls,
            currentPackagePath = cls.packageName,
            showClassBrowser = false,
            decompilerMode = DecompilerMode.JAVA,
            isDecompiling = !alreadyCached,
            smaliCode = "",
            lastCompileResult = null,
            deobfuscationState = DeobfuscationUiState.Idle,
          )
        )
      }
      val rawJavaCode = runCatching { session.decompileClassToJava(cls.fullName) }
        .getOrElse { "// Error descompilando: ${it.message}" }
      val mappedJavaCode = MappingStore.applyMappingsToJava(
        fullClassName = cls.fullName,
        simpleClassName = cls.simpleName,
        javaSource = rawJavaCode,
        mappings = activeMappings,
      )

      _uiState.update { state ->
        state.copy(
          dexEditor = state.dexEditor?.copy(
            javaCode = mappedJavaCode,
            originalJavaCode = rawJavaCode,
            isDirty = mappedJavaCode != rawJavaCode,
            isSmaliDirty = false,
            smaliCode = "",
            originalSmaliCode = "",
            isDecompiling = false,
            undoStack = emptyList(),
            redoStack = emptyList(),
          )
        )
      }
    }
  }

  fun selectDexClassByName(fullClassName: String) {
    val ed = _uiState.value.dexEditor ?: return
    val target = ed.classes.firstOrNull { it.fullName == fullClassName }
      ?: ed.classes.firstOrNull { it.fullName == fullClassName.substringBefore('$') }
    if (target != null) {
      dismissUsagesDialog()
      selectDexClass(target)
    }
  }

  fun setDexSearchQuery(query: String) {
    _uiState.update { state ->
      state.copy(dexEditor = state.dexEditor?.copy(searchQuery = query))
    }
    val scope = _uiState.value.dexEditor?.searchScope
    if (scope == DexSearchScope.STRINGS || scope == DexSearchScope.USAGES) {
      scheduleReferenceSearch(query, scope)
    }
  }

  fun setDexSearchScope(scope: DexSearchScope) {
    _uiState.update { state ->
      state.copy(dexEditor = state.dexEditor?.copy(searchScope = scope, referenceHits = emptyList()))
    }
    if (scope == DexSearchScope.STRINGS || scope == DexSearchScope.USAGES) {
      val q = _uiState.value.dexEditor?.searchQuery.orEmpty()
      scheduleReferenceSearch(q, scope)
    }
  }

  private fun scheduleReferenceSearch(query: String, scope: DexSearchScope) {
    refSearchJob?.cancel()
    val trimmed = query.trim()
    if (trimmed.length < 2) {
      _uiState.update { state ->
        state.copy(dexEditor = state.dexEditor?.copy(referenceHits = emptyList(), isSearchingReferences = false))
      }
      return
    }
    val session = activeDecompilerSession ?: return
    refSearchJob = viewModelScope.launch(Dispatchers.IO) {
      delay(220L)
      _uiState.update { state ->
        state.copy(dexEditor = state.dexEditor?.copy(isSearchingReferences = true))
      }
      val hits = runCatching {
        if (scope == DexSearchScope.STRINGS) session.searchStrings(trimmed)
        else session.findUsages(trimmed)
      }.getOrDefault(emptyList())
      _uiState.update { state ->
        state.copy(dexEditor = state.dexEditor?.copy(referenceHits = hits, isSearchingReferences = false))
      }
    }
  }

  fun findUsagesOfSymbol(symbol: String) {
    val q = symbol.trim()
    if (q.isEmpty()) return
    val session = activeDecompilerSession ?: return
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { state ->
        state.copy(dexEditor = state.dexEditor?.copy(activeUsagesQuery = q, activeUsagesHits = emptyList(), isSearchingReferences = true))
      }
      val hits = runCatching { session.findUsages(q) }.getOrDefault(emptyList())
      _uiState.update { state ->
        state.copy(dexEditor = state.dexEditor?.copy(activeUsagesHits = hits, isSearchingReferences = false))
      }
    }
  }

  fun dismissUsagesDialog() {
    _uiState.update { state ->
      state.copy(dexEditor = state.dexEditor?.copy(activeUsagesQuery = null, activeUsagesHits = emptyList()))
    }
  }

  fun requestJumpToLine(line: Int) {
    _uiState.update { state ->
      state.copy(dexEditor = state.dexEditor?.copy(jumpToLineRequest = line.coerceAtLeast(1) to System.nanoTime()))
    }
  }

  fun clearJumpToLineRequest() {
    _uiState.update { state ->
      state.copy(dexEditor = state.dexEditor?.copy(jumpToLineRequest = null))
    }
  }

  fun setDecompilerMode(mode: DecompilerMode) {
    _uiState.update { state ->
      state.copy(dexEditor = state.dexEditor?.copy(decompilerMode = mode))
    }
    if (mode == DecompilerMode.SMALI_INFO) {
      val ed = _uiState.value.dexEditor ?: return
      val cls = ed.selectedClass ?: return
      if (ed.smaliCode.isEmpty()) {
        val session = activeDecompilerSession ?: return
        viewModelScope.launch(Dispatchers.IO) {
          val smaliCode = runCatching { session.disassembleClassSummary(cls.fullName) }
            .getOrElse { "# Error leyendo bytecode: ${it.message}" }
          _uiState.update { state ->
            val curr = state.dexEditor ?: return@update state
            if (curr.selectedClass?.fullName != cls.fullName) return@update state
            state.copy(dexEditor = curr.copy(smaliCode = smaliCode, originalSmaliCode = smaliCode, isSmaliDirty = false))
          }
        }
      }
    }
  }

  fun updateJavaEditorCode(newCode: String) {
    _uiState.update { state ->
      val ed = state.dexEditor ?: return@update state
      if (ed.decompilerMode == DecompilerMode.SMALI_INFO) {
        if (newCode == ed.smaliCode) return@update state
        return@update state.copy(
          dexEditor = ed.copy(
            smaliCode = newCode,
            isSmaliDirty = newCode != ed.originalSmaliCode,
          )
        )
      }
      if (newCode == ed.javaCode) return@update state
      val nextUndo = (ed.undoStack + ed.javaCode).takeLast(30)
      state.copy(
        dexEditor = ed.copy(
          javaCode = newCode,
          isDirty = newCode != ed.originalJavaCode,
          undoStack = nextUndo,
          redoStack = emptyList(),
        )
      )
    }
  }

  fun undoJavaEdit() {
    _uiState.update { state ->
      val ed = state.dexEditor ?: return@update state
      if (ed.undoStack.isEmpty()) return@update state
      val prev = ed.undoStack.last()
      state.copy(
        dexEditor = ed.copy(
          javaCode = prev,
          isDirty = prev != ed.originalJavaCode,
          undoStack = ed.undoStack.dropLast(1),
          redoStack = (ed.redoStack + ed.javaCode).takeLast(30),
        )
      )
    }
  }

  fun redoJavaEdit() {
    _uiState.update { state ->
      val ed = state.dexEditor ?: return@update state
      if (ed.redoStack.isEmpty()) return@update state
      val next = ed.redoStack.last()
      state.copy(
        dexEditor = ed.copy(
          javaCode = next,
          isDirty = next != ed.originalJavaCode,
          undoStack = (ed.undoStack + ed.javaCode).takeLast(30),
          redoStack = ed.redoStack.dropLast(1),
        )
      )
    }
  }

  fun analyzeObfuscatedSymbols(useFastModel: Boolean = false) {
    val ed = _uiState.value.dexEditor ?: return
    val cls = ed.selectedClass ?: return
    if (ed.javaCode.isBlank() || ed.decompilerMode != DecompilerMode.JAVA) return

    deobfuscationTickerJob?.cancel()
    deobfuscationJob?.cancel()

    val intervalSeconds = deobfuscationCheckInIntervalSeconds.coerceAtLeast(1)
    nextDeobfuscationPromptAtSeconds.set(intervalSeconds)

    val initialModelName = if (useFastModel) {
      AiDeobfuscationEngine.FAST_MODEL_NAME
    } else {
      AiDeobfuscationEngine.PRIMARY_MODEL_NAME
    }

    _uiState.update { state ->
      val curr = state.dexEditor ?: return@update state
      if (curr.selectedClass?.fullName != cls.fullName) return@update state
      state.copy(
        dexEditor = curr.copy(
          deobfuscationState = DeobfuscationUiState.Loading(
            elapsedSeconds = 0,
            streamedChars = 0,
            chunkCount = 0,
            awaitingContinueDecision = false,
            useFastModel = useFastModel,
            phase = DeobfuscationPhase.PREPARING_CONTEXT,
            activeModelName = initialModelName,
          )
        )
      )
    }

    val tickerJob = viewModelScope.launch {
      while (isActive) {
        delay(1_000L)
        var shouldStop = false
        _uiState.update { state ->
          val curr = state.dexEditor ?: run {
            shouldStop = true
            return@update state
          }
          if (curr.selectedClass?.fullName != cls.fullName) {
            shouldStop = true
            return@update state
          }
          val loading = curr.deobfuscationState as? DeobfuscationUiState.Loading ?: run {
            shouldStop = true
            return@update state
          }
          val nextElapsed = loading.elapsedSeconds + 1
          val reachedPrompt = !loading.awaitingContinueDecision &&
            nextElapsed >= nextDeobfuscationPromptAtSeconds.get()
          state.copy(
            dexEditor = curr.copy(
              deobfuscationState = loading.copy(
                elapsedSeconds = nextElapsed,
                awaitingContinueDecision = loading.awaitingContinueDecision || reachedPrompt,
              )
            )
          )
        }
        if (shouldStop) break
      }
    }
    deobfuscationTickerJob = tickerJob

    deobfuscationJob = viewModelScope.launch(deobfuscationIoDispatcher) {
      try {
        val langTag = _uiState.value.appLanguageTag.ifBlank {
          java.util.Locale.getDefault().toLanguageTag()
        }
        val plan = deobfuscationAnalyzer(
          cls.fullName,
          cls.simpleName,
          ed.javaCode,
          langTag,
          useFastModel,
        ) { progress ->
          _uiState.update { state ->
            val curr = state.dexEditor ?: return@update state
            if (curr.selectedClass?.fullName != cls.fullName) return@update state
            val loading = curr.deobfuscationState as? DeobfuscationUiState.Loading ?: return@update state
            state.copy(
              dexEditor = curr.copy(
                deobfuscationState = loading.copy(
                  phase = progress.phase,
                  streamedChars = progress.streamedChars,
                  chunkCount = progress.chunkCount,
                  activeModelName = progress.activeModelName,
                  autoFastSelected = progress.autoFastSelected,
                  autoFallbackUsed = progress.autoFallbackUsed,
                  candidateCount = progress.candidateCount,
                  isSlowInitialConnection = progress.isSlowInitialConnection,
                )
              )
            )
          }
        }
        tickerJob.cancel()
        _uiState.update { state ->
          val curr = state.dexEditor ?: return@update state
          if (curr.selectedClass?.fullName != cls.fullName) return@update state
          state.copy(
            dexEditor = curr.copy(
              deobfuscationState = DeobfuscationUiState.Ready(
                summary = plan.summary,
                suggestions = plan.suggestions,
              )
            )
          )
        }
      } catch (e: TimeoutCancellationException) {
        tickerJob.cancel()
        Log.e("MainViewModel", "Deobfuscation analysis timed out", e)
        _uiState.update { state ->
          val curr = state.dexEditor ?: return@update state
          if (curr.selectedClass?.fullName != cls.fullName) return@update state
          state.copy(
            dexEditor = curr.copy(
              deobfuscationState = DeobfuscationUiState.Error(
                message = str(R.string.deobf_error_timeout),
                usedFastModel = useFastModel,
              )
            )
          )
        }
      } catch (e: CancellationException) {
        tickerJob.cancel()
        throw e
      } catch (e: Exception) {
        tickerJob.cancel()
        Log.e("MainViewModel", "Deobfuscation analysis failed", e)
        val msg = AiDeobfuscationEngine.formatErrorMessage(
          error = e,
          fallback = str(R.string.deobf_error_generic),
          offlineText = str(R.string.deobf_error_offline),
          stallInitialText = { model, secs -> str(R.string.deobf_error_initial_stall, model, secs) },
          appCheckText = { detail -> str(R.string.deobf_error_app_check, detail) },
          responseStoppedText = str(R.string.deobf_error_response_stopped),
          rateLimitedText = str(R.string.deobf_error_rate_limited),
        )
        _uiState.update { state ->
          val curr = state.dexEditor ?: return@update state
          if (curr.selectedClass?.fullName != cls.fullName) return@update state
          state.copy(
            dexEditor = curr.copy(
              deobfuscationState = DeobfuscationUiState.Error(
                message = msg,
                usedFastModel = useFastModel,
              )
            )
          )
        }
      }
    }
  }

  fun continueDeobfuscationWaiting() {
    val intervalSeconds = deobfuscationCheckInIntervalSeconds.coerceAtLeast(1)
    _uiState.update { state ->
      val curr = state.dexEditor ?: return@update state
      val loading = curr.deobfuscationState as? DeobfuscationUiState.Loading ?: return@update state
      nextDeobfuscationPromptAtSeconds.set(loading.elapsedSeconds + intervalSeconds)
      state.copy(
        dexEditor = curr.copy(
          deobfuscationState = loading.copy(awaitingContinueDecision = false)
        )
      )
    }
  }

  fun toggleDeobfuscationSuggestion(index: Int) {
    _uiState.update { state ->
      val curr = state.dexEditor ?: return@update state
      val ready = curr.deobfuscationState as? DeobfuscationUiState.Ready ?: return@update state
      val updated = ready.suggestions.mapIndexed { idx, item ->
        if (idx == index) item.copy(selected = !item.selected) else item
      }
      state.copy(
        dexEditor = curr.copy(
          deobfuscationState = ready.copy(suggestions = updated)
        )
      )
    }
  }

  fun setAllDeobfuscationSuggestionsSelected(selected: Boolean) {
    _uiState.update { state ->
      val curr = state.dexEditor ?: return@update state
      val ready = curr.deobfuscationState as? DeobfuscationUiState.Ready ?: return@update state
      val updated = ready.suggestions.map { it.copy(selected = selected) }
      state.copy(
        dexEditor = curr.copy(
          deobfuscationState = ready.copy(suggestions = updated)
        )
      )
    }
  }

  fun applyDeobfuscationSuggestions() {
    val ed = _uiState.value.dexEditor ?: return
    val ready = ed.deobfuscationState as? DeobfuscationUiState.Ready ?: return
    val selectedCount = ready.suggestions.count { it.selected }
    if (selectedCount == 0) {
      dismissDeobfuscationDialog()
      return
    }
    viewModelScope.launch(Dispatchers.Default) {
      val renamed = JavaSymbolRenamer.applyRenames(
        javaSource = ed.javaCode,
        suggestions = ready.suggestions,
        enclosingClassSimpleName = ed.selectedClass?.simpleName,
      )
      val updatedMappings = ed.selectedClass?.let { cls ->
        runCatching {
          MappingStore.recordSuggestions(
            storageDir = repo.mappingsDir,
            targetKey = activeMappingKey.ifBlank { ed.targetDisplayName },
            fullClassName = cls.fullName,
            simpleClassName = cls.simpleName,
            suggestions = ready.suggestions,
          )
        }.getOrNull()
      }
      if (updatedMappings != null) {
        activeMappings = updatedMappings
      }
      val newMappingCount = MappingStore.totalSymbolCount(activeMappings)
      val newMappingText = if (newMappingCount > 0) MappingStore.formatMappingText(activeMappings) else ""

      withContext(Dispatchers.Main) {
        updateJavaEditorCode(renamed)
        _uiState.update { state ->
          state.copy(
            dexEditor = state.dexEditor?.copy(
              deobfuscationState = DeobfuscationUiState.Idle,
              mappingCount = newMappingCount,
              mappingSummaryText = newMappingText,
            )
          )
        }
        postMessage(str(R.string.msg_deobf_applied, selectedCount))
      }
    }
  }

  fun importMappingText(rawText: String) {
    val ed = _uiState.value.dexEditor ?: return
    viewModelScope.launch(Dispatchers.IO) {
      val parsed = MappingStore.parseMappingText(rawText)
      activeMappings = parsed
      val key = activeMappingKey.ifBlank { ed.targetDisplayName }
      MappingStore.save(repo.mappingsDir, key, parsed)
      val count = MappingStore.totalSymbolCount(parsed)
      val formatted = if (count > 0) MappingStore.formatMappingText(parsed) else ""
      _uiState.update { state ->
        val curr = state.dexEditor ?: return@update state
        val sel = curr.selectedClass
        val refreshedJava = if (sel != null) {
          MappingStore.applyMappingsToJava(sel.fullName, sel.simpleName, curr.originalJavaCode, parsed)
        } else curr.javaCode
        state.copy(
          dexEditor = curr.copy(
            mappingCount = count,
            mappingSummaryText = formatted,
            javaCode = refreshedJava,
            isDirty = refreshedJava != curr.originalJavaCode,
          )
        )
      }
      postMessage(str(R.string.msg_mapping_imported, count))
    }
  }

  fun importMappingFromUri(uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
      try {
        val rawText = getApplication<Application>().contentResolver.openInputStream(uri)?.use { stream ->
          stream.bufferedReader().readText()
        } ?: throw IllegalStateException("Empty mapping file")
        importMappingText(rawText)
      } catch (e: Throwable) {
        postMessage(e.message ?: str(R.string.msg_mapping_invalid))
      }
    }
  }

  fun exportCurrentMapping() {
    val ed = _uiState.value.dexEditor ?: return
    viewModelScope.launch(Dispatchers.IO) {
      val key = activeMappingKey.ifBlank { ed.targetDisplayName }.replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
      val outFile = File(repo.exportsDir, "${key}_mapping.txt")
      outFile.writeText(MappingStore.formatMappingText(activeMappings), StandardCharsets.UTF_8)
      refreshBothPanes()
      postMessage(str(R.string.msg_mapping_exported, outFile.name))
    }
  }

  fun clearCurrentMapping() {
    val ed = _uiState.value.dexEditor ?: return
    viewModelScope.launch(Dispatchers.IO) {
      activeMappings = linkedMapOf()
      val key = activeMappingKey.ifBlank { ed.targetDisplayName }
      MappingStore.save(repo.mappingsDir, key, activeMappings)
      _uiState.update { state ->
        state.copy(dexEditor = state.dexEditor?.copy(mappingCount = 0, mappingSummaryText = ""))
      }
      postMessage(str(R.string.msg_mapping_cleared))
    }
  }

  fun revertPatchedClass(fullClassName: String) {
    val session = activeDecompilerSession ?: return
    val snapshot = originalClassSnapshots[fullClassName] ?: return
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        session.restoreClassDefs(fullClassName, snapshot)
        originalClassSnapshots.remove(fullClassName)
        val refreshedJava = if (_uiState.value.dexEditor?.selectedClass?.fullName == fullClassName) {
          runCatching { session.decompileClassToJava(fullClassName) }.getOrDefault("")
        } else null
        val refreshedSmali = if (_uiState.value.dexEditor?.selectedClass?.fullName == fullClassName) {
          runCatching { session.disassembleClassSummary(fullClassName) }.getOrDefault("")
        } else null

        _uiState.update { state ->
          val curr = state.dexEditor ?: return@update state
          val nextPatched = curr.patchedClassNames - fullClassName
          val nextHistory = curr.patchHistory.filterNot { it.classFullName == fullClassName }
          state.copy(
            dexEditor = curr.copy(
              patchedClassNames = nextPatched,
              patchHistory = nextHistory,
              hasUncommittedDexChanges = nextPatched.isNotEmpty(),
              javaCode = refreshedJava ?: curr.javaCode,
              originalJavaCode = refreshedJava ?: curr.originalJavaCode,
              smaliCode = refreshedSmali ?: curr.smaliCode,
              originalSmaliCode = refreshedSmali ?: curr.originalSmaliCode,
              isDirty = if (refreshedJava != null) false else curr.isDirty,
              isSmaliDirty = if (refreshedSmali != null) false else curr.isSmaliDirty,
            )
          )
        }
        postMessage(str(R.string.msg_class_reverted, fullClassName.substringAfterLast('.')))
      }.onFailure { e ->
        postMessage(str(R.string.msg_revert_error, e.message.orEmpty()))
      }
    }
  }

  fun dismissDeobfuscationDialog() {
    deobfuscationTickerJob?.cancel()
    deobfuscationTickerJob = null
    deobfuscationJob?.cancel()
    deobfuscationJob = null
    _uiState.update { state ->
      state.copy(
        dexEditor = state.dexEditor?.copy(deobfuscationState = DeobfuscationUiState.Idle)
      )
    }
  }

  fun compileEditedJavaToDex(returnToBrowserOnSuccess: Boolean = false) {
    val ed = _uiState.value.dexEditor ?: return
    val cls = ed.selectedClass ?: return
    val isSmaliMode = ed.decompilerMode == DecompilerMode.SMALI_INFO
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { state ->
        state.copy(dexEditor = state.dexEditor?.copy(isCompiling = true))
      }

      try {
        siblingDexExtractionJob?.join()
        val targetDex = File(ed.targetFilePath)

        // Capture original ClassDef snapshot before first patch for single-class revert.
        if (!originalClassSnapshots.containsKey(cls.fullName)) {
          activeDecompilerSession?.captureClassDefs(cls.fullName)?.takeIf { it.isNotEmpty() }?.let {
            originalClassSnapshots[cls.fullName] = it
          }
        }

        val result = if (isSmaliMode) {
          SmaliCompiler.assembleSmaliAndPatchDex(
            workRoot = repo.cacheDir,
            targetDexFile = targetDex,
            fullClassName = cls.fullName,
            smaliSource = ed.smaliCode,
          )
        } else {
          val siblings = activeDexWorkingFiles.values.filter { it.absolutePath != targetDex.absolutePath }
          JavaToDexCompiler.compileJavaAndPatchDex(
            workRoot = repo.cacheDir,
            targetDexFile = targetDex,
            siblingDexFiles = siblings,
            fullClassName = cls.fullName,
            javaSource = ed.javaCode,
          )
        }

        if (result.success) {
          modifiedDexEntries += ed.activeDexEntry
          runCatching {
            activeDecompilerSession?.reloadAfterPatch(cls.fullName)
          }
          val updatedSmali = if (isSmaliMode) {
            ed.smaliCode
          } else {
            ""
          }
          val updatedJava = if (isSmaliMode) {
            runCatching {
              activeDecompilerSession?.decompileClassToJava(cls.fullName) ?: ed.javaCode
            }.getOrDefault(ed.javaCode)
          } else {
            ed.javaCode
          }

          val historyEntry = PatchHistoryEntry(
            classFullName = cls.fullName,
            dexEntryName = ed.activeDexEntry,
            mode = ed.decompilerMode,
            timestampMillis = System.currentTimeMillis(),
          )

          _uiState.update { state ->
            val curr = state.dexEditor ?: return@update state
            val nextHistory = curr.patchHistory.filterNot { it.classFullName == cls.fullName } + historyEntry
            state.copy(
              dexEditor = curr.copy(
                isCompiling = false,
                isDirty = false,
                isSmaliDirty = false,
                javaCode = updatedJava,
                originalJavaCode = updatedJava,
                smaliCode = updatedSmali,
                originalSmaliCode = updatedSmali,
                lastCompileResult = result,
                hasUncommittedDexChanges = true,
                patchedClassNames = curr.patchedClassNames + cls.fullName,
                patchHistory = nextHistory,
                showClassBrowser = if (returnToBrowserOnSuccess) true else curr.showClassBrowser,
              )
            )
          }
          postMessage(
            if (isSmaliMode) str(R.string.msg_smali_assembled_patched, ed.activeDexEntry)
            else str(R.string.msg_java_compiled_patched, ed.activeDexEntry)
          )
        } else {
          _uiState.update { state ->
            state.copy(
              dexEditor = state.dexEditor?.copy(
                isCompiling = false,
                lastCompileResult = result,
              )
            )
          }
        }
      } catch (t: Throwable) {
        _uiState.update { state ->
          state.copy(
            dexEditor = state.dexEditor?.copy(
              isCompiling = false,
              lastCompileResult = com.example.model.CompilePatchResult(
                success = false,
                diagnostics = listOf(
                  com.example.model.EditorDiagnostic(
                    line = 1,
                    column = 1,
                    severity = com.example.model.DiagnosticSeverity.ERROR,
                    message = "${t::class.java.simpleName}: ${t.message ?: str(R.string.msg_unexpected_error)}",
                  )
                ),
                logs = listOf("${t::class.java.name}: ${t.message}"),
              ),
            )
          )
        }
      }
    }
  }

  fun clearSavedApkBanner() {
    _uiState.update { state ->
      state.copy(dexEditor = state.dexEditor?.copy(lastSavedApkPath = null))
    }
  }

  fun saveAndSignPatchedTarget(
    autoSign: Boolean,
    overwriteOriginal: Boolean = true,
    createBackup: Boolean = true,
  ) {
    val ed = _uiState.value.dexEditor ?: return
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { state ->
        state.copy(dexEditor = state.dexEditor?.copy(isCompiling = true, lastSavedApkPath = null))
      }

      try {
        val targetDex = File(ed.targetFilePath)

        // Step 1: If there are uncompiled Java or Smali edits, compile/assemble -> DEX automatically first
        val hasPendingEdits = (ed.isDirty || ed.isSmaliDirty) && ed.selectedClass != null
        if (hasPendingEdits) {
          val cls = ed.selectedClass!!
          siblingDexExtractionJob?.join()
          if (!originalClassSnapshots.containsKey(cls.fullName)) {
            activeDecompilerSession?.captureClassDefs(cls.fullName)?.takeIf { it.isNotEmpty() }?.let {
              originalClassSnapshots[cls.fullName] = it
            }
          }
          val compileRes = if (ed.decompilerMode == DecompilerMode.SMALI_INFO && ed.isSmaliDirty) {
            SmaliCompiler.assembleSmaliAndPatchDex(
              workRoot = repo.cacheDir,
              targetDexFile = targetDex,
              fullClassName = cls.fullName,
              smaliSource = ed.smaliCode,
            )
          } else {
            val siblings = activeDexWorkingFiles.values.filter { it.absolutePath != targetDex.absolutePath }
            JavaToDexCompiler.compileJavaAndPatchDex(
              workRoot = repo.cacheDir,
              targetDexFile = targetDex,
              siblingDexFiles = siblings,
              fullClassName = cls.fullName,
              javaSource = ed.javaCode,
            )
          }
          if (!compileRes.success) {
            _uiState.update { state ->
              state.copy(
                dexEditor = state.dexEditor?.copy(
                  isCompiling = false,
                  lastCompileResult = compileRes,
                )
              )
            }
            postMessage(str(R.string.msg_java_compile_error_details))
            return@launch
          }
          modifiedDexEntries += ed.activeDexEntry
          runCatching {
            activeDecompilerSession?.reloadAfterPatch(cls.fullName)
          }
          val historyEntry = PatchHistoryEntry(
            classFullName = cls.fullName,
            dexEntryName = ed.activeDexEntry,
            mode = if (ed.decompilerMode == DecompilerMode.SMALI_INFO && ed.isSmaliDirty) DecompilerMode.SMALI_INFO else DecompilerMode.JAVA,
            timestampMillis = System.currentTimeMillis(),
          )
          _uiState.update { state ->
            val curr = state.dexEditor ?: return@update state
            state.copy(
              dexEditor = curr.copy(
                isDirty = false,
                isSmaliDirty = false,
                originalJavaCode = curr.javaCode,
                originalSmaliCode = curr.smaliCode,
                patchedClassNames = curr.patchedClassNames + cls.fullName,
                patchHistory = curr.patchHistory.filterNot { it.classFullName == cls.fullName } + historyEntry,
                lastCompileResult = compileRes,
              )
            )
          }
        }

        // Step 2: Repackage and sign APK (or save standalone DEX)
        if (ed.targetApkPath != null) {
          val origApk = File(ed.targetApkPath)
          val dexKeysToReplace = if (modifiedDexEntries.isNotEmpty()) {
            modifiedDexEntries
          } else {
            emptySet()
          }
          val replacements = dexKeysToReplace.mapNotNull { key ->
            activeDexWorkingFiles[key]?.let { key to it.readBytes() }
          }.toMap()
          val suffix = if (autoSign) "_signed" else "_patched"
          val outApk = if (overwriteOriginal) {
            if (createBackup && origApk.exists()) {
              val bakFile = File(origApk.parentFile, "${origApk.name}.bak")
              if (!bakFile.exists()) {
                origApk.copyTo(bakFile, overwrite = false)
              }
            }
            origApk
          } else {
            File(repo.exportsDir, "${origApk.nameWithoutExtension}$suffix.apk")
          }

          val tempPatched = File(repo.cacheDir, "patched_${System.nanoTime()}.apk")
          ApkArchiveEngine.replaceOrAddEntries(
            sourceArchive = origApk,
            outputArchive = tempPatched,
            replacements = replacements,
            stripSignatures = true,
          )

          if (autoSign) {
            val profile = currentSelectedKeystore()
              ?: throw IllegalStateException(str(R.string.msg_select_keystore_in_signer))
            ApkArchiveEngine.signApk(
              inputApk = tempPatched,
              outputApk = outApk,
              keystoreProfile = profile,
              enableV1 = _uiState.value.signV1,
              enableV2 = _uiState.value.signV2,
              enableV3 = _uiState.value.signV3,
            )
            tempPatched.delete()
          } else {
            tempPatched.copyTo(outApk, overwrite = true)
            tempPatched.delete()
          }

          refreshBothPanes()
          _uiState.update { state ->
            val updatedPatched = if (ed.isDirty && ed.selectedClass != null) {
              state.dexEditor?.patchedClassNames.orEmpty() + ed.selectedClass.fullName
            } else {
              state.dexEditor?.patchedClassNames.orEmpty()
            }
            state.copy(
              dexEditor = state.dexEditor?.copy(
                isCompiling = false,
                isDirty = false,
                originalJavaCode = ed.javaCode,
                hasUncommittedDexChanges = false,
                patchedClassNames = updatedPatched,
                lastSavedApkPath = outApk.absolutePath,
              ),
              signerApkPath = outApk.absolutePath,
            )
          }
          postMessage(
            when {
              overwriteOriginal && autoSign -> str(R.string.msg_apk_updated_signed, outApk.name)
              overwriteOriginal -> str(R.string.msg_apk_updated_unsigned, outApk.name)
              autoSign -> str(R.string.msg_apk_saved_signed_exports, outApk.name)
              else -> str(R.string.msg_apk_patched_exports, outApk.name)
            }
          )
        } else {
          val outDex = if (overwriteOriginal) File(ed.targetFilePath) else File(repo.exportsDir, ed.targetDisplayName)
          if (outDex.absolutePath != targetDex.absolutePath) {
            targetDex.copyTo(outDex, overwrite = true)
          }
          refreshBothPanes()
          _uiState.update { state ->
            state.copy(
              dexEditor = state.dexEditor?.copy(
                isCompiling = false,
                isDirty = false,
                originalJavaCode = ed.javaCode,
                hasUncommittedDexChanges = false,
                lastSavedApkPath = outDex.absolutePath,
              )
            )
          }
          postMessage(str(R.string.msg_dex_saved_in, outDex.name))
        }
      } catch (t: Throwable) {
        _uiState.update { state ->
          state.copy(dexEditor = state.dexEditor?.copy(isCompiling = false))
        }
        postMessage(str(R.string.msg_save_sign_error, t.message.orEmpty()))
      }
    }
  }

  fun closeDexEditor() {
    closeDexEditorInternal()
    _uiState.update { it.copy(dexEditor = null) }
  }

  private fun closeDexEditorInternal() {
    deobfuscationTickerJob?.cancel()
    deobfuscationTickerJob = null
    deobfuscationJob?.cancel()
    deobfuscationJob = null
    siblingDexExtractionJob?.cancel()
    siblingDexExtractionJob = null
    refSearchJob?.cancel()
    refSearchJob = null
    activeDecompilerSession?.close()
    activeDecompilerSession = null
    activeDexWorkingDir?.deleteRecursively()
    activeDexWorkingDir = null
    activeDexWorkingFiles.clear()
    modifiedDexEntries.clear()
    originalClassSnapshots.clear()
    activeMappings = linkedMapOf()
    activeMappingKey = ""
  }

  // --- Signer Studio ---

  fun selectKeystore(profileId: String) {
    _uiState.update { it.copy(selectedKeystoreId = profileId) }
  }

  fun setSignSchemes(v1: Boolean, v2: Boolean, v3: Boolean) {
    _uiState.update { it.copy(signV1 = v1, signV2 = v2, signV3 = v3) }
  }

  fun pickApkForSigner(apkFile: File) {
    viewModelScope.launch(Dispatchers.IO) {
      val report = ApkArchiveEngine.verifyApkSignature(apkFile)
      val align = ApkArchiveEngine.verifyZipAlignment(apkFile)
      _uiState.update {
        it.copy(
          signerApkPath = apkFile.absolutePath,
          signerVerification = report,
          signerZipAlign = align,
        )
      }
    }
  }

  fun createKeystore(
    displayName: String,
    alias: String,
    storePassword: String,
    keyPassword: String,
    commonName: String,
    organization: String,
  ) {
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        val created = repo.createNewKeystoreProfile(
          displayName = displayName,
          alias = alias,
          storePassword = storePassword,
          keyPassword = keyPassword,
          commonName = commonName,
          organization = organization,
        )
        val updated = repo.loadKeystoreProfiles()
        _uiState.update {
          it.copy(
            keystoreProfiles = updated,
            selectedKeystoreId = created.id,
          )
        }
        refreshBothPanes()
        postMessage(str(R.string.msg_keystore_created, created.displayName))
      }.onFailure { e ->
        postMessage(str(R.string.msg_keystore_create_error, e.message.orEmpty()))
      }
    }
  }

  fun importKeystoreFromUri(
    uri: Uri,
    displayName: String,
    storeType: String,
    alias: String,
    storePassword: String,
    keyPassword: String,
  ) {
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        val importedFile = repo.importDocumentUri(uri, repo.keystoresDir)
        val profile = repo.registerImportedKeystore(
          keystoreFile = importedFile,
          displayName = displayName,
          storeType = storeType,
          alias = alias,
          storePassword = storePassword,
          keyPassword = keyPassword,
        )
        val updated = repo.loadKeystoreProfiles()
        _uiState.update {
          it.copy(
            keystoreProfiles = updated,
            selectedKeystoreId = profile.id,
          )
        }
        refreshBothPanes()
        postMessage(str(R.string.msg_keystore_imported, profile.displayName))
      }.onFailure { e ->
        postMessage(str(R.string.msg_keystore_import_error, e.message.orEmpty()))
      }
    }
  }

  fun signCurrentTargetApk() {
    val apkPath = _uiState.value.signerApkPath ?: return
    val profile = currentSelectedKeystore() ?: run {
      postMessage(str(R.string.msg_select_keystore_first))
      return
    }
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { it.copy(isSigning = true) }
      runCatching {
        val inputFile = File(apkPath)
        val baseName = inputFile.nameWithoutExtension.removeSuffix("_signed")
        val outFile = File(repo.exportsDir, "${baseName}_signed.apk")
        ApkArchiveEngine.signApk(
          inputApk = inputFile,
          outputApk = outFile,
          keystoreProfile = profile,
          enableV1 = _uiState.value.signV1,
          enableV2 = _uiState.value.signV2,
          enableV3 = _uiState.value.signV3,
        )
        val verification = ApkArchiveEngine.verifyApkSignature(outFile)
        val align = ApkArchiveEngine.verifyZipAlignment(outFile)
        refreshBothPanes()
        _uiState.update {
          it.copy(
            isSigning = false,
            signerApkPath = outFile.absolutePath,
            signerVerification = verification,
            signerZipAlign = align,
          )
        }
        postMessage(str(R.string.msg_apk_signed_exports, outFile.name))
      }.onFailure { e ->
        _uiState.update { it.copy(isSigning = false) }
        postMessage(str(R.string.msg_sign_apk_error, e.message.orEmpty()))
      }
    }
  }

  fun requestExportToDevice(file: File) {
    _uiState.update { it.copy(pendingExportFile = file) }
  }

  fun completeExportToUri(destUri: Uri?) {
    val file = _uiState.value.pendingExportFile
    _uiState.update { it.copy(pendingExportFile = null) }
    if (file == null || destUri == null) return
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
        repo.exportFileToUri(file, destUri)
        postMessage(str(R.string.msg_exported_to_device, file.name))
      }.onFailure { e ->
        postMessage(str(R.string.msg_export_error, e.message.orEmpty()))
      }
    }
  }

  fun buildShareIntent(file: File): Intent {
    val mime = if (file.extension.equals("apk", true)) {
      "application/vnd.android.package-archive"
    } else {
      "*/*"
    }
    return repo.createShareIntent(file, mime)
  }

  fun listWorkspaceApks(): List<File> {
    val apks = repo.apksDir.listFiles()?.filter { it.extension.equals("apk", true) }.orEmpty()
    val exported = repo.exportsDir.listFiles()?.filter { it.extension.equals("apk", true) }.orEmpty()
    return (apks + exported).sortedByDescending { it.lastModified() }
  }

  private fun currentSelectedKeystore(): KeystoreProfile? {
    val state = _uiState.value
    return state.keystoreProfiles.firstOrNull { it.id == state.selectedKeystoreId }
      ?: state.keystoreProfiles.firstOrNull()
  }

  @androidx.annotation.VisibleForTesting
  internal fun seedDexEditorForTest(state: DexEditorState) {
    _uiState.update { it.copy(dexEditor = state) }
  }

  private fun updatePane(paneId: Int, transform: (PaneState) -> PaneState) {
    _uiState.update { state ->
      if (paneId == 0) state.copy(leftPane = transform(state.leftPane))
      else state.copy(rightPane = transform(state.rightPane))
    }
  }

  override fun onCleared() {
    closeDexEditorInternal()
    super.onCleared()
  }
}

fun formatSize(bytes: Long): String {
  return when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${"%.1f".format(bytes / 1024.0)} KB"
    else -> "${"%.2f".format(bytes / (1024.0 * 1024.0))} MB"
  }
}
