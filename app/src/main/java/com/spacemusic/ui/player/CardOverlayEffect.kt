package com.spacemusic.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/**
 * Lays the picture [frame] answers with over every frame of the video, blended
 * as Android's own canvas blends it, so a card looks in the export as it does
 * in the preview.
 *
 * Media3's `OverlayEffect` does not. An Android bitmap holds colour already
 * multiplied by its alpha, and that effect multiplies by the alpha once more:
 * white at 45% came out as a dark grey at 45%, so the words waiting to be sung
 * all but vanished and the panel's light veil darkened what it lay on.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class CardOverlayEffect(
    /** The card at a moment of the video, in μs. The same bitmap may be redrawn and returned again. */
    private val frame: (presentationTimeUs: Long) -> Bitmap,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        CardOverlayProgram(useHdr, frame)
}

@androidx.annotation.OptIn(UnstableApi::class)
private class CardOverlayProgram(
    useHdr: Boolean,
    private val frame: (Long) -> Bitmap,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {
    private val program: GlProgram
    private var texture = 0
    private var uploaded: Bitmap? = null
    private var generation = 0

    init {
        try {
            program = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            program.setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int) = Size(inputWidth, inputHeight)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            val card = frame(presentationTimeUs)
            // Redrawing a bitmap in place changes its generation, not the bitmap.
            if (card !== uploaded || card.generationId != generation) {
                if (texture == 0) texture = GlUtil.generateTexture()
                GlUtil.setTexture(texture, card)
                uploaded = card
                generation = card.generationId
            }
            program.use()
            program.setSamplerTexIdUniform("uVideo", inputTexId, 0)
            program.setSamplerTexIdUniform("uCard", texture, 1)
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            program.delete()
            if (texture != 0) GlUtil.deleteTexture(texture)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }
}

/** A bitmap's first row is its top, a texture's its bottom: the card is read upside down. */
private const val VERTEX_SHADER = """
attribute vec4 aFramePosition;
varying vec2 vVideoAt;
varying vec2 vCardAt;
void main() {
  gl_Position = aFramePosition;
  vVideoAt = aFramePosition.xy * 0.5 + 0.5;
  vCardAt = vec2(vVideoAt.x, 1.0 - vVideoAt.y);
}
"""

private const val FRAGMENT_SHADER = """
precision highp float;
uniform sampler2D uVideo;
uniform sampler2D uCard;
varying vec2 vVideoAt;
varying vec2 vCardAt;
void main() {
  vec4 video = texture2D(uVideo, vVideoAt);
  vec4 card = texture2D(uCard, vCardAt);
  gl_FragColor = vec4(card.rgb + video.rgb * (1.0 - card.a), card.a + video.a * (1.0 - card.a));
}
"""
