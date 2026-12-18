package com.example

import android.content.Context
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.engine.AiConnectionStallException
import com.example.engine.AiDeobfuscationEngine
import com.example.engine.DeobfuscationPlan
import com.example.engine.DeobfuscationProgress
import com.example.model.DecompilerMode
import com.example.model.DeobfuscationPhase
import com.example.model.DeobfuscationSuggestion
import com.example.model.DeobfuscationSymbolKind
import com.example.model.DeobfuscationUiState
import com.example.model.DexClassInfo
import com.example.model.DexEditorState
import com.example.ui.MainViewModel
import com.example.ui.components.JavaCodeEditorScreen
import com.example.ui.theme.DexForgeTheme
import com.example.util.AppCheckAttestationException
import com.example.util.LocaleManager
import com.example.util.NoNetworkException
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @get:Rule
  val composeRule = createAndroidComposeRule<MainActivity>()

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("DexForge", appName)
  }

  @Test
  fun `main activity launches and switches language cleanly`() {
    composeRule.onNodeWithTag("language_picker_btn").assertIsDisplayed().performClick()
    composeRule.onNodeWithTag("language_option_en").assertIsDisplayed().performClick()
    composeRule.onNodeWithTag("nav_dual_files").assertIsDisplayed()
  }

  @Test
  fun `locale manager resolves all supported languages and persists preference`() {
    val base = ApplicationProvider.getApplicationContext<Context>()

    val enTitle = LocaleManager.createLocalizedContext(base, "en").getString(R.string.nav_dual_manager)
    val esTitle = LocaleManager.createLocalizedContext(base, "es").getString(R.string.nav_dual_manager)
    val ptTitle = LocaleManager.createLocalizedContext(base, "pt").getString(R.string.nav_dual_manager)
    val frTitle = LocaleManager.createLocalizedContext(base, "fr").getString(R.string.nav_dual_manager)
    val zhTitle = LocaleManager.createLocalizedContext(base, "zh-CN").getString(R.string.nav_dual_manager)

    assertEquals("Dual Manager", enTitle)
    assertEquals("Gestor Dual", esTitle)
    assertEquals("Gerenciador Dual", ptTitle)
    assertEquals("Double Panneau", frTitle)
    assertEquals("双栏管理", zhTitle)

    LocaleManager.saveLanguageTag(base, "pt")
    assertEquals("pt", LocaleManager.getSavedLanguageTag(base))
    LocaleManager.saveLanguageTag(base, "")
    assertEquals("", LocaleManager.getSavedLanguageTag(base))
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun `deobfuscation prompts every 90s without pausing or restarting in-flight job`() = runTest {
    val testDispatcher = StandardTestDispatcher(testScheduler)
    Dispatchers.setMain(testDispatcher)
    try {
      val app = ApplicationProvider.getApplicationContext<android.app.Application>()
      val vm = MainViewModel(app)
      vm.deobfuscationIoDispatcher = testDispatcher
      runCurrent()

      val sampleClass = DexClassInfo(
        fullName = "com.demo.A",
        packageName = "com.demo",
        simpleName = "A",
        dexEntryName = "classes.dex",
        methodCount = 1,
        fieldCount = 0,
        isInterface = false,
        isEnum = false,
      )
      vm.seedDexEditorForTest(
        DexEditorState(
          targetFilePath = "/tmp/classes.dex",
          targetApkPath = null,
          targetDisplayName = "classes.dex",
          selectedClass = sampleClass,
          showClassBrowser = false,
          decompilerMode = DecompilerMode.JAVA,
          javaCode = "package com.demo;\npublic class A { int a() { return 1; } }",
        )
      )

      var analyzerCalls = 0
      val deferred = CompletableDeferred<DeobfuscationPlan>()
      vm.deobfuscationAnalyzer = { _, _, _, _, _, onProgress ->
        analyzerCalls++
        onProgress(
          DeobfuscationProgress(
            phase = DeobfuscationPhase.STREAMING,
            streamedChars = 128,
            chunkCount = 2,
          )
        )
        deferred.await()
      }

      vm.analyzeObfuscatedSymbols()
      runCurrent()

      // Passes 60s without aborting or prompting yet
      advanceTimeBy(65_000L)
      runCurrent()
      val at65 = vm.uiState.value.dexEditor?.deobfuscationState as DeobfuscationUiState.Loading
      assertEquals(65, at65.elapsedSeconds)
      assertEquals(128, at65.streamedChars)
      assertFalse(at65.awaitingContinueDecision)
      assertEquals(1, analyzerCalls)

      // At 90s (1m30s), prompts user while keeping the exact same analyzer call alive
      advanceTimeBy(25_000L)
      runCurrent()
      val at90 = vm.uiState.value.dexEditor?.deobfuscationState as DeobfuscationUiState.Loading
      assertEquals(90, at90.elapsedSeconds)
      assertTrue(at90.awaitingContinueDecision)
      assertEquals(1, analyzerCalls)

      // Choosing to keep trying hides prompt and schedules next check-in at +90s (180s) without restarting
      vm.continueDeobfuscationWaiting()
      val resumed = vm.uiState.value.dexEditor?.deobfuscationState as DeobfuscationUiState.Loading
      assertFalse(resumed.awaitingContinueDecision)
      assertEquals(1, analyzerCalls)

      advanceTimeBy(89_000L)
      runCurrent()
      val at179 = vm.uiState.value.dexEditor?.deobfuscationState as DeobfuscationUiState.Loading
      assertFalse(at179.awaitingContinueDecision)

      advanceTimeBy(1_000L)
      runCurrent()
      val at180 = vm.uiState.value.dexEditor?.deobfuscationState as DeobfuscationUiState.Loading
      assertEquals(180, at180.elapsedSeconds)
      assertTrue(at180.awaitingContinueDecision)
      assertEquals(1, analyzerCalls)

      // Completing the underlying call while prompt is displayed resolves immediately to Ready
      deferred.complete(
        DeobfuscationPlan(
          summary = "Simple counter helper",
          suggestions = listOf(
            DeobfuscationSuggestion("a", "getInitialCount", DeobfuscationSymbolKind.METHOD, "Returns 1")
          ),
        )
      )
      runCurrent()
      val ready = vm.uiState.value.dexEditor?.deobfuscationState as DeobfuscationUiState.Ready
      assertEquals("Simple counter helper", ready.summary)
      assertEquals(1, ready.suggestions.size)
      assertEquals(1, analyzerCalls)
    } finally {
      Dispatchers.resetMain()
    }
  }

  @Test
  fun `deobfuscation dialog displays 90s continuation card and action buttons`() {
    var continued = false
    var stopped = false
    val sampleClass = DexClassInfo(
      fullName = "com.demo.A",
      packageName = "com.demo",
      simpleName = "A",
      dexEntryName = "classes.dex",
      methodCount = 1,
      fieldCount = 0,
      isInterface = false,
      isEnum = false,
    )
    composeRule.activityRule.scenario.onActivity { activity ->
      activity.setContent {
        DexForgeTheme(darkTheme = true) {
          JavaCodeEditorScreen(
            state = DexEditorState(
              targetFilePath = "/tmp/classes.dex",
              targetApkPath = null,
              targetDisplayName = "classes.dex",
              selectedClass = sampleClass,
              showClassBrowser = false,
              decompilerMode = DecompilerMode.JAVA,
              javaCode = "class A {}",
              deobfuscationState = DeobfuscationUiState.Loading(
                elapsedSeconds = 90,
                streamedChars = 256,
                awaitingContinueDecision = true,
                useFastModel = false,
              ),
            ),
            onSelectClass = {},
            onOpenPackageFolder = {},
            onNavigateUpFolder = {},
            onOpenClassBrowser = {},
            onReturnToCodeEditor = {},
            onCompileAndReturnToBrowser = {},
            onDiscardAndReturnToBrowser = {},
            onSwitchDexEntry = {},
            onSearchQueryChange = {},
            onSearchScopeChange = {},
            onModeChange = {},
            onCodeChange = {},
            onUndo = {},
            onRedo = {},
            onCompileToDex = {},
            onSaveAndSign = { _, _, _ -> },
            onAnalyzeObfuscated = {},
            onAnalyzeObfuscatedFast = {},
            onContinueDeobfWaiting = { continued = true },
            onToggleDeobfSuggestion = {},
            onSetAllDeobfSelected = {},
            onApplyDeobfSuggestions = {},
            onDismissDeobfDialog = { stopped = true },
            onExportSavedFile = {},
            onShareSavedFile = {},
            onDismissSavedBanner = {},
            onClose = {},
          )
        }
      }
    }

    composeRule.onNodeWithTag("deobf_checkin_card").assertIsDisplayed()
    composeRule.onNodeWithTag("deobf_elapsed_text").assertIsDisplayed()
    composeRule.onNodeWithTag("deobf_continue_btn").assertIsDisplayed().performClick()
    assertTrue(continued)
    composeRule.onNodeWithTag("deobf_stop_btn").assertIsDisplayed().performClick()
    assertTrue(stopped)
  }

  @Test
  fun `deobfuscation dialog shows slow connection fast-mode switch before 90s`() {
    var switchedToFast = false
    val sampleClass = DexClassInfo(
      fullName = "com.demo.BigClass",
      packageName = "com.demo",
      simpleName = "BigClass",
      dexEntryName = "classes.dex",
      methodCount = 20,
      fieldCount = 10,
      isInterface = false,
      isEnum = false,
    )
    composeRule.activityRule.scenario.onActivity { activity ->
      activity.setContent {
        DexForgeTheme(darkTheme = true) {
          JavaCodeEditorScreen(
            state = DexEditorState(
              targetFilePath = "/tmp/classes.dex",
              targetApkPath = null,
              targetDisplayName = "classes.dex",
              selectedClass = sampleClass,
              showClassBrowser = false,
              decompilerMode = DecompilerMode.JAVA,
              javaCode = "class BigClass {}",
              deobfuscationState = DeobfuscationUiState.Loading(
                elapsedSeconds = 12,
                streamedChars = 0,
                chunkCount = 0,
                awaitingContinueDecision = false,
                useFastModel = false,
                phase = DeobfuscationPhase.CONNECTING_MODEL,
                activeModelName = AiDeobfuscationEngine.PRIMARY_MODEL_NAME,
                candidateCount = 14,
                isSlowInitialConnection = true,
              ),
            ),
            onSelectClass = {},
            onOpenPackageFolder = {},
            onNavigateUpFolder = {},
            onOpenClassBrowser = {},
            onReturnToCodeEditor = {},
            onCompileAndReturnToBrowser = {},
            onDiscardAndReturnToBrowser = {},
            onSwitchDexEntry = {},
            onSearchQueryChange = {},
            onSearchScopeChange = {},
            onModeChange = {},
            onCodeChange = {},
            onUndo = {},
            onRedo = {},
            onCompileToDex = {},
            onSaveAndSign = { _, _, _ -> },
            onAnalyzeObfuscated = {},
            onAnalyzeObfuscatedFast = { switchedToFast = true },
            onContinueDeobfWaiting = {},
            onToggleDeobfSuggestion = {},
            onSetAllDeobfSelected = {},
            onApplyDeobfSuggestions = {},
            onDismissDeobfDialog = {},
            onExportSavedFile = {},
            onShareSavedFile = {},
            onDismissSavedBanner = {},
            onClose = {},
          )
        }
      }
    }

    composeRule.onNodeWithTag("deobf_phase_text").assertIsDisplayed()
    composeRule.onNodeWithTag("deobf_slow_connect_card").assertIsDisplayed()
    composeRule.onNodeWithTag("deobf_switch_fast_btn").assertIsDisplayed().performClick()
    assertTrue(switchedToFast)
  }

  @Test
  fun `ai deobfuscation formatErrorMessage classifies offline stall and app check failures`() {
    val offline = AiDeobfuscationEngine.formatErrorMessage(
      error = NoNetworkException("offline"),
      fallback = "fallback",
      offlineText = "Sin red",
    )
    assertEquals("Sin red", offline)

    val stall = AiDeobfuscationEngine.formatErrorMessage(
      error = AiConnectionStallException("stalled", "gemini-4-hydrogen", 22, isInitialStall = true),
      fallback = "fallback",
      stallInitialText = { model, secs -> "Stalled on $model at ${secs}s" },
    )
    assertEquals("Stalled on gemini-4-hydrogen at 22s", stall)

    val appCheck = AiDeobfuscationEngine.formatErrorMessage(
      error = AppCheckAttestationException("debug token rejected"),
      fallback = "fallback",
      appCheckText = { detail -> "AppCheck: $detail" },
    )
    assertEquals("AppCheck: debug token rejected", appCheck)

    val quota = AiDeobfuscationEngine.formatErrorMessage(
      error = QuotaExceededException::class.java.getDeclaredConstructor(String::class.java, Throwable::class.java)
        .newInstance("Quota exceeded", null),
      fallback = "fallback",
      rateLimitedText = "Rate limited",
    )
    assertEquals("Rate limited", quota)
  }

  @Test
  fun `ai deobfuscation failover classifier allows transient errors only`() {
    val reqTimeout = RequestTimeoutException::class.java
      .getDeclaredConstructor(String::class.java, Throwable::class.java, List::class.java)
      .newInstance("timeout", null, emptyList<Any>())
    val quota = QuotaExceededException::class.java
      .getDeclaredConstructor(String::class.java, Throwable::class.java)
      .newInstance("quota", null)
    val serverCtor = ServerException::class.java
      .getDeclaredConstructor(String::class.java, Throwable::class.java)

    assertTrue(AiDeobfuscationEngine.isTransientAiFailure(reqTimeout))
    assertTrue(AiDeobfuscationEngine.isTransientAiFailure(quota))
    assertTrue(AiDeobfuscationEngine.isTransientAiFailure(serverCtor.newInstance("HTTP 503 Service Unavailable", null)))
    assertTrue(AiDeobfuscationEngine.isTransientAiFailure(serverCtor.newInstance("HTTP 429 too many requests", null)))
    assertTrue(
      AiDeobfuscationEngine.isTransientAiFailure(
        AiConnectionStallException("stall", AiDeobfuscationEngine.PRIMARY_MODEL_NAME, 22, isInitialStall = true)
      )
    )

    assertFalse(AiDeobfuscationEngine.isTransientAiFailure(serverCtor.newInstance("HTTP 400 Invalid argument", null)))
    assertFalse(AiDeobfuscationEngine.isTransientAiFailure(serverCtor.newInstance("HTTP 403 App Check token invalid", null)))
    assertFalse(AiDeobfuscationEngine.isTransientAiFailure(AppCheckAttestationException("missing token")))
    assertFalse(AiDeobfuscationEngine.isTransientAiFailure(NoNetworkException("offline")))
  }

  @Test
  fun `deobfuscation dialog displays auto-fallback badge when switched to Flash-Lite`() {
    val sampleClass = DexClassInfo(
      fullName = "com.demo.BigClass",
      packageName = "com.demo",
      simpleName = "BigClass",
      dexEntryName = "classes.dex",
      methodCount = 20,
      fieldCount = 10,
      isInterface = false,
      isEnum = false,
    )
    composeRule.activityRule.scenario.onActivity { activity ->
      activity.setContent {
        DexForgeTheme(darkTheme = true) {
          JavaCodeEditorScreen(
            state = DexEditorState(
              targetFilePath = "/tmp/classes.dex",
              targetApkPath = null,
              targetDisplayName = "classes.dex",
              selectedClass = sampleClass,
              showClassBrowser = false,
              decompilerMode = DecompilerMode.JAVA,
              javaCode = "class BigClass {}",
              deobfuscationState = DeobfuscationUiState.Loading(
                elapsedSeconds = 26,
                streamedChars = 0,
                chunkCount = 0,
                awaitingContinueDecision = false,
                useFastModel = false,
                phase = DeobfuscationPhase.CONNECTING_MODEL,
                activeModelName = AiDeobfuscationEngine.FAST_MODEL_NAME,
                autoFallbackUsed = true,
                candidateCount = 12,
                isSlowInitialConnection = true,
              ),
            ),
            onSelectClass = {},
            onOpenPackageFolder = {},
            onNavigateUpFolder = {},
            onOpenClassBrowser = {},
            onReturnToCodeEditor = {},
            onCompileAndReturnToBrowser = {},
            onDiscardAndReturnToBrowser = {},
            onSwitchDexEntry = {},
            onSearchQueryChange = {},
            onSearchScopeChange = {},
            onModeChange = {},
            onCodeChange = {},
            onUndo = {},
            onRedo = {},
            onCompileToDex = {},
            onSaveAndSign = { _, _, _ -> },
            onAnalyzeObfuscated = {},
            onAnalyzeObfuscatedFast = {},
            onContinueDeobfWaiting = {},
            onToggleDeobfSuggestion = {},
            onSetAllDeobfSelected = {},
            onApplyDeobfSuggestions = {},
            onDismissDeobfDialog = {},
            onExportSavedFile = {},
            onShareSavedFile = {},
            onDismissSavedBanner = {},
            onClose = {},
          )
        }
      }
    }

    composeRule.onNodeWithTag("deobf_meta_text").assertIsDisplayed()
    composeRule.onNodeWithTag("deobf_slow_connect_card").assertDoesNotExist()
  }
}
