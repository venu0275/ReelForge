package com.reelforge.editor.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.common.OverlaySettings
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.RgbFilter
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.common.VideoCompositorSettings
import com.reelforge.editor.model.Background
import com.reelforge.editor.model.Clip
import com.reelforge.editor.model.ClipFraming
import com.reelforge.editor.model.FilterPreset
import com.reelforge.editor.model.Keyframe
import com.reelforge.editor.model.LoopFx
import com.reelforge.editor.model.loopPose
import com.reelforge.editor.model.OverlayAnim
import com.reelforge.editor.model.Project
import com.reelforge.editor.model.ProjectOps
import com.reelforge.editor.model.TextAlignH
import com.reelforge.editor.model.TextItem
import com.reelforge.editor.model.TransitionStyle
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.max

/** A fixed 4x4 colour matrix (column-major), e.g. sepia. */
@OptIn(UnstableApi::class)
class ConstantRgbMatrix(private val matrix: FloatArray) : RgbMatrix {
    override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray = matrix
}

/**
 * Fades a clip from/to black. Time is measured from the first frame this effect sees, so it
 * does not depend on how the pipeline offsets timestamps.
 */
@OptIn(UnstableApi::class)
class FadeEffect(
    private val durationUs: Long,
    private val fadeInUs: Long,
    private val fadeOutUs: Long,
    private val opacity: Float = 1f,
) : RgbMatrix {
    private var baseUs = C.TIME_UNSET

    override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
        if (baseUs == C.TIME_UNSET) baseUs = presentationTimeUs
        val t = presentationTimeUs - baseUs
        val a = fadeAlpha(t, durationUs, fadeInUs, fadeOutUs) * opacity.coerceIn(0f, 1f)
        return floatArrayOf(
            a, 0f, 0f, 0f,
            0f, a, 0f, 0f,
            0f, 0f, a, 0f,
            0f, 0f, 0f, 1f,
        )
    }
}

/** Brightness multiplier (0..1) at time [t] inside a clip. Units only need to be consistent. */
fun fadeAlpha(t: Long, duration: Long, fadeIn: Long, fadeOut: Long): Float {
    var a = 1f
    if (fadeIn > 0 && t < fadeIn) a = minOf(a, t.toFloat() / fadeIn)
    if (fadeOut > 0 && t > duration - fadeOut) a = minOf(a, (duration - t).toFloat() / fadeOut)
    return a.coerceIn(0f, 1f)
}

/**
 * How an overlay looks at one moment of its entry / exit animation: opacity, size, offset from
 * its resting place (in frame units, where the frame spans -1..1) and extra turn in degrees.
 */
data class AnimState(
    val alpha: Float,
    val scale: Float,
    val dy: Float,
    val dx: Float = 0f,
    val rotation: Float = 0f,
)

private const val ANIM_MS = 400f

/** Entry / exit animation state at [tMs] into an overlay that lasts [durationMs]. */
fun overlayAnim(
    tMs: Long, durationMs: Long, animIn: OverlayAnim, animOut: OverlayAnim, loop: LoopFx = LoopFx.NONE,
): AnimState {
    val window = minOf(ANIM_MS, durationMs / 2f).coerceAtLeast(1f)
    var alpha = 1f
    var scale = 1f
    var dx = 0f
    var dy = 0f
    var rotation = 0f
    fun blend(anim: OverlayAnim, progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        val away = 1f - p
        when (anim) {
            OverlayAnim.NONE -> Unit
            OverlayAnim.FADE -> alpha *= p
            OverlayAnim.SLIDE -> {
                alpha *= p
                dy -= away * 0.25f
            }
            OverlayAnim.SLIDE_DOWN -> {
                alpha *= p
                dy += away * 0.25f
            }
            OverlayAnim.FROM_LEFT -> {
                alpha *= p
                dx -= away * 0.4f
            }
            OverlayAnim.FROM_RIGHT -> {
                alpha *= p
                dx += away * 0.4f
            }
            OverlayAnim.POP -> {
                alpha *= p
                scale *= 0.3f + 0.7f * p
            }
            OverlayAnim.SPIN -> {
                alpha *= p
                rotation += away * 180f
            }
            OverlayAnim.ZOOM -> {
                alpha *= p
                scale *= 1f + away * 0.8f
            }
        }
    }
    if (tMs < window) blend(animIn, tMs / window)
    val remaining = durationMs - tMs
    if (remaining < window) blend(animOut, remaining / window)
    if (loop != LoopFx.NONE) {
        val l = loopPose(loop, tMs)
        return AnimState(alpha * l.alpha, scale * l.scale, dy + l.dy, dx + l.dx, rotation + l.rotation)
    }
    return AnimState(alpha, scale, dy, dx, rotation)
}

