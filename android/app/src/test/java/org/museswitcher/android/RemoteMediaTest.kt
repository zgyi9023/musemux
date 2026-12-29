package org.museswitcher.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.museswitcher.android.data.remote.RemoteGroupFile
import org.museswitcher.android.data.remote.mediaResumeStartChunk
import org.museswitcher.android.data.remote.sanitizeMediaFileName

class RemoteMediaTest {
    @Test
    fun sanitizeStripsTraversalAndControls() {
        assertEquals("video.mp4", sanitizeMediaFileName("../../video.mp4"))
        assertEquals("video.mp4", sanitizeMediaFileName("..\\..\\video.mp4"))
        assertEquals("musemux-file", sanitizeMediaFileName("../"))
        assertEquals("a_b.mp4".replace("_", ""), sanitizeMediaFileName("a:b.mp4").replace(":", ""))
        assertTrue(sanitizeMediaFileName("x".repeat(300)).length <= 120)
    }

    @Test
    fun resumeDiscardsTornTailChunk() {
        val chunk = 192L * 1024
        assertEquals(0, mediaResumeStartChunk(0, chunk, 10))
        assertEquals(0, mediaResumeStartChunk(chunk - 1, chunk, 10))
        assertEquals(3, mediaResumeStartChunk(chunk * 3 + 17, chunk, 10))
        assertEquals(10, mediaResumeStartChunk(chunk * 99, chunk, 10))
        assertEquals(0, mediaResumeStartChunk(100, 0, 10))
    }

    @Test
    fun downloadRefRequiresCompleteReference() {
        val full = RemoteGroupFile(
            kind = "video", name = "v.mp4", fileId = "a1",
            source = "artifact", containerKind = "group",
            containerId = "g1", messageId = "m1", downloadable = true,
        )
        assertTrue(full.hasDownloadRef)
        assertFalse(full.copy(downloadable = false).hasDownloadRef)
        assertFalse(full.copy(fileId = "").hasDownloadRef)
        assertFalse(full.copy(source = "path").hasDownloadRef)
        assertEquals(
            "group|g1|m1|artifact|a1", full.mediaKey,
        )
    }
}
