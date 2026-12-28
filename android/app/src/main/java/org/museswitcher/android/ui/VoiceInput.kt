package org.museswitcher.android.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Mic button for speech-to-text into a composer (v1.13.6).
 *
 * Uses the system SpeechRecognizer when a recognition service exists,
 * falls back to the system RecognizerIntent activity, and otherwise
 * tells the user to use their keyboard's voice input. Recognized text
 * goes to [onText] (callers append it to the composer); it is never
 * auto-sent and stays editable. This is dictation, not a real-time
 * voice conversation.
 *
 * First tap requests RECORD_AUDIO; denial shows a guide to the system
 * app settings instead of silently doing nothing.
 */
@Composable
fun VoiceInputButton(
    isEn: Boolean,
    enabled: Boolean = true,
    showLabel: Boolean = false,
    onText: (String) -> Unit,
) {
    val context = LocalContext.current
    var listening by remember { mutableStateOf(false) }
    var partial by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var showPermissionGuide by remember { mutableStateOf(false) }
    var recognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }
    var cancelled by remember { mutableStateOf(false) }

    fun destroyRecognizer() {
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    DisposableEffect(Unit) {
        onDispose { destroyRecognizer() }
    }

    fun noServiceMessage(): String = AppLang.bi(
        isEn,
        "本机没有可用的系统语音识别服务。可改用输入法自带的语音输入（键盘上的麦克风键）；识别结果只会填入输入框，不会自动发送。",
        "No system speech recognition service on this device. Use your keyboard's voice input instead; recognized text only fills the box and is never auto-sent.",
    )

    fun errorMessage(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
            AppLang.bi(isEn, "没听清，请再说一次。", "Didn't catch that — please try again.")
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            AppLang.bi(
                isEn,
                "录音权限未授予，语音输入不可用。可在系统设置中为 MuseMux 开启麦克风权限。",
                "Microphone permission not granted. Enable it for MuseMux in system settings.",
            )
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_SERVER,
        ->
            AppLang.bi(
                isEn,
                "语音识别服务网络异常，请稍后重试，或改用输入法语音。",
                "Speech service network error — retry later or use keyboard voice input.",
            )
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            AppLang.bi(isEn, "语音识别正忙，请稍后再试。", "Speech recognizer is busy — try again shortly.")
        SpeechRecognizer.ERROR_AUDIO ->
            AppLang.bi(isEn, "录音失败，请检查麦克风后重试。", "Audio recording failed — check the microphone and retry.")
        else ->
            AppLang.bi(
                isEn,
                "语音识别失败（错误码 $code），可重试或改用输入法语音。",
                "Speech recognition failed (error $code) — retry or use keyboard voice input.",
            )
    }

    val intentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        listening = false
        val spoken = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull { it.isNotBlank() }
        if (spoken != null) {
            onText(spoken)
        } else if (result.resultCode != android.app.Activity.RESULT_OK) {
            message = AppLang.bi(isEn, "已取消语音输入。", "Voice input cancelled.")
        } else {
            message = AppLang.bi(isEn, "没听清，请再说一次。", "Didn't catch that — please try again.")
        }
    }

    fun startRecognition() {
        cancelled = false
        partial = ""
        if (SpeechRecognizer.isRecognitionAvailable(context)) {
            try {
                destroyRecognizer()
                val sr = SpeechRecognizer.createSpeechRecognizer(context)
                recognizer = sr
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        listening = true
                    }

                    override fun onBeginningOfSpeech() {
                        listening = true
                    }

                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        val wasCancelled = cancelled
                        listening = false
                        destroyRecognizer()
                        message = if (wasCancelled) {
                            AppLang.bi(isEn, "已取消语音输入。", "Voice input cancelled.")
                        } else {
                            errorMessage(error)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        listening = false
                        destroyRecognizer()
                        val spoken = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull { it.isNotBlank() }
                        if (spoken != null) {
                            onText(spoken)
                        } else {
                            message = AppLang.bi(
                                isEn,
                                "没听清，请再说一次。",
                                "Didn't catch that — please try again.",
                            )
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val text = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull { it.isNotBlank() }
                        if (text != null) partial = text
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                }
                listening = true
                sr.startListening(intent)
                return
            } catch (_: Exception) {
                listening = false
                destroyRecognizer()
                // fall through to the intent / no-service path
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(
                RecognizerIntent.EXTRA_PROMPT,
                AppLang.bi(isEn, "请说话，识别结果填入输入框", "Speak — text fills the box"),
            )
        }
        if (intent.resolveActivity(context.packageManager) == null) {
            message = noServiceMessage()
            return
        }
        try {
            intentLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            message = noServiceMessage()
        } catch (_: Exception) {
            message = noServiceMessage()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startRecognition()
        } else {
            showPermissionGuide = true
        }
    }

    fun onMicClick() {
        if (listening) return
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            startRecognition()
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    if (showLabel) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                AppLang.bi(isEn, "语音转文字", "Voice to text"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(2.dp))
            IconButton(onClick = { onMicClick() }, enabled = enabled && !listening) {
                Icon(
                    Icons.Default.Mic,
                    contentDescription = AppLang.bi(isEn, "语音输入", "Voice input"),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    } else {
        IconButton(onClick = { onMicClick() }, enabled = enabled && !listening) {
            Icon(
                Icons.Default.Mic,
                contentDescription = AppLang.bi(isEn, "语音输入", "Voice input"),
                tint = if (enabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }

    if (listening) {
        AlertDialog(
            onDismissRequest = {
                cancelled = true
                try {
                    recognizer?.cancel()
                } catch (_: Exception) {
                }
                listening = false
                destroyRecognizer()
                message = AppLang.bi(isEn, "已取消语音输入。", "Voice input cancelled.")
            },
            title = { Text(AppLang.bi(isEn, "正在听…", "Listening…")) },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator()
                    Spacer(Modifier.width(12.dp))
                    Text(
                        partial.ifBlank {
                            AppLang.bi(
                                isEn,
                                "请说话，识别结果会填入输入框（不会自动发送）。",
                                "Speak — recognized text fills the box (never auto-sent).",
                            )
                        },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        cancelled = true
                        try {
                            recognizer?.cancel()
                        } catch (_: Exception) {
                        }
                        listening = false
                        destroyRecognizer()
                        message = AppLang.bi(isEn, "已取消语音输入。", "Voice input cancelled.")
                    },
                ) { Text(AppLang.bi(isEn, "取消识别", "Cancel")) }
            },
        )
    }

    if (showPermissionGuide) {
        AlertDialog(
            onDismissRequest = { showPermissionGuide = false },
            title = { Text(AppLang.bi(isEn, "需要录音权限", "Microphone permission needed")) },
            text = {
                Text(
                    AppLang.bi(
                        isEn,
                        "语音输入需要录音权限，识别结果只填入输入框、不会自动发送。可到系统设置中为 MuseMux 开启麦克风权限后再试；也可以改用输入法自带的语音输入。",
                        "Voice input needs microphone permission; recognized text only fills the box and is never auto-sent. Enable the microphone for MuseMux in system settings, or use your keyboard's voice input.",
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPermissionGuide = false
                        try {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", context.packageName, null),
                                ),
                            )
                        } catch (_: Exception) {
                            message = AppLang.bi(
                                isEn,
                                "无法打开系统设置，请手动到设置中为 MuseMux 开启麦克风权限。",
                                "Could not open system settings — enable the microphone for MuseMux manually.",
                            )
                        }
                    },
                ) { Text(AppLang.bi(isEn, "去设置", "Open settings")) }
            },
            dismissButton = {
                TextButton(onClick = { showPermissionGuide = false }) {
                    Text(AppLang.bi(isEn, "取消", "Cancel"))
                }
            },
        )
    }

    message?.let { text ->
        AlertDialog(
            onDismissRequest = { message = null },
            title = { Text(AppLang.bi(isEn, "语音输入", "Voice input")) },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = { message = null }) {
                    Text(AppLang.bi(isEn, "知道了", "OK"))
                }
            },
        )
    }
}
