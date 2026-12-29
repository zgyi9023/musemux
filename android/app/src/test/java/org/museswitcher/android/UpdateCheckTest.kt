package org.museswitcher.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.ReleaseUpdateInfo
import org.museswitcher.android.data.UpdateCheckCache
import org.museswitcher.android.data.WebDavSync

/** 1.13.2 update push + 1.13.12 rate-limit fallback / 6h cache. */
class UpdateCheckTest {

    private fun info(
        version: String,
        hasUpdate: Boolean,
        checkedAtMs: Long = 1_000L,
    ) = ReleaseUpdateInfo(
        tagName = "v$version",
        version = version,
        releaseNotesZh = "- 要点",
        releaseNotesEn = "- notes",
        htmlUrl = "https://github.com/zgyi9023/musemux/releases/tag/v$version",
        apkDownloadUrl = null,
        apkSha256 = null,
        apkSha256Url = null,
        hasUpdate = hasUpdate,
        checkedAtMs = checkedAtMs,
    )

    @Test
    fun newerReleasePromptsUpdate() {
        val msg = info("1.14.0", hasUpdate = true)
            .statusMessage("1.13.2", isEn = false)
        assertEquals("发现新版本 v1.14.0", msg)
    }

    @Test
    fun equalVersionIsUpToDate() {
        val msg = info("1.13.2", hasUpdate = false)
            .statusMessage("1.13.2", isEn = false)
        assertTrue(msg.contains("已是最新"))
    }

    @Test
    fun localAheadOfPublicNeverPromptsDowngrade() {
        val ahead = info("1.12.1", hasUpdate = false)
        val msg = ahead.statusMessage("1.13.2", isEn = false)
        assertTrue(msg.contains("高于公开最新 v1.12.1"))
        assertTrue(msg.contains("不会降级"))
        assertFalse(ahead.hasUpdate)
        assertTrue(WebDavSync.compareSemver("1.12.1", "1.13.2") < 0)
    }

    @Test
    fun sixHourCacheFreshness() {
        val cached = UpdateCheckCache.Cached(info("1.12.1", false), null)
        assertTrue(UpdateCheckCache.isFresh(cached, 1_000L + 5 * 3600_000L))
        assertFalse(UpdateCheckCache.isFresh(cached, 1_000L + 7 * 3600_000L))
        assertFalse(UpdateCheckCache.isFresh(null, 1_000L))
    }

    @Test
    fun mock403DegradesToRedirectFallback() {
        // Mock: unauthenticated API answers 403 (shared proxy exit
        // exhausted the 60/h/IP quota); releases/latest 302s to tag.
        assertEquals("rate_limited", WebDavSync.classifyUpdateHttpError(403))
        assertEquals("rate_limited", WebDavSync.classifyUpdateHttpError(429))
        assertEquals("http", WebDavSync.classifyUpdateHttpError(500))
        val info = WebDavSync.fallbackAfterApiFailure(
            apiHttpCode = 403,
            location = "https://github.com/zgyi9023/musemux/releases/tag/v1.13.12",
            currentVersion = "1.13.11",
            checkedAtMs = 2_000L,
        )
        assertTrue(info != null)
        info!!
        assertTrue(info.hasUpdate)
        assertTrue(info.viaFallback)
        assertEquals(
            "https://github.com/zgyi9023/musemux/releases/download/v1.13.12/MuseMux-1.13.12.apk",
            info.apkDownloadUrl,
        )
        // No digest via fallback: the .sha256 file must be fetched
        // and verified at download; missing file aborts install.
        assertEquals(null, info.apkSha256)
        assertEquals("${info.apkDownloadUrl}.sha256", info.apkSha256Url)
        assertTrue(info.statusMessage("1.13.11", isEn = false).contains("备用通道"))
    }

    @Test
    fun fallbackEqualVersionIsUpToDate() {
        val info = WebDavSync.fallbackAfterApiFailure(
            apiHttpCode = null,
            location = "https://github.com/zgyi9023/musemux/releases/tag/v1.13.12",
            currentVersion = "1.13.12",
            checkedAtMs = 2_000L,
        )!!
        assertFalse(info.hasUpdate)
        assertTrue(info.statusMessage("1.13.12", isEn = false).contains("已是最新"))
    }

    @Test
    fun redirectTagParsingRejectsForeignOrMalformed() {
        assertEquals(
            "v1.13.12",
            WebDavSync.parseLatestRedirectTag(
                "https://github.com/zgyi9023/musemux/releases/tag/v1.13.12"
            ),
        )
        assertEquals(null, WebDavSync.parseLatestRedirectTag(null))
        assertEquals(null, WebDavSync.parseLatestRedirectTag(""))
        assertEquals(
            null,
            WebDavSync.parseLatestRedirectTag(
                "https://evil.example/zgyi9023/musemux/releases/tag/v9.9.9"
            ),
        )
        assertEquals(
            null,
            WebDavSync.parseLatestRedirectTag(
                "https://github.com/other/repo/releases/tag/v9.9.9"
            ),
        )
        assertEquals(
            null,
            WebDavSync.parseLatestRedirectTag(
                "https://github.com/zgyi9023/musemux/releases/latest"
            ),
        )
        assertEquals(
            null,
            WebDavSync.parseLatestRedirectTag(
                "https://github.com/zgyi9023/musemux/releases/tag/not-a-version"
            ),
        )
    }

    @Test
    fun autoCheckDefaultsOnForFreshInstalls() {
        assertTrue(AppSettings().autoCheckUpdates)
    }
}
