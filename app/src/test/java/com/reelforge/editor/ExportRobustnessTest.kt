package com.reelforge.editor

import androidx.media3.transformer.ExportException
import com.reelforge.editor.engine.ExportErrors
import com.reelforge.editor.engine.ExportManager
import com.reelforge.editor.engine.StallGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Retry rules, stall detection and the free-space estimate used by video export. */
class ExportRobustnessTest {

    @Test
    fun muxerEncoderAndDecoderFailures_areRetried() {
        listOf(
            ExportException.ERROR_CODE_MUXING_TIMEOUT,
            ExportException.ERROR_CODE_MUXING_FAILED,
            ExportException.ERROR_CODE_ENCODER_INIT_FAILED,
            ExportException.ERROR_CODE_ENCODING_FAILED,
            ExportException.ERROR_CODE_DECODER_INIT_FAILED,
            ExportException.ERROR_CODE_DECODING_FAILED,
            ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED,
        ).forEach { assertTrue("code $it should be retried", ExportErrors.isRetryable(it)) }
    }

    @Test
    fun missingFilesAndUnreadableFormats_areNotRetried() {
        listOf(
            ExportException.ERROR_CODE_IO_FILE_NOT_FOUND,
            ExportException.ERROR_CODE_IO_NO_PERMISSION,
            ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        ).forEach { assertFalse("code $it should not be retried", ExportErrors.isRetryable(it)) }
    }

    @Test
    fun stallGuard_onlyTripsAfterTheLimitWithNoProgress() {
        var now = 0L
        val guard = StallGuard(limitMs = 1_000, clock = { now })
        assertFalse(guard.check(0))
        now = 900; assertFalse("not stuck yet", guard.check(0))
        now = 1_200; assertFalse("progress moved, so the timer restarts", guard.check(1))
        now = 2_100; assertFalse("within the limit of the last change", guard.check(1))
        now = 2_300; assertTrue("no progress for longer than the limit", guard.check(1))
    }

    @Test
    fun stallGuard_countsUnknownProgressAsNoProgress() {
        var now = 0L
        val guard = StallGuard(limitMs = 1_000, clock = { now })
        assertFalse(guard.check(-1))
        now = 1_500
        assertTrue("an export that never reports progress is stuck too", guard.check(-1))
    }

    @Test
    fun stallGuard_slowButMovingExportIsNeverStuck() {
        var now = 0L
        val guard = StallGuard(limitMs = 1_000, clock = { now })
        for (percent in 0..100) {
            now += 900 // one percent just inside the limit each time
            assertFalse("percent $percent", guard.check(percent))
        }
    }

    @Test
    fun bytesNeeded_coversTheFileTwiceWithMargin() {
        val bitrate = 8_000_000
        val oneMinute = ExportManager.bytesNeeded(bitrate, 60_000)
        val fileOnly = (bitrate + 192_000L) * 60 / 8
        assertTrue("needs room for the cache file and the gallery copy", oneMinute >= fileOnly * 2)
        assertTrue("about double the size, not wildly more", oneMinute < fileOnly * 3)
        assertTrue("longer videos need more", ExportManager.bytesNeeded(bitrate, 120_000) > oneMinute)
    }

    @Test
    fun muxerTimeout_isLongerThanMedia3sDefaultButNeverOff() {
        // Off (C.TIME_UNSET) makes exports hang forever on chipsets where the codec gets stuck.
        assertTrue(ExportManager.MUXER_TIMEOUT_MS > 10_000)
        assertTrue(ExportManager.MUXER_TIMEOUT_MS <= 120_000)
    }

    @Test
    fun exportSizes_areOnly480p720pAnd1080pOnEveryPhone() {
        assertTrue(com.reelforge.editor.data.AppSettings.SIDES == listOf(480, 720, 1080))
    }

    @Test
    fun savedLargeExportSize_becomes1080p() {
        val base = com.reelforge.editor.data.AppSettings()
        assertTrue(base.copy(exportSide = 1440).sanitized().exportSide == 1080)
        assertTrue(base.copy(exportSide = 2160).sanitized().exportSide == 1080)
        assertTrue(base.copy(exportSide = 480).sanitized().exportSide == 480)
        assertTrue(base.copy(exportSide = 1080).sanitized().exportSide == 1080)
    }

    private fun video(uri: String = "file:///v.mp4") = com.reelforge.editor.model.Clip(
        uri = uri, type = com.reelforge.editor.model.ClipType.VIDEO, sourceDurationMs = 60_000,
    )

    private fun splitAt(vararg at: Long): com.reelforge.editor.model.Project {
        var p = com.reelforge.editor.model.Project(name = "p", clips = listOf(video()))
        for (t in at) p = com.reelforge.editor.model.ProjectOps.split(p, t) ?: p
        return p
    }

    @Test
    fun mergeContinuousPieces_joinsPlainSplitsBackIntoOne() {
        val p = splitAt(10_000, 20_000, 30_000)
        assertTrue(p.clips.size == 4)
        val merged = ExportManager.mergeContinuousPieces(p)
        assertTrue("one piece, got ${merged.clips.size}", merged.clips.size == 1)
        assertTrue(merged.clips[0].trimStartMs == 0L && merged.clips[0].trimEndMs == 60_000L)
        assertTrue("same length", merged.durationMs == p.durationMs)
    }

    @Test
    fun mergeContinuousPieces_keepsCutsWhereSomethingWasRemovedOrChanged() {
        val p = splitAt(10_000, 20_000, 30_000, 40_000)
        // Piece 2 deleted: 0-10 and 20-30 are no longer back to back.
        val deleted = com.reelforge.editor.model.ProjectOps.delete(p, p.clips[1].id)
        val m1 = ExportManager.mergeContinuousPieces(deleted)
        assertTrue("0-10 | 20-60, got ${m1.clips.map { "${it.trimStartMs}-${it.trimEndMs}" }}", m1.clips.size == 2)
        assertTrue(m1.durationMs == deleted.durationMs)
        // A piece with a different volume stays separate.
        val louder = p.copy(clips = p.clips.mapIndexed { i, c -> if (i == 2) c.copy(volume = 1.5f) else c })
        assertTrue(ExportManager.mergeContinuousPieces(louder).clips.size == 3)
        // A fade between two pieces stays a cut.
        val faded = p.copy(clips = p.clips.mapIndexed { i, c -> if (i == 0) c.copy(fadeOutMs = 500) else c })
        assertTrue(ExportManager.mergeContinuousPieces(faded).clips.size == 2)
        // Pieces of two different videos never merge.
        val two = com.reelforge.editor.model.Project(
            name = "two", clips = listOf(video("file:///a.mp4").copy(trimEndMs = 10_000), video("file:///b.mp4").copy(trimStartMs = 10_000)),
        )
        assertTrue(ExportManager.mergeContinuousPieces(two).clips.size == 2)
    }
}
