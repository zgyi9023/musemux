package org.museswitcher.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.ReleaseUpdateInfo
import org.museswitcher.android.data.UpdateCheckCache
import org.museswitcher.android.data.WebDavSync

/** 1.13.2 update push: status wording + daily-cache freshness. */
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
    fun dailyCacheFreshness() {
        val cached = UpdateCheckCache.Cached(info("1.12.1", false), null)
        assertTrue(UpdateCheckCache.isFresh(cached, 1_000L + 23 * 3600_000L))
        assertFalse(UpdateCheckCache.isFresh(cached, 1_000L + 25 * 3600_000L))
        assertFalse(UpdateCheckCache.isFresh(null, 1_000L))
    }

    @Test
    fun autoCheckDefaultsOnForFreshInstalls() {
        assertTrue(AppSettings().autoCheckUpdates)
    }
}
