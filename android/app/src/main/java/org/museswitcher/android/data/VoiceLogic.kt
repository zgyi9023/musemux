package org.museswitcher.android.data

/**
 * Pure voice-input helpers (unit-tested, no Android dependencies).
 *
 * Voice input is speech-to-text into the composer only: the recognized
 * text is appended to whatever is already typed (or fills an empty box),
 * stays editable, and is never auto-sent. This is not a real-time voice
 * conversation.
 */

/** Append recognized speech to the current composer text. */
fun appendVoiceText(existing: String, spoken: String): String {
    val text = spoken.trim()
    if (text.isEmpty()) return existing
    if (existing.isBlank()) return text
    val base = existing.trimEnd()
    val last = base.lastOrNull()
    val needsSeparator = last != null &&
        !last.isWhitespace() &&
        last !in "，。！？；：、,.!?;:…"
    return if (needsSeparator) "$base $text" else "$base$text"
}

/**
 * Hosts allowed to capture microphone audio inside the local account
 * WebView (in-page dictation). Exact host or a subdomain of muse.ai /
 * meta.com only; lookalikes such as "muse.ai.evil.com" or "evilmuse.ai"
 * are rejected.
 */
fun isTrustedMediaHost(host: String?): Boolean {
    val h = host?.trim()?.lowercase()?.trimEnd('.').orEmpty()
    if (h.isEmpty()) return false
    return h == "muse.ai" || h.endsWith(".muse.ai") ||
        h == "meta.com" || h.endsWith(".meta.com")
}

const val WEBVIEW_RESOURCE_AUDIO_CAPTURE = "android.webkit.resource.AUDIO_CAPTURE"
const val WEBVIEW_RESOURCE_VIDEO_CAPTURE = "android.webkit.resource.VIDEO_CAPTURE"

/**
 * Filter a WebView media-permission request down to what we grant:
 * audio capture only, and only for trusted hosts. Camera (video
 * capture) is always denied, as is every other resource and every
 * untrusted origin.
 */
fun grantedMediaResources(host: String?, resources: Array<String>): Array<String> {
    if (!isTrustedMediaHost(host)) return emptyArray()
    return resources.filter { it == WEBVIEW_RESOURCE_AUDIO_CAPTURE }.toTypedArray()
}