/**
 * A bitmap (text, sticker or image layer) shown during [startUs, endUs), measured from the first
 * frame of the clip it is attached to. The range may start before 0 or end after the clip.
 */
@OptIn(UnstableApi::class)
class TimedBitmapOverlay(
    private val bitmap: Bitmap,
    private val startUs: Long,
    private val endUs: Long,
    private val x: Float,
    private val y: Float,
    private val opacity: Float,
    private val animIn: OverlayAnim,
    private val animOut: OverlayAnim,
    private val x2: Float = x,
    private val y2: Float = y,
    private val rotation: Float = 0f,
    private val keyframes: List<Keyframe> = emptyList(),
    private val loop: LoopFx = LoopFx.NONE,
    /** Pictures of a text being revealed, in order, shown during the first [revealUs]. */
    private val reveal: List<Bitmap> = emptyList(),
    private val revealUs: Long = 0,
    /** For animated buttons: the picture a given number of ms after it appears. */
    private val frameAt: ((Long) -> Bitmap)? = null,
) : BitmapOverlay() {
    private val hidden: OverlaySettings = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
    private var baseUs = C.TIME_UNSET

    private fun relative(presentationTimeUs: Long): Long {
        if (baseUs == C.TIME_UNSET) baseUs = presentationTimeUs
        return presentationTimeUs - baseUs
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val since = relative(presentationTimeUs) - startUs
        if (frameAt != null) return frameAt.invoke((since / 1000).coerceIn(0, (endUs - startUs) / 1000))
        if (reveal.isNotEmpty() && revealUs > 0 && since >= 0 && since < revealUs) {
            return reveal[(since * reveal.size / revealUs).toInt().coerceIn(0, reveal.lastIndex)]
        }
        return bitmap
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
        val t = relative(presentationTimeUs)
        if (t < startUs || t >= endUs) return hidden
        val sinceStartMs = (t - startUs) / 1000
        val anim = overlayAnim(sinceStartMs, (endUs - startUs) / 1000, animIn, animOut, loop)
        val px: Float
        val py: Float
        var scale = anim.scale
        var turn = rotation
        var alpha = opacity
        if (keyframes.isNotEmpty()) {
            // Keyframes decide place, size, turn and opacity.
            val pose = ProjectOps.poseAt(keyframes, sinceStartMs, keyframes.first())
            px = (pose.x + anim.dx).coerceIn(-1f, 1f)
            py = pose.y.coerceIn(-1f, 1f)
            scale *= pose.scale.coerceIn(0.05f, 10f)
            turn = pose.rotation
            alpha = pose.opacity
        } else {
            val progress = ((t - startUs).toFloat() / (endUs - startUs).coerceAtLeast(1)).coerceIn(0f, 1f)
            px = (x + (x2 - x) * progress + anim.dx).coerceIn(-1f, 1f)
            py = (y + (y2 - y) * progress).coerceIn(-1f, 1f)
        }
        return StaticOverlaySettings.Builder()
            .setBackgroundFrameAnchor(px, (py + anim.dy).coerceIn(-1f, 1f))
            .setOverlayFrameAnchor(px, py)
            .setScale(scale, scale)
            .setRotationDegrees(turn + anim.rotation)
            .setAlphaScale((anim.alpha * alpha).coerceIn(0f, 1f))
            .build()
    }
}

