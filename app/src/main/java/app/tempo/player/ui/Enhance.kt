package app.tempo.player.ui

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.LanczosResample
import androidx.media3.effect.Presentation
import kotlin.math.min

/**
 * Picture enhancement, a beta: pictures smaller than full HD are drawn by the graphics chip
 * instead of going straight from the decoder to the screen, so that they can be enlarged with a
 * better filter than the device's own and have their edges sharpened.
 *
 * It cannot add detail that the provider did not send; it makes what is there look crisper. It
 * costs graphics work for every picture, which is why it is off unless asked for, is only used
 * in the full-screen player, and is given up as soon as pictures start being dropped.
 */
@OptIn(UnstableApi::class)
object Enhance {
    const val OFF = 0
    /** Edges are sharpened at the size the picture arrives in; the cheaper of the two. */
    const val SHARPEN = 1
    /** The picture is enlarged to the screen first, then sharpened at that size. */
    const val UPSCALE = 2

    /** Pictures this tall or wide are full HD already and are left as they are. */
    private const val FULL_HEIGHT = 1080
    private const val FULL_WIDTH = 1920

    /**
     * What is done to a picture: enlarged to fit [width] × [height] when those are not 0, then
     * sharpened by [sharpness] (0 gentle to 1 strong), then pulled out of shape to fill
     * [fillWidth] × [fillHeight] when those are not 0.
     */
    data class Plan(val width: Int, val height: Int, val sharpness: Float, val fillWidth: Int = 0, val fillHeight: Int = 0)

    fun name(mode: Int) = when (mode) {
        SHARPEN -> "Sharpen"
        UPSCALE -> "Upscale and sharpen"
        else -> "Off"
    }

    /**
     * The most this device has shown it can do since the app was started: lowered a step each
     * time enhancement makes it drop pictures, and put back when a mode is chosen by hand.
     */
    var ceiling = UPSCALE

    /** What is used when [setting] is asked for. */
    fun mode(setting: Int) = min(setting.coerceIn(OFF, UPSCALE), ceiling)

    /** For the player's menu, where there is room for a word. */
    fun short(mode: Int) = when (mode) {
        SHARPEN -> "Sharpen"
        UPSCALE -> "Upscale"
        else -> "Off"
    }

    /**
     * @param videoWidth the size the stream is sent in
     * @param screenWidth the size of the area the picture is shown in
     * @param stretch the picture is to fill that area whatever its shape. A picture drawn by
     *   the graphics chip keeps its shape inside the area unless told otherwise here.
     * @return null when the picture is to be left alone
     */
    fun plan(mode: Int, videoWidth: Int, videoHeight: Int, screenWidth: Int, screenHeight: Int, stretch: Boolean = false): Plan? {
        if (mode != SHARPEN && mode != UPSCALE) return null
        if (videoWidth <= 0 || videoHeight <= 0) return null
        if (videoHeight >= FULL_HEIGHT || videoWidth >= FULL_WIDTH) return null
        // Never more than full HD: that is what the screen of a TV stick is drawn at, and four
        // times the work for 4K is more than their graphics chips have to give.
        val width = min(screenWidth, FULL_WIDTH)
        val height = min(screenHeight, FULL_HEIGHT)
        val larger = if (width <= 0 || height <= 0) 0f else min(width / videoWidth.toFloat(), height / videoHeight.toFloat())
        // Enlarging by a few per cent is not worth a pass of its own.
        val fillWidth = if (stretch && screenWidth > 0 && screenHeight > 0) screenWidth else 0
        val fillHeight = if (fillWidth > 0) screenHeight else 0
        if (mode == SHARPEN || larger < 1.15f) return Plan(0, 0, 0.6f, fillWidth, fillHeight)
        // An enlarged picture is softer and takes more sharpening.
        return Plan(width, height, 0.8f, fillWidth, fillHeight)
    }

