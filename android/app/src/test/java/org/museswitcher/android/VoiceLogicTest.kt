package org.museswitcher.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.museswitcher.android.data.WEBVIEW_RESOURCE_AUDIO_CAPTURE
import org.museswitcher.android.data.WEBVIEW_RESOURCE_VIDEO_CAPTURE
import org.museswitcher.android.data.appendVoiceText
import org.museswitcher.android.data.grantedMediaResources
import org.museswitcher.android.data.isTrustedMediaHost

class VoiceLogicTest {

    @Test
    fun appendToEmptyBoxFillsIt() {
        assertEquals("你好", appendVoiceText("", " 你好 "))
        assertEquals("你好", appendVoiceText("   ", "你好"))
    }

    @Test
    fun appendToExistingTextKeepsItEditable() {
        assertEquals("已有内容 你好", appendVoiceText("已有内容", "你好"))
        assertEquals("已有内容。你好", appendVoiceText("已有内容。", "你好"))
        assertEquals("hello world", appendVoiceText("hello", "world"))
        assertEquals("已有内容", appendVoiceText("已有内容", "  "))
    }

    @Test
    fun trustedHostsOnly() {
        assertTrue(isTrustedMediaHost("muse.ai"))
        assertTrue(isTrustedMediaHost("www.muse.ai"))
        assertTrue(isTrustedMediaHost("meta.com"))
        assertTrue(isTrustedMediaHost("API.META.COM"))
        assertFalse(isTrustedMediaHost("muse.ai.evil.com"))
        assertFalse(isTrustedMediaHost("evilmuse.ai"))
        assertFalse(isTrustedMediaHost("example.com"))
        assertFalse(isTrustedMediaHost(null))
        assertFalse(isTrustedMediaHost(""))
    }

    @Test
    fun webViewGrantsAudioOnlyForTrustedHosts() {
        val both = arrayOf(WEBVIEW_RESOURCE_AUDIO_CAPTURE, WEBVIEW_RESOURCE_VIDEO_CAPTURE)
        assertEquals(
            listOf(WEBVIEW_RESOURCE_AUDIO_CAPTURE),
            grantedMediaResources("muse.ai", both).toList(),
        )
        assertEquals(
            listOf(WEBVIEW_RESOURCE_AUDIO_CAPTURE),
            grantedMediaResources("www.meta.com", both).toList(),
        )
        // Camera alone is always denied, even on trusted hosts.
        assertTrue(
            grantedMediaResources("muse.ai", arrayOf(WEBVIEW_RESOURCE_VIDEO_CAPTURE)).isEmpty(),
        )
        // Untrusted origins get nothing.
        assertTrue(grantedMediaResources("example.com", both).isEmpty())
        assertTrue(grantedMediaResources(null, both).isEmpty())
    }
}