/** Fades a clip's sound in and out, matching its picture fade. Expects 16-bit PCM. */
@OptIn(UnstableApi::class)
class AudioFadeProcessor(
    private val durationUs: Long,
    private val fadeInUs: Long,
    private val fadeOutUs: Long,
) : BaseAudioProcessor() {
    private var frames = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        val sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(1)
        val out = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.remaining() >= 2 * channels) {
            val tUs = frames * 1_000_000L / sampleRate
            val gain = fadeAlpha(tUs, durationUs, fadeInUs, fadeOutUs)
            repeat(channels) {
                out.putShort((inputBuffer.short * gain).toInt().toShort())
            }
            frames++
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    override fun onFlush() {
        frames = 0
    }

    override fun onReset() {
        frames = 0
    }
}

/** Lowers the sound inside [rangesUs] (from the start of the clip) to [level], smoothly. */
@OptIn(UnstableApi::class)
class DuckProcessor(
    private val rangesUs: List<LongRange>,
    private val level: Float,
) : BaseAudioProcessor() {
    private var frames = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        val sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(1)
        val out = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.remaining() >= 2 * channels) {
            val gain = com.reelforge.editor.model.duckGain(frames * 1_000_000L / sampleRate, rangesUs, level)
            repeat(channels) { out.putShort((inputBuffer.short * gain).toInt().toShort()) }
            frames++
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    override fun onFlush() {
        frames = 0
    }

    override fun onReset() {
        frames = 0
    }
}

/** A photo's slow pan or zoom over its whole time on screen (Ken Burns). */
@OptIn(UnstableApi::class)
class PhotoMotionEffect(
    private val durationUs: Long,
    private val motion: com.reelforge.editor.model.PhotoMotion,
) : MatrixTransformation {
    private var baseUs = C.TIME_UNSET

    override fun getMatrix(presentationTimeUs: Long): Matrix {
        if (baseUs == C.TIME_UNSET) baseUs = presentationTimeUs
        val progress = ((presentationTimeUs - baseUs).toFloat() / durationUs.coerceAtLeast(1)).coerceIn(0f, 1f)
        val pose = motion.pose(progress)
        return Matrix().apply {
            setScale(pose.scale, pose.scale)
            postTranslate(pose.dx, pose.dy)
        }
    }
}

/** Slide / zoom motion during a clip's fade-in and fade-out time (export only). */
@OptIn(UnstableApi::class)
class TransitionMotion(
    private val durationUs: Long,
    private val inUs: Long,
    private val outUs: Long,
    private val style: TransitionStyle,
) : MatrixTransformation {
    private var baseUs = C.TIME_UNSET

    override fun getMatrix(presentationTimeUs: Long): Matrix {
        if (baseUs == C.TIME_UNSET) baseUs = presentationTimeUs
        val t = presentationTimeUs - baseUs
        val enter = if (inUs > 0 && t < inUs) (t.toFloat() / inUs).coerceIn(0f, 1f) else 1f
        val leave = if (outUs > 0 && t > durationUs - outUs) {
            ((durationUs - t).toFloat() / outUs).coerceIn(0f, 1f)
        } else 1f
        val matrix = Matrix()
        when (style) {
            TransitionStyle.FADE -> Unit
            // Comes in from the right, leaves to the left (frame is 2 units wide).
            TransitionStyle.SLIDE -> matrix.setTranslate((1f - enter) * 2f - (1f - leave) * 2f, 0f)
            TransitionStyle.ZOOM -> {
                val scale = 1f + (1f - enter) * 0.35f + (1f - leave) * 0.35f
                matrix.setScale(scale, scale)
            }
        }
        return matrix
    }
}

/**
 * Fits the clip inside the output frame and fills the bars around it with a colour or a blurred,
 * enlarged copy of the clip.
 */
@OptIn(UnstableApi::class)
class BackgroundFitEffect(
    private val outWidth: Int,
    private val outHeight: Int,
    private val blur: Boolean,
    private val color: Int,
    private val framing: ClipFraming = ClipFraming.NONE,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        BackgroundFitProgram(outWidth, outHeight, blur, color, framing)
}