    fun effects(plan: Plan?): List<Effect> {
        if (plan == null) return emptyList()
        val list = ArrayList<Effect>()
        if (plan.width > 0 && plan.height > 0) list += LanczosResample.scaleToFit(plan.width, plan.height)
        list += Sharpen(plan.sharpness)
        if (plan.fillWidth > 0 && plan.fillHeight > 0) {
            list += Presentation.createForWidthAndHeight(plan.fillWidth, plan.fillHeight, Presentation.LAYOUT_STRETCH_TO_FIT)
        }
        return list
    }

    /**
     * Whether the device is failing to keep up, going by the pictures shown and dropped over
     * some seconds. A few dropped as a stream starts are normal.
     */
    fun tooSlow(shown: Int, dropped: Int) = dropped >= 12 && dropped * 8 > shown + dropped

    /**
     * Whether to give it up after a stretch that was [tooSlow]. One such stretch can be the
     * device doing something else for a moment, so it takes two in a row, or one in which more
     * pictures were dropped than shown.
     */
    fun givesUp(shown: Int, dropped: Int, slowBefore: Boolean) =
        tooSlow(shown, dropped) && (slowBefore || dropped > shown)

    // Channels and titles found to need the route straight to the screen (full HD, HDR,
    // interlaced). Kept while the app runs, so that each is only started twice the first time.
    private val leftAlone = HashSet<String>()

    fun leaveAlone(key: String) {
        leftAlone += key
    }

    fun isLeftAlone(key: String) = key in leftAlone

    fun describe(mode: Int, plan: Plan?) = when {
        mode == OFF -> "Off"
        plan == null -> "On, not needed for this picture"
        plan.width > 0 -> "Enlarged to fit ${plan.width}×${plan.height}, then sharpened"
        else -> "Sharpened"
    }
}

/**
 * Sharpens edges by an amount that depends on the contrast already there, so that flat areas and
 * edges that are sharp already are left alone and compression blocks are not turned into a grid.
 * The arithmetic is that of AMD's FidelityFX Contrast Adaptive Sharpening (MIT licence), in its
 * five-sample form.
 */
@UnstableApi
class Sharpen(val sharpness: Float) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = SharpenProgram(sharpness, useHdr)
}

@UnstableApi
private class SharpenProgram(sharpness: Float, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
    private val program: GlProgram = try {
        GlProgram(VERTEX, FRAGMENT)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }

    init {
        // The whole picture: a rectangle from -1 to 1 both ways.
        program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        program.setFloatUniform("uSharpness", sharpness.coerceIn(0f, 1f))
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        program.setFloatsUniform("uTexel", floatArrayOf(1f / inputWidth, 1f / inputHeight))
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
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
        const val VERTEX = """#version 100
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

        // One pixel of a full HD picture is too small a step for medium precision.
        const val FRAGMENT = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec2 uTexel;
uniform float uSharpness;
varying vec2 vTexSamplingCoord;
void main() {
  vec4 here = texture2D(uTexSampler, vTexSamplingCoord);
  vec3 c = here.rgb;
  vec3 n = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, -uTexel.y)).rgb;
  vec3 s = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, uTexel.y)).rgb;
  vec3 w = texture2D(uTexSampler, vTexSamplingCoord + vec2(-uTexel.x, 0.0)).rgb;
  vec3 e = texture2D(uTexSampler, vTexSamplingCoord + vec2(uTexel.x, 0.0)).rgb;
  vec3 lowest = min(c, min(min(n, s), min(w, e)));
  vec3 highest = max(c, max(max(n, s), max(w, e)));
  // Room left before black or white: where there is little, little is added.
  vec3 room = sqrt(clamp(min(lowest, 1.0 - highest) / max(highest, vec3(0.0001)), 0.0, 1.0));
  vec3 weight = room * (-1.0 / mix(8.0, 5.0, uSharpness));
  vec3 sharp = (c + (n + s + w + e) * weight) / (1.0 + 4.0 * weight);
  gl_FragColor = vec4(clamp(sharp, 0.0, 1.0), here.a);
}
"""
    }
}
