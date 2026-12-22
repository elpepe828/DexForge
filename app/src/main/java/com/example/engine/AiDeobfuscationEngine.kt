package com.example.engine

import android.content.Context
import android.util.Log
import com.example.model.DeobfuscationPhase
import com.example.model.DeobfuscationSymbolKind
import com.example.util.AppCheckAttestationException
import com.example.util.NoNetworkException
import com.example.util.verifyAppCheckAndNetwork
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.ContentBlockedException
import com.google.firebase.ai.type.PromptBlockedException
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestOptions
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseStoppedException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ServiceDisabledException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.UnsupportedUserLocationException
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class DeobfuscationProgress(
  val phase: DeobfuscationPhase,
  val streamedChars: Int = 0,
  val chunkCount: Int = 0,
  val activeModelName: String = AiDeobfuscationEngine.PRIMARY_MODEL_NAME,
  val autoFastSelected: Boolean = false,
  val autoFallbackUsed: Boolean = false,
  val candidateCount: Int = 0,
  val isSlowInitialConnection: Boolean = false,
)

class AiConnectionStallException(
  message: String,
  val modelName: String,
  val waitedSeconds: Int,
  val isInitialStall: Boolean,
) : Exception(message)

object AiDeobfuscationEngine {

  private const val TAG = "AiDeobfuscationEngine"
  private const val MAX_CODE_CHARS_PRIMARY = 12_000
  private const val MAX_CODE_CHARS_FAST = 8_500
  private const val MAX_CANDIDATE_HINTS = 24

  private const val REQUEST_TIMEOUT_MS = 60_000L
  private const val APP_CHECK_TIMEOUT_MS = 12_000L
  private const val PRIMARY_TIMEOUT_MS = 25_000L
  private const val FALLBACK_TIMEOUT_MS = 35_000L
  private const val SLOW_FIRST_CHUNK_HINT_MS = 8_000L
  private const val FIRST_CHUNK_STALL_TIMEOUT_MS = 22_000L
  private const val MID_STREAM_IDLE_TIMEOUT_MS = 20_000L

  const val PRIMARY_MODEL_NAME = "gemini-4-hydrogen"
  const val FAST_MODEL_NAME = "gemini-3.5-flash-lite"

