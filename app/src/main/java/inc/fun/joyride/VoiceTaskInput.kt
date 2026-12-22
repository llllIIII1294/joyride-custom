package inc.`fun`.joyride

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * Handles Android system speech-to-text for custom model tasks.
 * Prefers inline SpeechRecognizer for instant partial feedback and falls back to the
 * system RecognizerIntent dialog when inline recognition is unavailable on a device.
 */
internal class VoiceTaskInput(
    private val context: Context,
    private val onState: (listening: Boolean, hint: String) -> Unit,
    private val onPartial: (String) -> Unit,
    private val onResult: (text: String, autoRun: Boolean) -> Unit,
    private val onFallbackIntent: (Intent, autoRun: Boolean) -> Unit,
    private val onError: (String) -> Unit,
) {
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var pendingAutoRun = false

    val isListening: Boolean get() = listening

    fun start(autoRun: Boolean) {
        if (listening) {
            stop()
            return
        }
        pendingAutoRun = autoRun
        val intent = buildIntent()
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            trySystemDialog(intent, autoRun)
            return
        }
        runCatching {
            val sr = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = sr
            listening = true
            onState(true, "正在聆听，请说出要执行的任务…")
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    onState(true, "正在聆听，请说出要执行的任务…")
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    onState(true, "正在识别语音…")
                }

                override fun onError(error: Int) {
                    val runAfter = pendingAutoRun
                    release()
                    when (error) {
                        SpeechRecognizer.ERROR_CLIENT,
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> trySystemDialog(buildIntent(), runAfter)
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> onError("未检测到语音内容，请再试一次或直接输入文字")
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> onError("语音识别网络异常，可直接输入文字或重试")
                        else -> onError("语音识别失败（错误码 $error），可直接输入文字")
                    }
                }

                override fun onResults(results: Bundle?) {
                    val runAfter = pendingAutoRun
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    release()
                    if (text.isNotEmpty()) onResult(text, runAfter)
                    else onError("未识别到有效语音内容")
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotEmpty()) onPartial(partial)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            sr.startListening(intent)
        }.onFailure {
            release()
            trySystemDialog(intent, autoRun)
        }
    }

    fun stop() {
        runCatching { recognizer?.stopListening() }
        release()
    }

    fun cancel() {
        runCatching { recognizer?.cancel() }
        release()
    }

    private fun release() {
        listening = false
        val current = recognizer
        recognizer = null
        runCatching { current?.destroy() }
        onState(false, "")
    }

    private fun trySystemDialog(intent: Intent, autoRun: Boolean) {
        if (intent.resolveActivity(context.packageManager) != null) {
            onFallbackIntent(intent, autoRun)
        } else {
            onError("当前设备未安装系统语音识别服务，请直接输入文字或使用输入法语音输入")
        }
    }

    private fun buildIntent(): Intent {
        val localeTag = Locale.getDefault().toLanguageTag().ifBlank { "zh-CN" }
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "说出你想让 Joy 执行的操作")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
    }
}