@OptIn(UnstableApi::class)
private class BackgroundFitProgram(
    private val outWidth: Int,
    private val outHeight: Int,
    private val blur: Boolean,
    color: Int,
    private val framing: ClipFraming,
) : BaseGlShaderProgram(/* useHighPrecisionColorComponents= */ false, /* texturePoolCapacity= */ 1) {

    private val program: GlProgram = try {
        GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }
    private val rgba = floatArrayOf(
        ((color shr 16) and 0xFF) / 255f,
        ((color shr 8) and 0xFF) / 255f,
        (color and 0xFF) / 255f,
        1f,
    )
    private val fg = floatArrayOf(1f, 1f)
    private val bg = floatArrayOf(1f, 1f)

    init {
        program.setBufferAttribute(
            "aFramePosition",
            GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        val inAspect = inputWidth.toFloat() / inputHeight
        val outAspect = outWidth.toFloat() / outHeight
        if (inAspect > outAspect) {
            fg[0] = 1f; fg[1] = outAspect / inAspect
            bg[0] = outAspect / inAspect; bg[1] = 1f
        } else {
            fg[0] = inAspect / outAspect; fg[1] = 1f
            bg[0] = 1f; bg[1] = inAspect / outAspect
        }
        return Size(outWidth, outHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex= */ 0)
            program.setFloatsUniform("uFg", fg)
            program.setFloatsUniform("uBg", bg)
            program.setFloatsUniform("uColor", rgba)
            program.setFloatUniform("uBlur", if (blur) 1f else 0f)
            program.setFloatUniform("uZoom", framing.zoom)
            program.setFloatsUniform("uPan", floatArrayOf(framing.ndcX, framing.ndcY))
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            program.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    private companion object {
        const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vPos;
            void main() {
              gl_Position = aFramePosition;
              vPos = aFramePosition.xy;
            }
        """

        const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform vec2 uFg;
            uniform vec2 uBg;
            uniform vec4 uColor;
            uniform float uBlur;
            uniform float uZoom;
            uniform vec2 uPan;
            varying vec2 vPos;
            void main() {
              // The picture, resized and moved by the user; the backdrop stays where it is.
              vec2 p = (vPos - uPan) / (uFg * uZoom);
              if (abs(p.x) <= 1.0 && abs(p.y) <= 1.0) {
                gl_FragColor = texture2D(uTexSampler, p * 0.5 + 0.5);
              } else if (uBlur > 0.5) {
                vec2 uv = vPos * uBg * 0.5 + 0.5;
                // 5 x 5 samples over the same area as the earlier 7 x 7 (half as much GPU work
                // on every background pixel of every frame; slow phones could not keep up).
                vec3 sum = vec3(0.0);
                for (int i = -2; i <= 2; i++) {
                  for (int j = -2; j <= 2; j++) {
                    sum += texture2D(uTexSampler, uv + vec2(float(i), float(j)) * 0.036).rgb;
                  }
                }
                gl_FragColor = vec4(sum / 25.0 * 0.7, 1.0);
              } else {
                gl_FragColor = uColor;
              }
            }
        """
    }
}

/**
 * Makes one colour see-through (green screen). Pixels whose colour tone is within [tolerance] of
 * [keyColor] become transparent, with a short soft edge.
 */
@OptIn(UnstableApi::class)
class ChromaKeyEffect(private val keyColor: Int, private val tolerance: Float) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        ChromaKeyProgram(keyColor, tolerance)
}

@OptIn(UnstableApi::class)
private class ChromaKeyProgram(keyColor: Int, private val tolerance: Float) :
    BaseGlShaderProgram(/* useHighPrecisionColorComponents= */ false, /* texturePoolCapacity= */ 1) {

    private val program: GlProgram = try {
        GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }
    private val key = floatArrayOf(
        ((keyColor shr 16) and 0xFF) / 255f,
        ((keyColor shr 8) and 0xFF) / 255f,
        (keyColor and 0xFF) / 255f,
    )

    init {
        program.setBufferAttribute(
            "aFramePosition",
            GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(inputWidth, inputHeight)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex= */ 0)
            program.setFloatsUniform("uKey", key)
            program.setFloatUniform("uTolerance", tolerance.coerceIn(0.02f, 0.6f))
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            program.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    private companion object {
        const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vTex;
            void main() {
              gl_Position = aFramePosition;
              vTex = aFramePosition.xy * 0.5 + 0.5;
            }
        """

        // Compares colour tone (chroma) only, so shadows on the screen are keyed out too.
        const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform vec3 uKey;
            uniform float uTolerance;
            varying vec2 vTex;
            vec2 tone(vec3 c) {
              return vec2(-0.169 * c.r - 0.331 * c.g + 0.5 * c.b, 0.5 * c.r - 0.419 * c.g - 0.081 * c.b);
            }
            void main() {
              vec4 c = texture2D(uTexSampler, vTex);
              float d = distance(tone(c.rgb), tone(uKey));
              float keep = smoothstep(uTolerance, uTolerance + 0.08, d);
              gl_FragColor = vec4(c.rgb * keep, c.a * keep);
            }
        """
    }
}

/** Where and when one video layer is drawn on export (times in composition microseconds). */
class LayerPlacement(
    val startUs: Long,
    val endUs: Long,
    val x: Float,
    val y: Float,
    val opacity: Float,
    val rotation: Float,
    val keyframes: List<Keyframe> = emptyList(),
)

/**
 * Stacks the video layers over the main track. Media3 draws input 0 on top and the last input at
 * the bottom, so the inputs are: 0 a hidden timing track, then the layers (topmost first), then
 * the main track last. Each layer is shown only during its own time range.
 */
@OptIn(UnstableApi::class)
class LayerCompositorSettings(
    private val width: Int,
    private val height: Int,
    private val layers: List<LayerPlacement>,
) : VideoCompositorSettings {
    private val base: OverlaySettings = StaticOverlaySettings.Builder().build()
    private val hidden: OverlaySettings = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
    private val shown: List<OverlaySettings> = layers.map {
        StaticOverlaySettings.Builder()
            .setBackgroundFrameAnchor(it.x.coerceIn(-1f, 1f), it.y.coerceIn(-1f, 1f))
            .setOverlayFrameAnchor(it.x.coerceIn(-1f, 1f), it.y.coerceIn(-1f, 1f))
            .setAlphaScale(it.opacity.coerceIn(0f, 1f))
            .setRotationDegrees(it.rotation)
            .build()
    }

    override fun getOutputSize(inputSizes: List<Size>): Size = Size(width, height)

    override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
        if (inputId == layers.size + 1) return base
        val layer = layers.getOrNull(inputId - 1) ?: return hidden // also hides input 0
        if (presentationTimeUs < layer.startUs || presentationTimeUs >= layer.endUs) return hidden
        if (layer.keyframes.isEmpty()) return shown[inputId - 1]
        // Keyframed layer: work out where it is at this moment.
        val pose = ProjectOps.poseAt(
            layer.keyframes, (presentationTimeUs - layer.startUs) / 1000, layer.keyframes.first()
        )
        val scale = pose.scale.coerceIn(0.05f, 10f)
        return StaticOverlaySettings.Builder()
            .setBackgroundFrameAnchor(pose.x.coerceIn(-1f, 1f), pose.y.coerceIn(-1f, 1f))
            .setOverlayFrameAnchor(pose.x.coerceIn(-1f, 1f), pose.y.coerceIn(-1f, 1f))
            .setScale(scale, scale)
            .setAlphaScale(pose.opacity.coerceIn(0f, 1f))
            .setRotationDegrees(pose.rotation)
            .build()
    }
}

@OptIn(UnstableApi::class)
object EffectFactory {

    private val SEPIA = floatArrayOf(
        0.393f, 0.349f, 0.272f, 0f,
        0.769f, 0.686f, 0.534f, 0f,
        0.189f, 0.168f, 0.131f, 0f,
        0f, 0f, 0f, 1f,
    )

    /** Mirror and rotation. (Size and position in the frame are [framing].) */
    fun geometry(clip: Clip): List<Effect> {
        val out = mutableListOf<Effect>()
        if (clip.rotation % 360 != 0 || clip.flipH) {
            out += ScaleAndRotateTransformation.Builder()
                .setScale(if (clip.flipH) -1f else 1f, 1f)
                .setRotationDegrees(-clip.rotation.toFloat()) // model is clockwise
                .build()
        }
        return out
    }

    /** True when the user has resized or moved the picture inside the frame. */
    fun isFramed(clip: Clip): Boolean =
        kotlin.math.abs(clip.zoom - 1f) > 0.005f || kotlin.math.abs(clip.panX) > 0.001f || kotlin.math.abs(clip.panY) > 0.001f

    /**
     * Resizes and moves the whole fitted frame (export only, after the fit step). Where the
     * picture moves away from an edge, the frame shows black, as in the preview.
     */
    fun framing(clip: Clip): Effect? {
        if (!isFramed(clip)) return null
        val f = ClipFraming.of(clip)
        return MatrixTransformation {
            android.graphics.Matrix().apply {
                setScale(f.zoom, f.zoom)
                postTranslate(f.ndcX, f.ndcY)
            }
        }
    }

    fun color(clip: Clip): List<Effect> {
        val out = mutableListOf<Effect>()
        when (clip.filter) {
            FilterPreset.NONE -> Unit
            FilterPreset.GRAYSCALE -> out += RgbFilter.createGrayscaleFilter()
            FilterPreset.INVERT -> out += RgbFilter.createInvertedFilter()
            FilterPreset.SEPIA -> out += ConstantRgbMatrix(SEPIA)
            FilterPreset.WARM -> out += RgbAdjustment.Builder()
                .setRedScale(1.15f).setBlueScale(0.85f).build()
            FilterPreset.COOL -> out += RgbAdjustment.Builder()
                .setRedScale(0.85f).setBlueScale(1.15f).build()
            FilterPreset.VIVID -> {
                out += HslAdjustment.Builder().adjustSaturation(40f).build()
                out += Contrast(0.15f)
            }
            FilterPreset.FADED -> {
                out += HslAdjustment.Builder().adjustSaturation(-35f).build()
                out += Contrast(-0.15f)
            }
        }
        if (clip.brightness != 0f) out += Brightness(clip.brightness.coerceIn(-1f, 1f))
        if (clip.contrast != 0f) out += Contrast(clip.contrast.coerceIn(-1f, 1f))
        if (clip.saturation != 0f) {
            out += HslAdjustment.Builder()
                .adjustSaturation(clip.saturation.coerceIn(-100f, 100f))
                .build()
        }
        return out
    }

    /** Effects used for the live preview player (rotation + colour only). */
    /** True when the bars around this clip are filled with a colour or blur. */
    fun usesBackground(clip: Clip, project: Project): Boolean =
        !clip.fill && project.background != Background.BLACK

    fun background(project: Project, width: Int, height: Int, clip: Clip? = null): Effect =
        BackgroundFitEffect(
            width, height, project.background == Background.BLUR, project.backgroundColor,
            clip?.let { ClipFraming.of(it) } ?: ClipFraming.NONE,
        )

    fun preview(clip: Clip, project: Project): List<Effect> {
        val out = (geometry(clip) + color(clip)).toMutableList()
        if (usesBackground(clip, project)) {
            val (w, h) = ExportManager.outputSize(project.aspect, 540)
            out += background(project, w, h)
        }
        return out
    }

    /** A string that changes whenever [preview] would return something different. */
    fun previewSignature(clip: Clip, project: Project): String =
        "${clip.rotation % 360}|${clip.filter}|${clip.brightness}|${clip.contrast}|" +
            "${clip.saturation}|${clip.flipH}|" +
            if (usesBackground(clip, project)) {
                "${project.background}|${project.backgroundColor}|${project.aspect}"
            } else "-"

    /** The typeface for a text item: an imported font file, or a system family with its style. */
    fun typeface(item: TextItem): Typeface {
        val style = when {
            item.bold && item.italic -> Typeface.BOLD_ITALIC
            item.bold -> Typeface.BOLD
            item.italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val custom = item.fontPath?.let { runCatching { Typeface.createFromFile(it) }.getOrNull() }
        return if (custom != null) Typeface.create(custom, style)
        else Typeface.create(item.font.family, style)
    }

    /**
     * Renders a text item to a transparent bitmap sized for a frame [frameHeight] pixels tall.
     * The preview and the export both draw this bitmap, so they look the same.
     */
    fun renderText(item: TextItem, frameHeight: Int, visibleChars: Int = Int.MAX_VALUE): Bitmap {
        // A text sticker: the words as plain text, inside the shape drawn around them.
        if (item.frame != com.reelforge.editor.model.TextFrame.NONE) {
            val words = renderText(
                item.copy(frame = com.reelforge.editor.model.TextFrame.NONE, background = false), frameHeight, visibleChars,
            )
            return TextFrames.render(item, words, max(8f, item.size * frameHeight))
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = item.color
            textSize = max(8f, item.size * frameHeight)
            typeface = typeface(item)
            // Lines are placed by hand (see below) so that a partly revealed line does not shift.
            textAlign = Paint.Align.LEFT
            isUnderlineText = item.underline
            letterSpacing = item.letterSpacing.coerceIn(-0.1f, 1f)
            if (item.shadow) {
                val strength = item.shadowStrength.coerceIn(0.2f, 4f)
                setShadowLayer(textSize * 0.08f * strength, 0f, textSize * 0.04f * strength, item.shadowColor)
            }
        }
        val lines = item.text.ifBlank { " " }.split("\n")
        val outlineWidth = paint.textSize * 0.12f * item.outlineWidth.coerceIn(0.2f, 4f)
        // Room around the letters for the box, a thick outline and the glow.
        val pad = paint.textSize * 0.25f +
            (if (item.glow) paint.textSize * 0.3f else 0f) +
            (if (item.outline) (outlineWidth - paint.textSize * 0.12f).coerceAtLeast(0f) / 2f else 0f)
        val lineHeight = paint.fontSpacing * item.lineSpacing.coerceIn(0.5f, 3f)
        val widths = lines.map { paint.measureText(it) }
        val width = ceil(widths.max() + pad * 2).toInt().coerceAtLeast(2)
        val height = ceil(lineHeight * (lines.size - 1) + paint.fontSpacing + pad * 2).toInt().coerceAtLeast(2)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (item.background) {
            val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = item.boxColor }
            val corner = paint.textSize * 0.25f
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), corner, corner, box)
        }
        val glow = if (item.glow) {
            Paint(paint).apply {
                clearShadowLayer()
                color = item.glowColor
                maskFilter = android.graphics.BlurMaskFilter(
                    paint.textSize * 0.22f, android.graphics.BlurMaskFilter.Blur.NORMAL,
                )
            }
        } else null
        val stroke = if (item.outline) {
            Paint(paint).apply {
                clearShadowLayer()
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeWidth = outlineWidth
                color = item.outlineColor
            }
        } else null
        var baseline = pad - paint.fontMetrics.ascent
        var lineStart = 0
        lines.forEachIndexed { index, line ->
            val left = when (item.align) {
                TextAlignH.LEFT -> pad
                TextAlignH.CENTER -> (width - widths[index]) / 2f
                TextAlignH.RIGHT -> width - pad - widths[index]
            }
            // During a reveal only the first [visibleChars] characters are drawn, in their final place.
            val showing = (visibleChars.toLong() - lineStart).coerceIn(0L, line.length.toLong()).toInt()
            val shown = if (showing >= line.length) line else line.substring(0, showing)
            if (shown.isNotEmpty()) {
                if (glow != null) {
                    canvas.drawText(shown, left, baseline, glow)
                    canvas.drawText(shown, left, baseline, glow)
                }
                if (stroke != null) canvas.drawText(shown, left, baseline, stroke)
                canvas.drawText(shown, left, baseline, paint)
            }
            baseline += lineHeight
            lineStart += line.length + 1
        }
        return bitmap
    }
}