  private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
  private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
  private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
  )

  private val renamesSchema = Schema.obj(
    properties = mapOf(
      "summary" to Schema.string(
        description = "1-2 concise sentences explaining what this class does."
      ),
      "renames" to Schema.array(
        description = "Suggested contextual renames for obfuscated symbols.",
        items = Schema.obj(
          properties = mapOf(
            "originalName" to Schema.string(
              description = "Exact obfuscated identifier from the code."
            ),
            "suggestedName" to Schema.string(
              description = "Meaningful Java name (camelCase or PascalCase)."
            ),
            "kind" to Schema.enumeration(
              values = listOf("CLASS", "FIELD", "METHOD", "PARAM_OR_VAR"),
              description = "Symbol kind."
            ),
            "reason" to Schema.string(
              description = "Brief reason from context (max 8 words)."
            ),
          )
        )
      )
    )
  )

  private fun createModel(
    modelName: String,
    level: ThinkingLevel,
    maxTokens: Int,
    temp: Float,
  ): GenerativeModel = Firebase.ai.generativeModel(
    modelName = modelName,
    generationConfig = generationConfig {
      temperature = temp
      maxOutputTokens = maxTokens
      responseMimeType = "application/json"
      responseSchema = renamesSchema
      thinkingConfig = thinkingConfig {
        thinkingLevel = level
      }
    },
    requestOptions = RequestOptions(REQUEST_TIMEOUT_MS),
  )

  private val primaryModel by lazy {
    // gemini-4-hydrogen defaults to HIGH and rejects MINIMAL with HTTP 400; LOW minimizes latency safely.
    createModel(
      modelName = PRIMARY_MODEL_NAME,
      level = ThinkingLevel.LOW,
      maxTokens = 6144,
      temp = 0.2f,
    )
  }

  private val fastModel by lazy {
    createModel(
      modelName = FAST_MODEL_NAME,
      level = ThinkingLevel.MINIMAL,
      maxTokens = 4096,
      temp = 0.15f,
    )
  }

  internal fun isTransientAiFailure(e: Throwable): Boolean {
    if (e is RequestTimeoutException || e is QuotaExceededException || e is AiConnectionStallException) {
      return true
    }
    if (e is ServerException) {
      // Firebase AI maps non-lowercase-quota 429s and 503/504 responses to ServerException.
      val message = e.message.orEmpty().lowercase()
      if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
        return false
      }
      return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
        TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
    }
    return false
  }

  suspend fun analyzeClassForDeobfuscation(
    context: Context,
    fullClassName: String,
    simpleClassName: String,
    javaSource: String,
    languageTag: String,
    useFastModel: Boolean = false,
    relatedClassContext: String = "",
    onProgress: (DeobfuscationProgress) -> Unit = {},
  ): DeobfuscationPlan {
    // Phase 1: Compact Java context & extract obfuscated symbol candidates locally (~2-10ms).
    onProgress(
      DeobfuscationProgress(
        phase = DeobfuscationPhase.PREPARING_CONTEXT,
        activeModelName = if (useFastModel) FAST_MODEL_NAME else PRIMARY_MODEL_NAME,
      )
    )

    val prepared = JavaSymbolRenamer.prepareCompactContextForAi(
      javaSource = javaSource,
      topLevelClassSimpleName = simpleClassName,
      maxChars = if (useFastModel) MAX_CODE_CHARS_FAST else MAX_CODE_CHARS_PRIMARY,
    )

    if (prepared.candidates.isEmpty()) {
      return DeobfuscationPlan(
        summary = "",
        suggestions = emptyList(),
      )
    }

    val autoFast = !useFastModel && prepared.isSmallClass
    val startWithFast = useFastModel || autoFast
    val candidateCount = prepared.candidates.size

    // Phase 2: Pre-flight network + App Check token verification (fails fast if offline or misconfigured).
    onProgress(
      DeobfuscationProgress(
        phase = DeobfuscationPhase.CHECKING_APP_CHECK,
        activeModelName = if (startWithFast) FAST_MODEL_NAME else PRIMARY_MODEL_NAME,
        autoFastSelected = autoFast,
        candidateCount = candidateCount,
      )
    )
    verifyAppCheckAndNetwork(context, timeoutMs = APP_CHECK_TIMEOUT_MS)

    val explanationLanguage = when {
      languageTag.startsWith("es", ignoreCase = true) -> "Spanish"
      languageTag.startsWith("pt", ignoreCase = true) -> "Portuguese"
      languageTag.startsWith("fr", ignoreCase = true) -> "French"
      languageTag.startsWith("zh", ignoreCase = true) -> "Simplified Chinese"
      languageTag.startsWith("en", ignoreCase = true) -> "English"
      else -> "Spanish"
    }

    val candidateHints = prepared.candidates
      .take(MAX_CANDIDATE_HINTS)
      .joinToString(", ") { cand ->
        val tag = when (cand.kindHint) {
          DeobfuscationSymbolKind.CLASS -> "C"
          DeobfuscationSymbolKind.METHOD -> "M"
          DeobfuscationSymbolKind.FIELD -> "F"
          DeobfuscationSymbolKind.PARAM_OR_VAR -> "V"
        }
        "${cand.name}($tag)"
      }

    val prompt = buildString {
      appendLine("Android Java deobfuscator. Infer idiomatic English Java names for obfuscated identifiers from APIs, strings, types, and control flow.")
      appendLine("Rules:")
      appendLine("- 'summary' & 'reason' in $explanationLanguage (max 8 words per reason).")
      appendLine("- 'suggestedName' valid unique Java identifier (no keywords, no SDK overrides like onCreate/toString/equals/hashCode/run).")
      appendLine("- Prioritize these detected candidates: $candidateHints")
      if (relatedClassContext.isNotBlank()) {
        appendLine("Cross-class context (stay consistent with these names):")
        appendLine(relatedClassContext.take(1_800))
      }
      appendLine("Class: $fullClassName")
      appendLine("```java")
      appendLine(prepared.compactCode)
      appendLine("```")
    }

    val (rawJson, finalModelName, finalChunks, usedFallback) = if (startWithFast) {
      val result = streamWithWatchdog(
        model = fastModel,
        modelName = FAST_MODEL_NAME,
        prompt = prompt,
        attemptTimeoutMs = FALLBACK_TIMEOUT_MS,
        autoFastSelected = autoFast,
        autoFallbackUsed = false,
        candidateCount = candidateCount,
        onProgress = onProgress,
      )
      Quad(result.first, FAST_MODEL_NAME, result.second, false)
    } else {
      try {
        val result = streamWithWatchdog(
          model = primaryModel,
          modelName = PRIMARY_MODEL_NAME,
          prompt = prompt,
          attemptTimeoutMs = PRIMARY_TIMEOUT_MS,
          autoFastSelected = false,
          autoFallbackUsed = false,
          candidateCount = candidateCount,
          onProgress = onProgress,
        )
        Quad(result.first, PRIMARY_MODEL_NAME, result.second, false)
      } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Log.w(TAG, "Primary model $PRIMARY_MODEL_NAME timed out after ${PRIMARY_TIMEOUT_MS}ms; failing over to $FAST_MODEL_NAME", e)
        val fallbackResult = streamWithWatchdog(
          model = fastModel,
          modelName = FAST_MODEL_NAME,
          prompt = prompt,
          attemptTimeoutMs = FALLBACK_TIMEOUT_MS,
          autoFastSelected = false,
          autoFallbackUsed = true,
          candidateCount = candidateCount,
          onProgress = onProgress,
        )
        Quad(fallbackResult.first, FAST_MODEL_NAME, fallbackResult.second, true)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (!isTransientAiFailure(e)) {
          throw e
        }
        currentCoroutineContext().ensureActive()
        Log.w(TAG, "Primary model $PRIMARY_MODEL_NAME hit transient error; failing over to $FAST_MODEL_NAME", e)
        val fallbackResult = streamWithWatchdog(
          model = fastModel,
          modelName = FAST_MODEL_NAME,
          prompt = prompt,
          attemptTimeoutMs = FALLBACK_TIMEOUT_MS,
          autoFastSelected = false,
          autoFallbackUsed = true,
          candidateCount = candidateCount,
          onProgress = onProgress,
        )
        Quad(fallbackResult.first, FAST_MODEL_NAME, fallbackResult.second, true)
      }
    }

    onProgress(
      DeobfuscationProgress(
        phase = DeobfuscationPhase.PARSING,
        streamedChars = rawJson.length,
        chunkCount = finalChunks,
        activeModelName = finalModelName,
        autoFastSelected = autoFast,
        autoFallbackUsed = usedFallback,
        candidateCount = candidateCount,
      )
    )

    return JavaSymbolRenamer.parseDeobfuscationJson(
      rawJson = rawJson,
      javaSource = javaSource,
      topLevelClassSimpleName = simpleClassName,
    )
  }

  private suspend fun streamWithWatchdog(
    model: GenerativeModel,
    modelName: String,
    prompt: String,
    attemptTimeoutMs: Long,
    autoFastSelected: Boolean,
    autoFallbackUsed: Boolean,
    candidateCount: Int,
    onProgress: (DeobfuscationProgress) -> Unit,
  ): Pair<String, Int> {
    val accumulated = StringBuilder()
    val chunkCounter = AtomicInteger(0)

    onProgress(
      DeobfuscationProgress(
        phase = DeobfuscationPhase.CONNECTING_MODEL,
        activeModelName = modelName,
        autoFastSelected = autoFastSelected,
        autoFallbackUsed = autoFallbackUsed,
        candidateCount = candidateCount,
      )
    )

    val startMs = System.currentTimeMillis()
    val lastActivityMs = AtomicLong(startMs)
    val slowHintSent = AtomicReference(false)
    val stallFailure = AtomicReference<AiConnectionStallException?>(null)

    try {
      withTimeout(attemptTimeoutMs) {
        coroutineScope {
          val watchdog = launch {
            while (isActive) {
              delay(1_000L)
              val now = System.currentTimeMillis()
              val chunks = chunkCounter.get()
              if (chunks == 0) {
                val elapsedInitial = now - startMs
                if (!autoFallbackUsed &&
                  elapsedInitial >= SLOW_FIRST_CHUNK_HINT_MS &&
                  slowHintSent.compareAndSet(false, true)
                ) {
                  onProgress(
                    DeobfuscationProgress(
                      phase = DeobfuscationPhase.CONNECTING_MODEL,
                      streamedChars = 0,
                      chunkCount = 0,
                      activeModelName = modelName,
                      autoFastSelected = autoFastSelected,
                      autoFallbackUsed = false,
                      candidateCount = candidateCount,
                      isSlowInitialConnection = true,
                    )
                  )
                }
                if (elapsedInitial >= FIRST_CHUNK_STALL_TIMEOUT_MS) {
                  val exc = AiConnectionStallException(
                    message = "No initial response from $modelName after ${(elapsedInitial / 1000).toInt()}s.",
                    modelName = modelName,
                    waitedSeconds = (elapsedInitial / 1000).toInt(),
                    isInitialStall = true,
                  )
                  stallFailure.set(exc)
                  throw exc
                }
              } else {
                val idleMs = now - lastActivityMs.get()
                if (idleMs >= MID_STREAM_IDLE_TIMEOUT_MS) {
                  val exc = AiConnectionStallException(
                    message = "Stream from $modelName stalled for ${(idleMs / 1000).toInt()}s.",
                    modelName = modelName,
                    waitedSeconds = (idleMs / 1000).toInt(),
                    isInitialStall = false,
                  )
                  stallFailure.set(exc)
                  throw exc
                }
              }
            }
          }

          try {
            model.generateContentStream(prompt).collect { chunk ->
              val currentChunks = chunkCounter.incrementAndGet()
              lastActivityMs.set(System.currentTimeMillis())

              val chunkText = chunk.text.orEmpty()
              if (chunkText.isNotEmpty()) {
                accumulated.append(chunkText)
                onProgress(
                  DeobfuscationProgress(
                    phase = DeobfuscationPhase.STREAMING,
                    streamedChars = accumulated.length,
                    chunkCount = currentChunks,
                    activeModelName = modelName,
                    autoFastSelected = autoFastSelected,
                    autoFallbackUsed = autoFallbackUsed,
                    candidateCount = candidateCount,
                    isSlowInitialConnection = false,
                  )
                )
              } else {
                // Thought/metadata SSE chunk arrived while non-thought JSON text hasn't started yet.
                val nextPhase = if (accumulated.isEmpty()) {
                  DeobfuscationPhase.THINKING
                } else {
                  DeobfuscationPhase.STREAMING
                }
                onProgress(
                  DeobfuscationProgress(
                    phase = nextPhase,
                    streamedChars = accumulated.length,
                    chunkCount = currentChunks,
                    activeModelName = modelName,
                    autoFastSelected = autoFastSelected,
                    autoFallbackUsed = autoFallbackUsed,
                    candidateCount = candidateCount,
                    isSlowInitialConnection = false,
                  )
                )
              }
            }
          } finally {
            watchdog.cancel()
          }
        }
      }
    } catch (e: TimeoutCancellationException) {
      stallFailure.get()?.let { throw it }
      throw e
    } catch (e: CancellationException) {
      stallFailure.get()?.let { throw it }
      throw e
    } catch (e: Exception) {
      stallFailure.get()?.let { throw it }
      Log.e(
        TAG,
        "Deobfuscation stream failed (model=$modelName, chunks=${chunkCounter.get()}, streamedChars=${accumulated.length})",
        e,
      )
      throw e
    }

    val rawJson = accumulated.toString().trim()
      .takeIf { it.isNotEmpty() }
      ?: throw IllegalStateException("Empty AI response.")

    return rawJson to chunkCounter.get()
  }

  private data class Quad<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
  )

  fun formatErrorMessage(
    error: Throwable,
    fallback: String,
    offlineText: String? = null,
    stallInitialText: ((String, Int) -> String)? = null,
    appCheckText: ((String) -> String)? = null,
    responseStoppedText: String? = null,
    rateLimitedText: String? = null,
  ): String {
    if (error is NoNetworkException && offlineText != null) {
      return offlineText
    }
    if (error is AiConnectionStallException && error.isInitialStall && stallInitialText != null) {
      return stallInitialText(error.modelName, error.waitedSeconds)
    }
    if (error is AppCheckAttestationException && appCheckText != null) {
      return appCheckText(error.localizedMessage ?: error.message.orEmpty())
    }
    if (error is ResponseStoppedException && responseStoppedText != null) {
      return responseStoppedText
    }
    if (error is QuotaExceededException && rateLimitedText != null) {
      return rateLimitedText
    }
    if (error is UnknownHostException && offlineText != null) {
      return "$offlineText (${error.localizedMessage ?: "DNS"})"
    }
    if (error is SocketTimeoutException || error is TimeoutCancellationException || error is RequestTimeoutException) {
      return error.localizedMessage?.takeIf { it.isNotBlank() } ?: fallback
    }
    if (error is ServiceDisabledException || error is UnsupportedUserLocationException ||
      error is PromptBlockedException || error is ContentBlockedException
    ) {
      return error.localizedMessage?.takeIf { it.isNotBlank() } ?: fallback
    }

    val msg = error.localizedMessage?.trim().orEmpty()
    val causeMsg = error.cause?.localizedMessage?.trim().orEmpty()
    val combinedLower = "$msg $causeMsg".lowercase()
    return when {
      msg.contains("403") || causeMsg.contains("403") ->
        "HTTP 403 (App Check / Firebase permissions): ${msg.ifEmpty { causeMsg }}"
      rateLimitedText != null && (combinedLower.contains("429") || combinedLower.contains("quota") ||
        combinedLower.contains("rate limit") || combinedLower.contains("too many requests")) ->
        rateLimitedText
      msg.isNotEmpty() && causeMsg.isNotEmpty() && !msg.contains(causeMsg) -> "$msg ($causeMsg)"
      msg.isNotEmpty() -> msg
      causeMsg.isNotEmpty() -> causeMsg
      else -> "${error::class.java.simpleName}: $fallback"
    }
  }
}
