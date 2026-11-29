package com.reelforge.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.reelforge.editor.data.AssetCatalog
import com.reelforge.editor.data.AssetDownloader
import com.reelforge.editor.data.ProjectRepository
import com.reelforge.editor.engine.EffectFactory
import com.reelforge.editor.engine.ExportManager
import com.reelforge.editor.model.AspectRatio
import com.reelforge.editor.model.ProjectOps
import com.reelforge.editor.model.AudioClip
import com.reelforge.editor.model.AudioFx
import com.reelforge.editor.model.Keyframe
import com.reelforge.editor.model.Background
import com.reelforge.editor.model.Clip
import com.reelforge.editor.model.ClipType
import com.reelforge.editor.model.FilterPreset
import com.reelforge.editor.model.ImageLayer
import com.reelforge.editor.model.MusicTrack
import com.reelforge.editor.model.OverlayAnim
import com.reelforge.editor.model.Project
import com.reelforge.editor.model.TextFont
import com.reelforge.editor.model.TextItem
import com.reelforge.editor.model.TransitionStyle
import com.reelforge.editor.model.VideoLayer
import com.reelforge.editor.util.MediaUtils
import com.reelforge.editor.util.SpeechMaker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Runs real exports on a device or emulator and checks the files that come out.
 * Test media is generated on the device, so no sample files are needed.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class ExportDeviceTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private class Outcome(val file: File?, val error: Exception?, val millis: Long)

    private class Info(val durationMs: Long, val width: Int, val height: Int, val hasAudio: Boolean)

    private fun log(message: String) {
        Log.i("ReelForgeTest", message)
    }

    /** A generated photo: coloured background with a few shapes so filters have something to change. */
    private fun photo(name: String, width: Int, height: Int, color: Int): Uri {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(color)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.WHITE
        canvas.drawCircle(width * 0.3f, height * 0.4f, height * 0.2f, paint)
        paint.color = Color.BLACK
        canvas.drawRect(width * 0.55f, height * 0.5f, width * 0.9f, height * 0.9f, paint)
        val file = File(context.cacheDir, "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return Uri.fromFile(file)
    }

    private fun imageClip(uri: Uri, durationMs: Long) = Clip(
        uri = uri.toString(), type = ClipType.IMAGE, sourceDurationMs = durationMs, hasAudio = false,
    )

    /**
     * Exports the way the app does: a project with video layers gets up to three attempts,
     * because Media3 occasionally fails to start such an export. Every retry is logged.
     */
    private fun export(project: Project, shortSide: Int = 360, timeoutSec: Long = 240): Outcome {
        val attempts = if (project.videoLayers.isNotEmpty()) 3 else 1
        var outcome = exportOnce(project, shortSide, timeoutSec)
        var attempt = 1
        while (outcome.error != null && attempt < attempts) {
            Log.w("ReelForgeTest", "LAYERED RETRY after attempt $attempt of ${project.name}: ${outcome.error}".take(300))
            Thread.sleep(500)
            attempt++
            outcome = exportOnce(project, shortSide, timeoutSec)
        }
        return outcome
    }

    private fun exportOnce(
        project: Project,
        shortSide: Int,
        timeoutSec: Long,
        softwareDecoding: Boolean = false,
    ): Outcome {
        val output = File(context.cacheDir, "out_${System.nanoTime()}.mp4")
        val latch = CountDownLatch(1)
        var error: Exception? = null
        var transformer: Transformer? = null
        val started = SystemClock.elapsedRealtime()
        val composition = ExportManager.buildComposition(context, project, shortSide)
        val (width, height) = ExportManager.outputSize(project.aspect, shortSide)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val listener = object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    latch.countDown()
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    error = exportException
                    latch.countDown()
                }
            }
            val t = ExportManager.createTransformer(
                context, listener, ExportManager.bitrate(width, height, 1), softwareDecoding = softwareDecoding,
            )
            transformer = t
            t.start(composition, output.absolutePath)
        }
        val finished = latch.await(timeoutSec, TimeUnit.SECONDS)
        val took = SystemClock.elapsedRealtime() - started
        if (!finished) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { transformer?.cancel() }
            return Outcome(null, IllegalStateException("export did not finish in $timeoutSec s"), took)
        }
        return if (error != null) Outcome(null, error, took) else Outcome(output, null, took)
    }

    private fun exportOk(project: Project, shortSide: Int = 360): Outcome {
        val outcome = export(project, shortSide)
        if (outcome.error != null) {
            Log.e("ReelForgeTest", "export failed", outcome.error)
            fail("export failed: ${outcome.error}")
        }
        assertTrue("output file is empty", outcome.file!!.length() > 1_000)
        return outcome
    }

    private fun inspect(file: File): Info {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.absolutePath)
            // Portrait videos are stored sideways with a rotation flag, which players apply.
            val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val storedWidth = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt()
            val storedHeight = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt()
            val sideways = rotation == 90 || rotation == 270
            return Info(
                durationMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong(),
                width = if (sideways) storedHeight else storedWidth,
                height = if (sideways) storedWidth else storedHeight,
                hasAudio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes",
            )
        } finally {
            r.release()
        }
    }

    private fun assertNear(label: String, expected: Long, actual: Long, tolerance: Long) {
        assertTrue("$label: expected about $expected ms but was $actual ms", abs(expected - actual) <= tolerance)
    }

    /** A short real video (with a silent audio track) made by exporting photos. */
    private fun baseVideo(durationMs: Long): File {
        val half = durationMs / 2
        val project = Project(
            name = "base",
            aspect = AspectRatio.LANDSCAPE,
            clips = listOf(
                imageClip(photo("base_a", 640, 360, Color.rgb(200, 60, 60)), half),
                imageClip(photo("base_b", 640, 360, Color.rgb(60, 90, 200)), durationMs - half),
            ),
        )
        return exportOk(project).file!!
    }

    /**
     * A [durationMs] video with a keyframe only every [keyframeEverySec] seconds, like videos
     * that went through WhatsApp. Cutting such a video anywhere but at a keyframe means decoding
     * from the keyframe before the cut.
     */
    private fun longGopVideo(durationMs: Long, keyframeEverySec: Float): File {
        val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.CYAN, Color.MAGENTA, Color.GRAY)
        val pieceMs = 5_000L
        val clips = (0 until (durationMs / pieceMs).toInt()).map { i ->
            imageClip(photo("gop_$i", 640, 360, colors[i % colors.size]), pieceMs)
        }
        val project = Project(name = "gop", aspect = AspectRatio.LANDSCAPE, clips = clips)
        val output = File(context.cacheDir, "gop_${System.nanoTime()}.mp4")
        val latch = CountDownLatch(1)
        var error: Exception? = null
        val composition = ExportManager.buildComposition(context, project, 360)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val t = ExportManager.transformerBuilder(context)
                .setVideoMimeType(androidx.media3.common.MimeTypes.VIDEO_H264)
                .setEncoderFactory(
                    androidx.media3.transformer.DefaultEncoderFactory.Builder(context)
                        .setRequestedVideoEncoderSettings(
                            androidx.media3.transformer.VideoEncoderSettings.Builder()
                                .setiFrameIntervalSeconds(keyframeEverySec)
                                .build(),
                        )
                        .build(),
                )
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) = latch.countDown()
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        error = exportException
                        latch.countDown()
                    }
                })
                .build()
            t.start(composition, output.absolutePath)
        }
        assertTrue("long-GOP source not made in time", latch.await(300, TimeUnit.SECONDS))
        assertNull("long-GOP source failed: $error", error)
        return output
    }

    private fun videoClip(file: File): Clip {
        val info = MediaUtils.probe(context, Uri.fromFile(file))
        assertNotNull("generated video could not be read", info)
        assertEquals(ClipType.VIDEO, info!!.type)
        return Clip(
            uri = Uri.fromFile(file).toString(),
            type = ClipType.VIDEO,
            sourceDurationMs = info.durationMs,
            hasAudio = info.hasAudio,
        )
    }

    // ------------------------------------------------------------- positive cases

    @Test
    fun photos_exportWithExpectedSizeDurationAndAudioTrack() {
        val project = Project(
            name = "photos",
            aspect = AspectRatio.PORTRAIT,
            clips = listOf(
                imageClip(photo("p1", 400, 300, Color.rgb(30, 160, 90)), 1_000),
                imageClip(photo("p2", 300, 500, Color.rgb(220, 180, 40)), 1_000),
            ),
        )
        val info = inspect(exportOk(project).file!!)
        assertEquals(ExportManager.outputSize(AspectRatio.PORTRAIT, 360), info.width to info.height)
        assertNear("duration", 2_000, info.durationMs, 500)
        assertTrue("exports should always carry an audio track", info.hasAudio)
    }

    @Test
    fun everyAspectRatio_exportsAtTheRightSize() {
        val uri = photo("aspect", 500, 500, Color.rgb(120, 60, 160))
        for (aspect in AspectRatio.entries) {
            val project = Project(name = "aspect", aspect = aspect, clips = listOf(imageClip(uri, 600)))
            val info = inspect(exportOk(project, shortSide = 240).file!!)
            assertEquals("$aspect", ExportManager.outputSize(aspect, 240), info.width to info.height)
        }
    }

    @Test
    fun everyFilterAndAdjustment_exports() {
        val uri = photo("filters", 640, 360, Color.rgb(90, 140, 200))
        val clips = FilterPreset.entries.mapIndexed { i, filter ->
            imageClip(uri, 400).copy(
                filter = filter,
                brightness = if (i % 2 == 0) 0.15f else -0.15f,
                contrast = if (i % 3 == 0) 0.3f else -0.2f,
                saturation = if (i % 2 == 0) 40f else -40f,
            )
        }
        val info = inspect(exportOk(Project(name = "filters", clips = clips)).file!!)
        assertNear("duration", 400L * clips.size, info.durationMs, 700)
    }

    @Test
    fun geometryFadesTransitionsAndBackdrops_export() {
        val wide = photo("geo_wide", 640, 360, Color.rgb(40, 150, 150))
        val tall = photo("geo_tall", 300, 600, Color.rgb(180, 80, 120))
        val clips = listOf(
            imageClip(tall, 800).copy(
                rotation = 90, flipH = true, zoom = 1.6f, opacity = 0.8f,
                fadeInMs = 200, fadeOutMs = 200, transition = TransitionStyle.ZOOM,
            ),
            imageClip(wide, 800).copy(
                fadeInMs = 250, fadeOutMs = 250, transition = TransitionStyle.SLIDE, fill = true,
            ),
            imageClip(tall, 800).copy(rotation = 270, fadeInMs = 300, transition = TransitionStyle.FADE),
        )
        for (background in Background.entries) {
            val project = Project(
                name = "geometry",
                aspect = AspectRatio.SQUARE,
                clips = clips,
                background = background,
                backgroundColor = Color.rgb(250, 200, 40),
            )
            val info = inspect(exportOk(project).file!!)
            assertEquals("$background", 360 to 360, info.width to info.height)
            assertNear("$background duration", 2_400, info.durationMs, 600)
        }
    }

    @Test
    fun textStickersAndImageLayers_export() {
        val uri = photo("overlay_bg", 640, 360, Color.rgb(50, 50, 90))
        val logo = photo("overlay_logo", 200, 200, Color.rgb(240, 240, 240))
        val texts = TextFont.entries.mapIndexed { i, font ->
            TextItem(
                text = "Font ${font.label}", font = font, size = 0.06f,
                x = -0.8f + (i % 4) * 0.5f, y = 0.8f - (i / 4) * 0.4f,
                startMs = i * 100L, endMs = 1_500L + i * 100L,
                bold = i % 2 == 0, italic = i % 3 == 0, outline = i % 2 == 1, background = i % 4 == 0,
                animIn = OverlayAnim.entries[i % OverlayAnim.entries.size],
                animOut = OverlayAnim.entries[(i + 3) % OverlayAnim.entries.size],
                opacity = 0.9f, rotation = i * 10f, moving = i % 5 == 0, x2 = 0.5f, y2 = -0.5f,
            )
        } + TextItem(text = "😀🔥", size = 0.2f, startMs = 0, endMs = 3_000) +
            TextItem(text = "Two\nlines", startMs = 2_000, endMs = 3_000, x = 1f, y = -1f)
        val layers = listOf(
            ImageLayer(
                uri = logo.toString(), scale = 0.3f, x = 0.9f, y = 0.9f, opacity = 0.7f, rotation = 25f,
                startMs = 300, endMs = 2_700, animIn = OverlayAnim.POP, animOut = OverlayAnim.FADE,
                moving = true, x2 = -0.9f, y2 = -0.9f,
            ),
            ImageLayer(uri = logo.toString(), scale = 1f, startMs = 0, endMs = 3_000, opacity = 0.2f),
        )
        val project = Project(
            name = "overlays",
            clips = listOf(imageClip(uri, 1_500), imageClip(uri, 1_500)),
            texts = texts,
            layers = layers,
        )
        val info = inspect(exportOk(project).file!!)
        assertNear("duration", 3_000, info.durationMs, 600)
    }

    /**
     * A long, heavy export like the one that failed for a user with ERROR_CODE_MUXING_TIMEOUT:
     * real video mixed with photos, many text overlays across the whole video, looping music
     * and a voice-over. The audio is cheap to make and runs ahead of the slow video, which is
     * what used to trip Media3's 10-second muxer timeout.
     */
    @Test
    fun longHeavyExport_finishesWithoutMuxerTimeout() {
        val video = videoClip(baseVideo(10_000))
        val photo = photo("long_bg", 1280, 720, Color.rgb(40, 70, 110))
        val clips = (0 until 9).map { i -> if (i % 3 == 2) imageClip(photo, 10_000) else video.copy(id = "long_v$i") }
        val totalMs = 90_000L
        val texts = (0 until 45).map { i ->
            TextItem(
                text = "Line $i", size = 0.07f, x = -0.8f + (i % 5) * 0.4f, y = 0.7f - (i % 4) * 0.45f,
                startMs = i * 2_000L, endMs = i * 2_000L + 6_000L,
                outline = true, animIn = OverlayAnim.FADE, animOut = OverlayAnim.FADE,
                moving = i % 3 == 0, x2 = 0.6f, y2 = -0.6f,
            )
        }
        val sound = Uri.fromFile(baseVideo(4_000)).toString()
        val project = Project(
            name = "long_heavy",
            clips = clips,
            texts = texts,
            music = MusicTrack(sound, "loop", 4_000, volume = 0.6f, loop = true),
            audio = listOf(AudioClip(uri = sound, title = "voice", startMs = 30_000, durationMs = 4_000)),
        )
        val outcome = export(project, shortSide = 540, timeoutSec = 1_200)
        val error = outcome.error
        if (error is ExportException) {
            fail("export failed with ${error.errorCodeName}: ${error.message}")
        }
        if (error != null) fail("export failed: $error")
        log("PERF long heavy export of ${totalMs / 1000} s took ${outcome.millis} ms")
        val info = inspect(outcome.file!!)
        assertNear("duration", totalMs, info.durationMs, 1_500)
        assertTrue("has sound", info.hasAudio)
    }

    /**
     * Photos bigger than 4096 pixels are swapped for a smaller copy before export. Full-size
     * 50-200 MP photos made exports stall on some phones.
     */
    @Test
    fun hugePhoto_isShrunkAndExports() {
        val big = photo("huge_photo", 5200, 3000, Color.rgb(90, 40, 60))
        assertEquals(5200, MediaUtils.imageLongSide(context, big))
        val copy = MediaUtils.playableCopy(context, big)
        assertTrue("a copy was made", copy != null)
        val copySide = MediaUtils.imageLongSide(context, Uri.fromFile(copy!!))
        assertTrue("copy is at most ${ExportManager.MAX_PHOTO_SIDE} px, was $copySide", copySide in 1..ExportManager.MAX_PHOTO_SIDE)

        val project = Project(name = "huge_photo", clips = listOf(imageClip(big, 3_000), imageClip(big, 2_000)))
        val outcome = export(project, shortSide = 720)
        assertNull("export failed: ${outcome.error}", outcome.error)
        assertNear("duration", 5_000, inspect(outcome.file!!).durationMs, 500)
    }

    @Test
    fun fortyOverlaysOnOneClip_export() {
        val uri = photo("many_overlays", 640, 360, Color.rgb(30, 30, 30))
        val texts = (0 until 40).map { i ->
            TextItem(
                text = "#$i", size = 0.05f, x = -0.9f + (i % 8) * 0.25f, y = 0.8f - (i / 8) * 0.35f,
                startMs = 0, endMs = 1_000,
            )
        }
        val project = Project(name = "many", clips = listOf(imageClip(uri, 1_000)), texts = texts)
        assertNear("duration", 1_000, inspect(exportOk(project).file!!).durationMs, 500)
    }

    @Test
    fun videoClip_trimSpeedPitchVolumeAndFade_export() {
        val source = videoClip(baseVideo(3_000))
        assertTrue("generated video should have an audio track", source.hasAudio)
        assertNear("source duration", 3_000, source.sourceDurationMs, 500)
        val edited = source.copy(
            trimStartMs = 500, trimEndMs = 2_500, speed = 2f, pitch = 1.25f, volume = 0.5f,
            fadeInMs = 200, fadeOutMs = 200, filter = FilterPreset.SEPIA,
        )
        assertEquals(1_000, edited.durationMs)
        val untouched = source.copy(muted = true)
        val slow = source.copy(trimStartMs = 0, trimEndMs = 1_000, speed = 0.5f, pitch = 0.7f, volume = 1.8f)
        val project = Project(name = "video", clips = listOf(edited, untouched, slow))
        val expected = project.durationMs
        val info = inspect(exportOk(project).file!!)
        assertNear("duration", expected, info.durationMs, 900)
        assertTrue(info.hasAudio)
    }

    @Test
    fun musicVoiceOverAndSoundClips_export() {
        val longAudio = baseVideo(3_000)
        val shortAudio = baseVideo(1_000)
        val uri = photo("audio_bg", 640, 360, Color.rgb(20, 120, 60))
        val base = Project(name = "audio", clips = listOf(imageClip(uri, 1_500), imageClip(uri, 1_500)))

        // Looping music that is shorter than the video, plus two sound clips after a silent gap.
        val looped = base.copy(
            music = MusicTrack(Uri.fromFile(shortAudio).toString(), "short", 1_000, volume = 0.5f, loop = true),
            audio = listOf(
                AudioClip(uri = Uri.fromFile(longAudio).toString(), title = "voice", startMs = 800, durationMs = 3_000, volume = 1.2f),
                AudioClip(uri = Uri.fromFile(shortAudio).toString(), title = "ding", startMs = 0, durationMs = 1_000),
            ),
        )
        val loopedInfo = inspect(exportOk(looped).file!!)
        assertNear("looped music must not lengthen the video", 3_000, loopedInfo.durationMs, 700)
        assertTrue(loopedInfo.hasAudio)

        // Music longer than the video is cut to the video length.
        val long = base.copy(
            clips = listOf(imageClip(uri, 1_200)),
            music = MusicTrack(Uri.fromFile(longAudio).toString(), "long", 3_000, loop = false),
        )
        assertNear("long music must not lengthen the video", 1_200, inspect(exportOk(long).file!!).durationMs, 600)

        // A sound clip that starts after the video ends is ignored.
        val late = base.copy(
            audio = listOf(AudioClip(uri = Uri.fromFile(shortAudio).toString(), title = "late", startMs = 9_000, durationMs = 1_000)),
        )
        assertNear("late clip must be ignored", 3_000, inspect(exportOk(late).file!!).durationMs, 700)
    }

    @Test
    fun freezeFrame_savesAReadablePicture() {
        val video = baseVideo(2_000)
        val frame = MediaUtils.saveFrame(context, Uri.fromFile(video), 500)
        assertNotNull("no frame captured", frame)
        val decoded = MediaUtils.decodeImage(context, Uri.fromFile(frame!!), 512)
        assertNotNull("captured frame is not a readable image", decoded)
        assertTrue(decoded!!.width > 0 && decoded.height > 0)
        // The still can go straight back on the timeline.
        val project = Project(name = "freeze", clips = listOf(videoClip(video), imageClip(Uri.fromFile(frame), 1_000)))
        assertNear("duration", project.durationMs, inspect(exportOk(project).file!!).durationMs, 700)
    }

    @Test
    fun silenceFile_isAValidWav() {
        val file = MediaUtils.silenceFile(context, 2_000)
        assertEquals(44L + 44_100L * 2 * 2, file.length())
        assertNear("silence duration", 2_000, MediaUtils.audioDurationMs(context, Uri.fromFile(file)), 150)
        assertEquals("second call reuses the file", file, MediaUtils.silenceFile(context, 2_000))
    }

    @Test
    fun projects_saveListAndDeleteOnDevice() {
        val repo = ProjectRepository(context)
        val project = Project(
            name = "Stored",
            clips = listOf(imageClip(Uri.parse("file:///x.png"), 1_000)),
            texts = listOf(TextItem(text = "Hello")),
        )
        repo.save(project)
        assertEquals(project, repo.list().first { it.id == project.id })
        repo.delete(project.id)
        assertTrue(repo.list().none { it.id == project.id })
        repo.delete("does-not-exist") // must not throw
    }

    // ----------------------------------------------------------------- video layers

    /** A plain single-colour picture, optionally with a white block in the middle. */
    private fun solid(name: String, color: Int, whiteCentre: Boolean = false): Uri {
        val bitmap = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(color)
        if (whiteCentre) {
            canvas.drawRect(224f, 126f, 416f, 234f, Paint().apply { this.color = Color.WHITE })
        }
        val file = File(context.cacheDir, "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return Uri.fromFile(file)
    }

    private fun solidVideo(name: String, color: Int, ms: Long, whiteCentre: Boolean = false): File =
        exportOk(Project(name = name, clips = listOf(imageClip(solid(name, color, whiteCentre), ms)))).file!!

    private fun layerOf(file: File): VideoLayer {
        val uri = Uri.fromFile(file)
        val info = MediaUtils.probe(context, uri)!!
        return VideoLayer(
            uri = uri.toString(),
            sourceDurationMs = info.durationMs,
            aspect = MediaUtils.videoAspect(context, uri)!!,
            hasAudio = info.hasAudio,
        )
    }

    /** The colour of the exported picture at a moment and place (x, y as fractions of the frame). */
    private fun pixel(file: File, timeMs: Long, x: Float, y: Float): Int {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.absolutePath)
            val frame = r.getFrameAtTime(timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST)!!
            return frame.getPixel((frame.width * x).toInt(), (frame.height * y).toInt())
        } finally {
            r.release()
        }
    }

    private fun assertColour(label: String, expected: Int, actual: Int, tolerance: Int = 70) {
        val off = maxOf(
            abs(Color.red(expected) - Color.red(actual)),
            abs(Color.green(expected) - Color.green(actual)),
            abs(Color.blue(expected) - Color.blue(actual)),
        )
        assertTrue(
            "$label: expected about #%06X but the picture shows #%06X".format(
                expected and 0xFFFFFF, actual and 0xFFFFFF
            ),
            off <= tolerance,
        )
    }

    private val red = Color.rgb(210, 40, 40)
    private val blue = Color.rgb(40, 60, 210)
    private val green = Color.rgb(0, 255, 0)

    @Test
    fun videoLayer_showsAtItsPlaceAndOnlyDuringItsTime() {
        val layer = layerOf(solidVideo("pip_blue", blue, 2_000)).copy(
            startMs = 500, trimStartMs = 0, trimEndMs = 1_000, scale = 0.5f, x = 1f, y = 1f,
        )
        val project = Project(
            name = "pip",
            clips = listOf(imageClip(solid("pip_red", red), 2_000)),
            videoLayers = listOf(layer),
        )
        val file = exportOk(project).file!!
        val info = inspect(file)
        assertEquals(640 to 360, info.width to info.height)
        assertNear("a layer must not change the video length", 2_000, info.durationMs, 500)

        // While the layer plays: blue in the top-right quarter, the main picture elsewhere.
        assertColour("layer, top right at 1.0 s", blue, pixel(file, 1_000, 0.85f, 0.15f))
        assertColour("main picture, bottom left at 1.0 s", red, pixel(file, 1_000, 0.15f, 0.85f))
        assertColour("main picture, top left at 1.0 s", red, pixel(file, 1_000, 0.15f, 0.15f))
        // Before and after the layer: the main picture everywhere.
        assertColour("before the layer starts", red, pixel(file, 150, 0.85f, 0.15f))
        assertColour("after the layer ends", red, pixel(file, 1_850, 0.85f, 0.15f))
    }

    @Test
    fun laterVideoLayer_isDrawnOverEarlierOne() {
        val lower = layerOf(solidVideo("stack_blue", blue, 1_500)).copy(startMs = 0, scale = 0.6f, x = 0f, y = 0f)
        val upper = layerOf(solidVideo("stack_green", green, 1_500)).copy(startMs = 0, scale = 0.3f, x = 0f, y = 0f)
        val project = Project(
            name = "stack",
            clips = listOf(imageClip(solid("stack_red", red), 1_500)),
            videoLayers = listOf(lower, upper),
        )
        val file = exportOk(project).file!!
        assertColour("top layer in the middle", green, pixel(file, 700, 0.5f, 0.5f), tolerance = 90)
        assertColour("lower layer around it", blue, pixel(file, 700, 0.5f, 0.27f))
        assertColour("main picture at the edge", red, pixel(file, 700, 0.05f, 0.5f))
    }

    @Test
    fun keyframedImageLayer_movesAcrossTheFrame() {
        // A small blue square glides from the left edge (0 s) to the right edge (2 s).
        val square = ImageLayer(
            uri = solid("key_square", blue).toString(), scale = 0.3f, startMs = 0, endMs = 2_000,
            keyframes = listOf(Keyframe(0, -1f, 0f), Keyframe(2_000, 1f, 0f)),
        )
        val project = Project(
            name = "keyframes",
            clips = listOf(imageClip(solid("key_base", red), 2_000)),
            layers = listOf(square),
        )
        val file = exportOk(project).file!!
        assertColour("starts on the left", blue, pixel(file, 100, 0.08f, 0.5f))
        assertColour("right side is empty at the start", red, pixel(file, 100, 0.92f, 0.5f))
        assertColour("passes the middle half way", blue, pixel(file, 1_000, 0.5f, 0.5f))
        assertColour("ends on the right", blue, pixel(file, 1_900, 0.92f, 0.5f))
        assertColour("left side is empty at the end", red, pixel(file, 1_900, 0.08f, 0.5f))
    }

    @Test
    fun keyframedVideoLayer_movesAndFadesOut() {
        val layer = layerOf(solidVideo("keyv_blue", blue, 2_000)).copy(
            startMs = 0, scale = 0.3f,
            keyframes = listOf(
                Keyframe(0, -1f, 1f, opacity = 1f),      // top left
                Keyframe(1_000, 1f, -1f, opacity = 1f),  // bottom right
                Keyframe(1_900, 1f, -1f, opacity = 0f),  // faded away
            ),
        )
        val project = Project(
            name = "keyframes-video",
            clips = listOf(imageClip(solid("keyv_base", red), 2_000)),
            videoLayers = listOf(layer),
        )
        val file = exportOk(project).file!!
        assertColour("starts top left", blue, pixel(file, 100, 0.08f, 0.12f))
        assertColour("bottom right is empty at the start", red, pixel(file, 100, 0.92f, 0.88f))
        assertColour("reaches bottom right", blue, pixel(file, 1_050, 0.92f, 0.88f))
        assertColour("top left is empty by then", red, pixel(file, 1_050, 0.08f, 0.12f))
        assertColour("has faded out at the end", red, pixel(file, 1_950, 0.92f, 0.88f), tolerance = 90)
    }

    @Test
    fun animatedButtons_drawMovingFramesAndExport() {
        for (kind in com.reelforge.editor.engine.AnimatedButton.entries) {
            // Positive: the picture changes over time (it really moves).
            val early = com.reelforge.editor.engine.AnimatedButtons.render(kind, 200, kind.defaultMs, 120)
            val later = com.reelforge.editor.engine.AnimatedButtons.render(kind, 1_400, kind.defaultMs, 120)
            assertTrue("${kind.name} does not move", !early.sameAs(later))
            // Negative: odd times and sizes still draw.
            com.reelforge.editor.engine.AnimatedButtons.render(kind, -500, 0, 2)
            com.reelforge.editor.engine.AnimatedButtons.render(kind, 999_999, kind.defaultMs, 600)
        }
        val source = videoClip(baseVideo(3_000))
        val still = File(context.cacheDir, "animated_still.png").apply {
            outputStream().use {
                com.reelforge.editor.engine.AnimatedButtons.still(com.reelforge.editor.engine.AnimatedButton.SUBSCRIBE)
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        val layers = com.reelforge.editor.engine.AnimatedButton.entries.mapIndexed { i, kind ->
            com.reelforge.editor.model.ImageLayer(
                uri = Uri.fromFile(still).toString(), startMs = i * 300L, endMs = i * 300L + 2_500,
                scale = 0.16f, y = -0.6f + i * 0.3f, button = kind.name,
            )
        }
        val info = inspect(exportOk(Project(name = "animated", clips = listOf(source), layers = layers)).file!!)
        assertNear("duration", source.durationMs, info.durationMs, 500)
    }

    @Test
    fun sceneEffects_drawMovingFramesAndExport() {
        val effects = com.reelforge.editor.engine.SceneEffect.entries
        for (e in effects) {
            val early = com.reelforge.editor.engine.MovingArt.render(e, 900, e.defaultMs, 160, 9f / 16f)
            val later = com.reelforge.editor.engine.MovingArt.render(e, 2_300, e.defaultMs, 160, 9f / 16f)
            assertTrue("${e.name} draws nothing", (0 until early.width step 3).any { x ->
                (0 until early.height step 3).any { y -> (early.getPixel(x, y) ushr 24) != 0 }
            })
            assertTrue("${e.name} does not move", !early.sameAs(later))
            // Faded out completely once it is over; odd sizes and times still draw.
            val after = com.reelforge.editor.engine.MovingArt.render(e, e.defaultMs, e.defaultMs, 40, 16f / 9f)
            assertTrue("${e.name} still shows at its end", (0 until after.width).all { x ->
                (0 until after.height).all { y -> (after.getPixel(x, y) ushr 24) == 0 }
            })
            com.reelforge.editor.engine.MovingArt.render(e, -500, 0, 2, 0.01f)
            com.reelforge.editor.engine.MovingArt.render(e, 999_999, 1_000, 400, 30f)
        }
        val source = videoClip(baseVideo(3_000))
        val still = File(context.cacheDir, "scene_still.png").apply {
            outputStream().use {
                com.reelforge.editor.engine.MovingArt.render(effects.first(), 1_500, 5_000, 200, 9f / 16f)
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        val layers = effects.take(3).mapIndexed { i, e ->
            com.reelforge.editor.model.ImageLayer(
                uri = Uri.fromFile(still).toString(), startMs = i * 600L, endMs = i * 600L + 1_800,
                scale = 1f, button = e.name,
            )
        }
        val info = inspect(exportOk(Project(name = "scene", clips = listOf(source), layers = layers)).file!!)
        assertNear("duration", source.durationMs, info.durationMs, 500)
    }

    @Test
    fun superResolution_makesPhotosFourTimesBigger() {
        val sr = com.reelforge.editor.engine.SuperResolution
        assertTrue(sr.isBundled(context))
        com.reelforge.editor.engine.SuperResolution.Upscaler(context).use { up ->
            // A small picture with a sharp edge: left half red, right half blue.
            val small = android.graphics.Bitmap.createBitmap(150, 90, android.graphics.Bitmap.Config.ARGB_8888)
            for (y in 0 until 90) for (x in 0 until 150) small.setPixel(x, y, if (x < 75) red else blue)
            var last = 0f
            val big = up.upscale(small, { last = it })
            assertEquals(600, big.width)
            assertEquals(360, big.height)
            assertEquals(1f, last, 1e-6f)
            assertColour("left stays red", red, big.getPixel(100, 180), tolerance = 40)
            assertColour("right stays blue", blue, big.getPixel(500, 180), tolerance = 40)
            // Tiny and see-through pictures work too, and see-through stays see-through.
            val tiny = android.graphics.Bitmap.createBitmap(10, 6, android.graphics.Bitmap.Config.ARGB_8888)
            tiny.eraseColor(0x00000000)
            val tinyBig = up.upscale(tiny)
            assertEquals(40, tinyBig.width)
            assertEquals(0, tinyBig.getPixel(20, 12) ushr 24)
            // Stopping works.
            var threw = false
            try { up.upscale(small, stop = { true }) } catch (e: kotlinx.coroutines.CancellationException) { threw = true }
            assertTrue(threw)
        }
    }

    @Test
    fun extractSound_writesTheClipsSoundAndExportsWithIt() {
        val source = videoClip(baseVideo(2_000))
        val out = File(context.cacheDir, "extract_${System.nanoTime()}.m4a")
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                kotlinx.coroutines.withTimeout(120_000) {
                    com.reelforge.editor.engine.SoundExtractor.extract(
                        context, Uri.parse(source.uri), 200, 1_800, 2f, 1.25f, out,
                    ) { }
                }
            }
        }
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(out.absolutePath)
            assertEquals("yes", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
            // 1.6 s of sound at double speed lasts about 0.8 s.
            assertNear("extracted length", 800, r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong(), 250)
        } finally {
            r.release()
        }
        // The muted clip plus its extracted sound (lowered under a voice-over) still exports.
        val project = Project(
            name = "extracted",
            clips = listOf(source.copy(muted = true)),
            duckLevel = 0.3f,
            audio = listOf(
                AudioClip(uri = Uri.fromFile(out).toString(), title = "Sound: a", startMs = 0, durationMs = 800, duck = true),
                AudioClip(uri = Uri.fromFile(out).toString(), title = "Voice 1", startMs = 300, durationMs = 400, voice = true),
            ),
        )
        val info = inspect(exportOk(project).file!!)
        assertTrue(info.hasAudio)
        assertNear("duration", source.durationMs, info.durationMs, 500)
    }

    @Test
    fun everySoundEffect_exportsOnClipsAndSounds() {
        val source = videoClip(baseVideo(1_200))
        val clips = AudioFx.entries.map { source.copy(audioFx = it, trimEndMs = 600) }
        val project = Project(
            name = "fx",
            clips = clips,
            audio = listOf(
                AudioClip(
                    uri = source.uri, title = "fx", startMs = 300, durationMs = 1_000,
                    audioFx = AudioFx.ECHO, fadeOutMs = 300,
                ),
            ),
        )
        val info = inspect(exportOk(project).file!!)
        assertNear("duration", 600L * clips.size, info.durationMs, 900)
        assertTrue(info.hasAudio)

        // The same clips in a layered export take the separate audio-track path.
        val layered = project.copy(
            clips = clips.take(3),
            videoLayers = listOf(layerOf(File(Uri.parse(source.uri).path!!)).copy(scale = 0.3f)),
        )
        assertNear("layered duration", 1_800, inspect(exportOk(layered).file!!).durationMs, 700)
    }

    @Test
    fun textToSpeech_makesAPlayableSoundWhenTheDeviceHasAVoice() {
        val file = File(context.cacheDir, "speech_test.wav")
        file.delete()
        val latch = CountDownLatch(1)
        var ok = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            SpeechMaker.speak(context, "Hello from Reel Forge", file) { result ->
                ok = result
                latch.countDown()
            }
        }
        assertTrue("speech neither finished nor failed", latch.await(45, TimeUnit.SECONDS))
        if (!ok) {
            log("SKIP text to speech: this device has no speech voice installed")
            return
        }
        val duration = MediaUtils.audioDurationMs(context, Uri.fromFile(file))
        log("SPEECH ok: ${file.length() / 1024} KB, $duration ms")
        assertTrue("speech file has no length", duration > 200)
        // The spoken clip exports like any other sound.
        val project = Project(
            name = "speech",
            clips = listOf(imageClip(photo("speech_bg", 320, 180, Color.DKGRAY), 1_500)),
            audio = listOf(AudioClip(uri = Uri.fromFile(file).toString(), title = "Speech", startMs = 200, durationMs = duration)),
        )
        assertNear("duration", 1_500, inspect(exportOk(project).file!!).durationMs, 600)
    }

    @Test
    fun chromaKey_removesTheGreenScreenAndKeepsTheSubject() {
        val greenScreen = layerOf(solidVideo("key_green", green, 2_000, whiteCentre = true)).copy(
            startMs = 0, scale = 1f, x = 0f, y = 0f,
        )
        val base = Project(name = "key", clips = listOf(imageClip(solid("key_red", red), 2_000)))

        // Without chroma key the layer covers everything.
        val plain = exportOk(base.copy(videoLayers = listOf(greenScreen))).file!!
        assertColour("green screen without keying", green, pixel(plain, 1_000, 0.1f, 0.1f), tolerance = 90)

        // With chroma key the green is gone and the white subject stays.
        val keyed = exportOk(base.copy(videoLayers = listOf(greenScreen.copy(chromaKey = true)))).file!!
        assertColour("main picture shows through the keyed corner", red, pixel(keyed, 1_000, 0.1f, 0.1f))
        assertColour("main picture shows through the keyed edge", red, pixel(keyed, 1_000, 0.9f, 0.85f))
        assertColour("the subject is kept", Color.WHITE, pixel(keyed, 1_000, 0.5f, 0.5f))
    }

    @Test
    fun threeVideoLayersWithTextMusicAndOpacity_export() {
        val clipFile = solidVideo("multi_layer", blue, 1_500)
        val layers = listOf(
            layerOf(clipFile).copy(startMs = 0, scale = 0.3f, x = -1f, y = 1f, opacity = 0.6f, rotation = 15f),
            layerOf(clipFile).copy(startMs = 700, scale = 0.3f, x = 1f, y = -1f, volume = 0.4f),
            layerOf(clipFile).copy(startMs = 1_400, scale = 0.25f, x = 0f, y = 0f, muted = true),
        )
        val uri = solid("multi_base", red)
        val project = Project(
            name = "multi",
            // A real video on the main track too, sped up, under the layers.
            clips = listOf(videoClip(clipFile).copy(speed = 2f), imageClip(uri, 2_250).copy(fadeInMs = 300)),
            videoLayers = layers,
            texts = listOf(TextItem(text = "On top", startMs = 0, endMs = 3_000, animIn = OverlayAnim.FADE)),
            layers = listOf(ImageLayer(uri = solid("multi_logo", Color.WHITE).toString(), scale = 0.2f, startMs = 500, endMs = 2_500)),
            music = MusicTrack(Uri.fromFile(clipFile).toString(), "m", 1_500, loop = true),
        )
        val info = inspect(exportOk(project).file!!)
        assertNear("duration", 3_000, info.durationMs, 700)
        assertTrue(info.hasAudio)
    }

    @Test
    fun videoLayerOutsideTheVideo_isIgnored_andAMissingOneReportsAnError() {
        val base = Project(name = "edge", clips = listOf(imageClip(solid("edge_red", red), 1_500)))
        val late = layerOf(solidVideo("edge_blue", blue, 1_000)).copy(startMs = 9_000)
        val ignored = exportOk(base.copy(videoLayers = listOf(late))).file!!
        assertNear("duration", 1_500, inspect(ignored).durationMs, 500)
        assertColour("late layer never shows", red, pixel(ignored, 700, 0.85f, 0.15f))

        val missing = VideoLayer(uri = "file:///no/such/layer.mp4", sourceDurationMs = 2_000)
        val outcome = export(base.copy(videoLayers = listOf(missing)), timeoutSec = 60)
        assertNull(outcome.file)
        assertTrue("expected an export error but got ${outcome.error}", outcome.error is ExportException)
    }

    @Test
    fun layeredExport_worksEveryTimeWhenRepeated() {
        val blueFile = solidVideo("repeat_blue", blue, 1_500)
        val greenFile = solidVideo("repeat_green", green, 1_500, whiteCentre = true)
        val photo = solid("repeat_red", red)
        val failures = mutableListOf<String>()
        repeat(8) { round ->
            // Alternate between a photo-first and a video-first main track, with layers that
            // start at 0 and later, since those are the cases that take different paths.
            val main = if (round % 2 == 0) listOf(imageClip(photo, 1_500))
            else listOf(videoClip(blueFile), imageClip(photo, 500))
            val project = Project(
                name = "repeat$round",
                clips = main,
                videoLayers = listOf(
                    layerOf(blueFile).copy(startMs = if (round % 3 == 0) 0 else 400, scale = 0.4f, x = -1f, y = 1f),
                    layerOf(greenFile).copy(startMs = 0, scale = 0.5f, x = 1f, y = -1f, chromaKey = round % 2 == 1),
                ),
            )
            val outcome = exportOnce(project, 360, 120)
            if (outcome.error != null) {
                Log.e("ReelForgeTest", "REPEAT round $round failed", outcome.error)
                failures += "round $round: ${outcome.error}".take(160)
            } else {
                log("REPEAT round $round ok in ${outcome.millis} ms")
            }
        }
        log("REPEAT summary: ${8 - failures.size} of 8 first attempts succeeded")
        // First attempts may fail now and then (the app retries); most must succeed.
        assertTrue("too many layered exports failed on the first attempt: $failures", failures.size <= 2)
    }

    @Test
    fun extremeSpeeds_export() {
        val source = videoClip(baseVideo(3_000))
        val fast = source.copy(speed = 16f)                                   // 3 s → about 0.19 s
        val slow = source.copy(trimStartMs = 0, trimEndMs = 300, speed = 0.1f) // 0.3 s → 3 s
        val project = Project(name = "speeds", clips = listOf(slow, fast, source.copy(speed = 8f)))
        val info = inspect(exportOk(project).file!!)
        assertNear("duration", project.durationMs, info.durationMs, 1_000)
    }

    @Test
    fun sixtyFpsAndH265_exportWhenThePhoneSupportsThem() {
        val uri = photo("fps", 640, 360, Color.rgb(90, 60, 150))
        val project = Project(
            name = "fps",
            clips = listOf(imageClip(uri, 1_000)),
            texts = listOf(TextItem(text = "60", endMs = 1_000, animIn = OverlayAnim.SPIN)),
        )
        val (w, h) = ExportManager.outputSize(project.aspect, 360)
        for (hevc in listOf(false, true)) {
            // Emulators only have software encoders, so any encoder counts here.
            if (!ExportManager.canEncode(hevc, w, h, 60, hardwareOnly = false)) {
                log("SKIP 60 fps hevc=$hevc: this device has no encoder for it")
                continue
            }
            val output = File(context.cacheDir, "fps_${hevc}_${System.nanoTime()}.mp4")
            val composition = ExportManager.buildComposition(context, project, 360, fps = 60)
            val latch = CountDownLatch(1)
            var error: Exception? = null
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) = latch.countDown()
                    override fun onError(c: Composition, r: ExportResult, e: ExportException) {
                        error = e
                        latch.countDown()
                    }
                }
                ExportManager.createTransformer(
                    context, listener, ExportManager.bitrate(w, h, 1, 60, hevc), hevc,
                ).start(composition, output.absolutePath)
            }
            assertTrue("export timed out", latch.await(180, TimeUnit.SECONDS))
            assertNull("hevc=$hevc: $error", error)
            assertNear("duration hevc=$hevc", 1_000, inspect(output).durationMs, 500)
            log("60 fps export hevc=$hevc ok, ${output.length() / 1024} KB")
        }
    }

    @Test
    fun musicAndSoundFades_export() {
        val audio = baseVideo(1_500)
        val uri = photo("fade_bg", 640, 360, Color.rgb(20, 80, 120))
        val project = Project(
            name = "fades",
            clips = listOf(imageClip(uri, 4_000)),
            music = MusicTrack(
                Uri.fromFile(audio).toString(), "loop", 1_500, loop = true, fadeInMs = 800, fadeOutMs = 3_000,
            ),
            audio = listOf(
                AudioClip(
                    uri = Uri.fromFile(audio).toString(), title = "s", startMs = 1_000, durationMs = 1_000,
                    fadeInMs = 2_000, fadeOutMs = 2_000, offsetMs = 400, // the second half of a split
                ),
            ),
        )
        val info = inspect(exportOk(project).file!!)
        assertNear("duration", 4_000, info.durationMs, 700)
        assertTrue(info.hasAudio)
    }

    @Test
    fun musicWithLateStartEarlyStopAndOffset_export() {
        val audio = baseVideo(1_500)
        val uri = photo("music_window", 640, 360, Color.rgb(60, 40, 110))
        val base = Project(name = "window", clips = listOf(imageClip(uri, 4_000)))
        val song = MusicTrack(Uri.fromFile(audio).toString(), "song", 1_500, loop = true)
        val cases = listOf(
            song.copy(startMs = 1_200, offsetMs = 700),                 // starts late, mid-song, loops on
            song.copy(stopMs = 2_300, fadeOutMs = 500),                 // stops early
            song.copy(startMs = 900, stopMs = 3_100, offsetMs = 1_450), // both, offset near the song's end
            song.copy(loop = false, startMs = 3_200),                   // short tail, no loop
            song.copy(startMs = 9_000),                                 // starts after the video: ignored
        )
        cases.forEachIndexed { i, music ->
            val info = inspect(exportOk(base.copy(music = music)).file!!)
            assertNear("case $i: music must not change the video length", 4_000, info.durationMs, 700)
            assertTrue("case $i", info.hasAudio)
        }
    }

    @Test
    fun text_newOptionsRenderAndExport() {
        val plain = TextItem(text = "Hello world", size = 0.1f)
        val base = EffectFactory.renderText(plain, 720)
        val spaced = EffectFactory.renderText(plain.copy(letterSpacing = 0.4f), 720)
        assertTrue("letter spacing must widen the text", spaced.width > base.width)
        val twoLines = plain.copy(text = "Hello\nworld")
        val tall = EffectFactory.renderText(twoLines.copy(lineSpacing = 2f), 720)
        assertTrue("line spacing must make it taller", tall.height > EffectFactory.renderText(twoLines, 720).height)
        val glowing = EffectFactory.renderText(plain.copy(glow = true, underline = true, outline = true, outlineWidth = 2.5f), 720)
        assertTrue("glow needs room around the letters", glowing.width > base.width)
        // A partly revealed text keeps its full size, so the letters do not jump.
        val half = EffectFactory.renderText(plain, 720, 5)
        assertEquals(base.width, half.width)
        assertEquals(base.height, half.height)

        val uri = solid("textopts", 0xFF101010.toInt())
        val project = Project(
            name = "textopts",
            clips = listOf(imageClip(uri, 3_000)),
            texts = listOf(
                plain.copy(
                    startMs = 0, endMs = 3_000, glow = true, underline = true, letterSpacing = 0.1f,
                    loop = com.reelforge.editor.model.LoopFx.PULSE,
                    reveal = com.reelforge.editor.model.TextReveal.LETTERS,
                ),
                twoLines.copy(startMs = 500, endMs = 2_500, y = -0.5f, reveal = com.reelforge.editor.model.TextReveal.WORDS),
            ),
        )
        assertNear("length", 3_000, inspect(exportOk(project).file!!).durationMs, 600)
    }

    @Test
    fun store_musicSearchFindsAPlayableFreeTrack() {
        val search = com.reelforge.editor.data.MusicSearch
        var results = emptyList<com.reelforge.editor.data.MusicResult>()
        var lastError = ""
        for (attempt in 1..3) {
            try {
                results = search.search("piano", soundEffects = false)
                break
            } catch (e: Exception) {
                lastError = e.message.orEmpty()
                log("MUSIC search attempt $attempt failed: $lastError")
                Thread.sleep(4_000)
            }
        }
        // The shared test machine can be turned away by the service; that is not an app fault.
        org.junit.Assume.assumeTrue("search service unavailable: $lastError", lastError.isEmpty() || results.isNotEmpty())
        runCatching { results = results.take(2) + search.search("rain", soundEffects = true).take(2) }
        log("MUSIC found ${results.size} results")
        assertTrue("no results for a common word", results.isNotEmpty())
        var playable = 0
        for (result in results.take(4)) {
            val file = File(context.cacheDir, "musictest.${result.fileType}")
            try {
                AssetDownloader.download(result.url, file)
                val ms = MediaUtils.audioDurationMs(context, Uri.fromFile(file))
                log("MUSIC ${result.fileType} ${file.length() / 1024} KB ${ms} ms ${result.licence}")
                if (ms > 0) playable++
            } catch (e: Exception) {
                log("MUSIC download failed: ${e.message}")
            } finally {
                file.delete()
            }
        }
        assertTrue("none of the first results could be downloaded and played", playable > 0)
    }

    @Test
    fun store_everyStickerDownloadsAndDecodes() {
        val stickers = com.reelforge.editor.data.StickerCatalog.stickers(context)
        assertTrue("catalog is empty", stickers.size >= 60)
        val broken = mutableListOf<String>()
        for (sticker in stickers) {
            val file = File(context.cacheDir, "stickertest_${sticker.code}.png")
            try {
                AssetDownloader.download(sticker.url, file)
                val bitmap = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                assertTrue("not a picture", bitmap != null && bitmap.width >= 64)
            } catch (e: Throwable) {
                broken += "${sticker.code}: ${e.message}"
                log("STICKER BROKEN ${sticker.code}: ${e.message}")
            } finally {
                file.delete()
            }
        }
        log("STICKERS ok ${stickers.size - broken.size}/${stickers.size}")
        assertTrue("stickers that failed to download: $broken", broken.isEmpty())
    }

    @Test
    fun store_buttonsAndSoundEffectsExport() {
        val uri = solid("store", 0xFF202020.toInt())
        val layers = com.reelforge.editor.data.SocialSticker.entries.take(3).mapIndexed { i, sticker ->
            val bitmap = sticker.render()
            assertTrue(sticker.name, bitmap.width > bitmap.height && bitmap.getPixel(bitmap.width / 2, 4) == sticker.background)
            val file = File(context.cacheDir, "social_$i.png")
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            com.reelforge.editor.model.ImageLayer(uri = Uri.fromFile(file).toString(), scale = 0.14f, y = -0.6f + i * 0.5f, startMs = 0, endMs = 6_000, loop = com.reelforge.editor.model.LoopFx.entries[i + 1])
        }
        val sounds = com.reelforge.editor.data.SoundEffect.entries.mapIndexed { i, effect ->
            val samples = com.reelforge.editor.data.SoundMaker.samples(effect)
            val file = File(context.cacheDir, "fx_$i.wav")
            file.writeBytes(com.reelforge.editor.data.SoundMaker.wav(samples))
            val duration = MediaUtils.audioDurationMs(context, Uri.fromFile(file))
            assertNear(effect.name, samples.size * 1000L / 44100, duration, 60)
            AudioClip(uri = Uri.fromFile(file).toString(), title = effect.title, startMs = i * 250L, durationMs = duration)
        }
        val bursts = com.reelforge.editor.data.SocialSticker.entries.filter { it.burst }.mapIndexed { i, sticker ->
            val bitmap = sticker.render()
            assertTrue(sticker.name, bitmap.width > bitmap.height && bitmap.getPixel(2, 2) == 0)
            val file = File(context.cacheDir, "burst_$i.png")
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            com.reelforge.editor.model.ImageLayer(uri = Uri.fromFile(file).toString(), scale = 0.1f, x = -0.8f + i * 0.15f, y = 0.7f, startMs = i * 300L, endMs = 6_000, loop = sticker.loop)
        }
        val project = Project(name = "store", clips = listOf(imageClip(uri, 6_000)), layers = layers + bursts, audio = sounds)
        val info = inspect(exportOk(project).file!!)
        assertNear("length", 6_000, info.durationMs, 600)
        assertTrue("sound effects must be in the export", info.hasAudio)
    }

    @Test
    fun fontStore_everyCatalogFontDownloadsAndLoads() {
        val fonts = AssetCatalog.fonts(context)
        assertTrue("catalog is empty", fonts.size >= 20)
        val broken = mutableListOf<String>()
        for (font in fonts) {
            val file = File(context.cacheDir, "fonttest_${font.id}.ttf")
            try {
                AssetDownloader.download(font.url, file)
                android.graphics.Typeface.createFromFile(file)
                val bitmap = EffectFactory.renderText(TextItem(text = font.name, fontPath = file.absolutePath), 720)
                assertTrue(bitmap.width > 2)
                log("FONT ok ${font.id} ${file.length() / 1024} KB")
            } catch (e: Exception) {
                broken += "${font.id}: ${e.message}"
                log("FONT BROKEN ${font.id}: ${e.message}")
            } finally {
                file.delete()
            }
        }
        assertTrue("fonts that failed to download or load: $broken", broken.isEmpty())
    }

    @Test
    fun download_failsCleanlyForBadAddresses() {
        val target = File(context.cacheDir, "bad_download.ttf")
        for (url in listOf(
            "https://raw.githubusercontent.com/google/fonts/main/ofl/nosuchfont/Nope-Regular.ttf",
            "https://no-such-host.invalid/file.ttf",
        )) {
            try {
                AssetDownloader.download(url, target)
                fail("download of $url should have failed")
            } catch (expected: Exception) {
                // ok
            }
            assertFalse("a failed download must not leave a file", target.exists())
            assertFalse(File(target.parentFile, target.name + ".part").exists())
        }
    }

    // ------------------------------------------------------------- negative cases

    @Test
    fun emptyProject_isRejectedBeforeExportStarts() {
        try {
            ExportManager.buildComposition(context, Project(name = "empty"), 360)
            fail("an empty project must not produce a composition")
        } catch (expected: IllegalArgumentException) {
            // ok
        }
    }

    @Test
    fun missingVideoFile_reportsAnErrorInsteadOfHanging() {
        val clip = Clip(
            uri = "file:///does/not/exist.mp4", type = ClipType.VIDEO, sourceDurationMs = 2_000,
        )
        val outcome = export(Project(name = "missing", clips = listOf(clip)), timeoutSec = 60)
        assertNull(outcome.file)
        assertTrue("expected an export error but got ${outcome.error}", outcome.error is ExportException)
    }

    /**
     * Reproduces a user report: one long video split many times, some pieces deleted and others
     * trimmed. It exported fine unedited, but after these edits the export stopped at the same
     * percent on every try.
     */
    @Test
    fun oneVideoSplitManyTimesWithPiecesDeleted_exports() {
        var project = Project(name = "many_splits", clips = listOf(videoClip(longGopVideo(70_000, 10f))))
        // The user's cuts, in the order made (times on the timeline at that moment).
        for (at in listOf(3_500L, 5_700L, 10_000L, 13_000L, 14_300L, 16_100L, 19_100L, 36_200L, 43_500L, 55_000L)) {
            project = ProjectOps.split(project, at) ?: project
        }
        assertTrue("split into pieces, got ${project.clips.size}", project.clips.size >= 8)
        // Delete a few pieces and trim a couple more, as in the recording.
        project = ProjectOps.delete(project, project.clips[1].id)
        project = ProjectOps.delete(project, project.clips[3].id)
        project = ProjectOps.trimEnd(project, project.clips[2].id, -700)
        project = ProjectOps.trimStart(project, project.clips[4].id, 1_100)
        val expected = project.durationMs
        log("many splits: ${project.clips.size} pieces, ${expected} ms: " +
            project.clips.joinToString { "${it.trimStartMs}-${it.trimEndMs}" })

        val outcome = export(project, shortSide = 720, timeoutSec = 600)
        val error = outcome.error
        if (error is ExportException) fail("export failed with ${error.errorCodeName}: ${error.message}")
        if (error != null) fail("export failed: $error")
        assertNear("duration", expected, inspect(outcome.file!!).durationMs, 1_000)
    }

    /**
     * The fallback used after an export got stuck: software video decoding. It must handle what
     * a normal export does: split pieces with cuts away from keyframes, a photo, and sound.
     */
    @Test
    fun softwareDecodingFallback_exportsSplitPiecesAndPhotos() {
        var project = Project(name = "software", clips = listOf(videoClip(longGopVideo(20_000, 10f))))
        for (at in listOf(3_500L, 7_200L, 12_900L)) project = ProjectOps.split(project, at) ?: project
        project = ProjectOps.delete(project, project.clips[1].id)
        project = project.copy(clips = project.clips + imageClip(photo("sw_photo", 640, 360, Color.MAGENTA), 2_000))
        val expected = project.durationMs
        val outcome = exportOnce(project, shortSide = 720, timeoutSec = 600, softwareDecoding = true)
        val error = outcome.error
        if (error is ExportException) fail("export failed with ${error.errorCodeName}: ${error.message}")
        if (error != null) fail("export failed: $error")
        log("PERF software decoding export of ${expected / 1000} s took ${outcome.millis} ms")
        val info = inspect(outcome.file!!)
        assertNear("duration", expected, info.durationMs, 1_000)
        assertTrue("has sound", info.hasAudio)
    }

    /** Positive: a project whose files are all there passes the check before export. */
    @Test
    fun missingMediaCheck_passesWhenEveryFileIsThere() {
        val picture = photo("all_there", 640, 360, Color.rgb(20, 90, 60))
        val sound = Uri.fromFile(baseVideo(2_000)).toString()
        val project = Project(
            name = "all_there",
            clips = listOf(imageClip(picture, 1_000), videoClip(baseVideo(1_000))),
            music = MusicTrack(sound, "song", 2_000),
            audio = listOf(AudioClip(uri = sound, title = "voice", startMs = 0, durationMs = 1_000)),
        )
        assertEquals(emptyList<String>(), ExportManager.missingMedia(context, project))
    }

    /** Negative: every missing clip, song and sound is named, and only those. */
    @Test
    fun missingMediaCheck_namesEveryMissingFile() {
        val good = imageClip(photo("still_here", 640, 360, Color.BLUE), 1_000)
        val gone = Clip(
            uri = "file:///does/not/exist/holiday.mp4", type = ClipType.VIDEO,
            sourceDurationMs = 2_000, name = "holiday.mp4",
        )
        val goneContent = Clip(
            uri = "content://media/external/video/media/987654321", type = ClipType.VIDEO,
            sourceDurationMs = 2_000,
        )
        val project = Project(
            name = "missing_check",
            clips = listOf(good, gone, goneContent),
            music = MusicTrack("file:///does/not/exist/song.mp3", "My song", 2_000),
            audio = listOf(AudioClip(uri = "file:///nope.m4a", title = "Voice 1", startMs = 0, durationMs = 500)),
        )
        val missing = ExportManager.missingMedia(context, project)
        assertEquals(listOf("holiday.mp4", "Clip 3", "My song", "Voice 1"), missing)
    }

    /** Edge: a photo exactly at the limit is used as it is; one pixel more is shrunk. */
    @Test
    fun photoSizeLimit_boundaryAndUnreadableFiles() {
        val atLimit = photo("at_limit", ExportManager.MAX_PHOTO_SIDE, 200, Color.GRAY)
        assertEquals(ExportManager.MAX_PHOTO_SIDE, MediaUtils.imageLongSide(context, atLimit))
        val overLimit = photo("over_limit", ExportManager.MAX_PHOTO_SIDE + 1, 200, Color.GRAY)
        val copy = MediaUtils.playableCopy(context, overLimit)
        assertTrue("over-limit photo gets a copy", copy != null)
        assertTrue(MediaUtils.imageLongSide(context, Uri.fromFile(copy!!)) <= ExportManager.MAX_PHOTO_SIDE)
        // Not a picture, or not there at all: size unknown (0), never a crash.
        val text = File(context.cacheDir, "not_a_photo.jpg").apply { writeText("hello") }
        assertEquals(0, MediaUtils.imageLongSide(context, Uri.fromFile(text)))
        assertEquals(0, MediaUtils.imageLongSide(context, Uri.parse("file:///does/not/exist.jpg")))
        // An at-limit photo exports.
        val outcome = export(Project(name = "at_limit", clips = listOf(imageClip(atLimit, 1_000))), shortSide = 360)
        assertNull("export failed: ${outcome.error}", outcome.error)
    }

    /** Positive: reverse makes a playable video of the same length. */
    @Test
    fun reverse_makesAPlayableVideoOfTheSameLength() {
        val source = baseVideo(2_000)
        val out = File(context.cacheDir, "reversed_${System.nanoTime()}.mp4")
        var lastProgress = 0f
        val lengthMs = com.reelforge.editor.engine.Reverser.reverse(
            context, Uri.fromFile(source), 0, 2_000, out, stop = { false }, progress = { lastProgress = it },
        )
        assertTrue("file written", out.length() > 0)
        assertNear("reported length", 2_000, lengthMs, 300)
        assertNear("file length", 2_000, inspect(out).durationMs, 300)
        assertTrue("progress reached the end, was $lastProgress", lastProgress > 0.99f)
    }

    /** Negative: stopping a reverse throws and leaves no half-written file. */
    @Test
    fun reverse_stoppedPartWay_leavesNoFile() {
        val source = baseVideo(2_000)
        val out = File(context.cacheDir, "reversed_stop_${System.nanoTime()}.mp4")
        var frames = 0
        val result = runCatching {
            com.reelforge.editor.engine.Reverser.reverse(
                context, Uri.fromFile(source), 0, 2_000, out, stop = { frames > 0 }, progress = { frames++ },
            )
        }
        assertTrue("a stop ends with an error", result.isFailure)
        assertFalse("no half-written file is left", out.exists())
    }

    /** Negative: reversing a file that is not there fails cleanly. */
    @Test
    fun reverse_missingFile_failsCleanly() {
        val out = File(context.cacheDir, "reversed_missing_${System.nanoTime()}.mp4")
        val result = runCatching {
            com.reelforge.editor.engine.Reverser.reverse(
                context, Uri.parse("file:///does/not/exist.mp4"), 0, 1_000, out, stop = { false }, progress = {},
            )
        }
        assertTrue(result.isFailure)
        assertFalse(out.exists())
    }

    @Test
    fun corruptPhoto_reportsAnErrorInsteadOfHanging() {
        val file = File(context.cacheDir, "corrupt.jpg")
        file.writeBytes(ByteArray(4_096) { (it * 31).toByte() })
        val outcome = export(
            Project(name = "corrupt", clips = listOf(imageClip(Uri.fromFile(file), 1_000))),
            timeoutSec = 60,
        )
        assertNull(outcome.file)
        assertTrue("expected an export error but got ${outcome.error}", outcome.error is ExportException)
    }

    @Test
    fun missingMusicFile_reportsAnError() {
        val uri = photo("neg_music", 320, 180, Color.GRAY)
        val project = Project(
            name = "nomusic",
            clips = listOf(imageClip(uri, 1_000)),
            music = MusicTrack("file:///no/such/song.mp3", "gone", 5_000),
        )
        val outcome = export(project, timeoutSec = 60)
        assertNull(outcome.file)
        assertTrue("expected an export error but got ${outcome.error}", outcome.error is ExportException)
    }

    @Test
    fun unreadableLayerAndFont_areSkippedNotFatal() {
        val uri = photo("neg_layer", 320, 180, Color.DKGRAY)
        val project = Project(
            name = "badlayer",
            clips = listOf(imageClip(uri, 1_000)),
            layers = listOf(ImageLayer(uri = "file:///no/such/logo.png", startMs = 0, endMs = 1_000)),
            texts = listOf(TextItem(text = "Fallback font", fontPath = "/no/such/font.ttf", endMs = 1_000)),
        )
        assertNear("duration", 1_000, inspect(exportOk(project).file!!).durationMs, 500)
    }

    @Test
    fun unreadableMedia_isRejectedOnImport() {
        assertNull(MediaUtils.probe(context, Uri.parse("file:///no/such/file.mp4")))
        val junk = File(context.cacheDir, "junk.mp4").apply { writeText("this is not a video") }
        assertNull(MediaUtils.probe(context, Uri.fromFile(junk)))
        assertNull(MediaUtils.decodeImage(context, Uri.fromFile(junk), 256))
        assertNull(MediaUtils.saveFrame(context, Uri.fromFile(junk), 0))
        assertEquals(0L, MediaUtils.audioDurationMs(context, Uri.fromFile(junk)))
    }

    @Test
    fun extremeTextValues_stillRender() {
        val tiny = EffectFactory.renderText(TextItem(text = "", size = 0f), 2)
        assertTrue(tiny.width >= 2 && tiny.height >= 2)
        val huge = EffectFactory.renderText(TextItem(text = "W".repeat(40), size = 0.4f, outline = true, background = true), 1_080)
        assertTrue(huge.width > 1_080)
        val emoji = EffectFactory.renderText(TextItem(text = "😀\n\n🔥", size = 0.1f), 720)
        assertFalse(emoji.isRecycled)
    }

    // ---------------------------------------------------------------- performance

    @Test
    fun performance_exportSpeed() {
        val uri = photo("perf", 1_280, 720, Color.rgb(70, 110, 170))
        val clips = listOf(
            imageClip(uri, 2_000).copy(filter = FilterPreset.VIVID, fadeInMs = 300),
            imageClip(uri, 2_000).copy(zoom = 1.3f, fadeOutMs = 300),
        )
        val project = Project(
            name = "perf",
            clips = clips,
            texts = listOf(TextItem(text = "Performance", startMs = 0, endMs = 4_000, animIn = OverlayAnim.FADE)),
        )
        for (side in listOf(480, 720)) {
            val outcome = exportOk(project, shortSide = side)
            val ratio = outcome.millis / 4_000f
            log("PERF export ${side}p: 4.0 s of video took ${outcome.millis} ms (%.2fx video length), file ${outcome.file!!.length() / 1024} KB".format(ratio))
            assertTrue("${side}p export took ${outcome.millis} ms", outcome.millis < 180_000)
        }

        val video = videoClip(baseVideo(4_000))
        val videoOutcome = exportOk(Project(name = "perfvideo", clips = listOf(video.copy(filter = FilterPreset.WARM))), shortSide = 720)
        log("PERF re-encode 720p: 4.0 s video clip took ${videoOutcome.millis} ms (%.2fx video length)".format(videoOutcome.millis / 4_000f))
        assertTrue(videoOutcome.millis < 180_000)
    }

    @Test
    fun performance_textRendering() {
        val item = TextItem(text = "Performance text\nsecond line", size = 0.1f, outline = true, background = true)
        repeat(5) { EffectFactory.renderText(item, 1_080) }
        val started = SystemClock.elapsedRealtime()
        repeat(50) { EffectFactory.renderText(item, 1_080) }
        val took = SystemClock.elapsedRealtime() - started
        log("PERF text: 50 text renders at 1080p took $took ms (${took / 50f} ms each)")
        assertTrue("text rendering too slow: $took ms", took < 5_000)
    }
}
