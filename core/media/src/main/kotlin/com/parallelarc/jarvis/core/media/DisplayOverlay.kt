package com.parallelarc.jarvis.core.media

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Basic track geometry extracted from a video file to tell POV camera clips apart from 600×600 Display screen clips. */
internal data class VideoTrackMeta(
    val width: Int,
    val height: Int,
    val hasAudio: Boolean,
)

/** Normalized top-down rectangle `[left, top, right, bottom]` inside `[0, 1]` where the square waveguide HUD sits. */
internal data class HudRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    fun toFloatArray(): FloatArray = floatArrayOf(left, top, right, bottom)
}

/** True when a track matches Meta Ray-Ban Display's silent 600×600 (or 608×600 macroblock-padded) in-lens screen recording. */
internal fun isDisplayScreenFormat(meta: VideoTrackMeta): Boolean =
    meta.width in 600..608 && meta.height == 600 && !meta.hasAudio

/**
 * Given the larger candidate ([mainMeta]) and smaller candidate ([secondaryMeta]) from a dual-video capture,
 * returns true if the two files should be swapped so the POV camera stays the background and the 600×600 screen
 * video stays the overlay.
 */
internal fun shouldSwapDualVideoRoles(mainMeta: VideoTrackMeta?, secondaryMeta: VideoTrackMeta?): Boolean {
    if (mainMeta == null || secondaryMeta == null) return false
    return isDisplayScreenFormat(mainMeta) && !isDisplayScreenFormat(secondaryMeta)
}

/**
 * Size the square HUD from the shorter side so portrait and landscape leave the same
 * margin around the display. Keep the sightline slightly below the frame center.
 */
internal fun computeHudRect(outWidth: Int, outHeight: Int): HudRect {
    require(outWidth > 0 && outHeight > 0) { "invalid output size ${outWidth}x$outHeight" }
    val side = minOf(outWidth, outHeight) * HUD_SHORT_SIDE_SHARE
    val fracW = (side / outWidth).coerceIn(0.1f, 0.96f)
    val fracH = (side / outHeight).coerceIn(0.1f, 0.96f)
    val cx = HUD_CENTER_X.coerceIn(fracW / 2f, 1f - fracW / 2f)
    val cy = HUD_CENTER_Y.coerceIn(fracH / 2f, 1f - fracH / 2f)
    return HudRect(
        left = cx - fracW / 2f,
        top = cy - fracH / 2f,
        right = cx + fracW / 2f,
        bottom = cy + fracH / 2f,
    )
}

/**
 * Normalizes the display track's starting timestamp: zero-based MP4 tracks keep authentic wake-up offsets up to 60 s,
 * while an un-zeroed monotonic clock (> 60 s) is rebased to its first sample.
 */
internal fun computeDisplayBaseUs(firstSamplePtsUs: Long): Long =
    if (firstSamplePtsUs > MAX_WAKE_OFFSET_US) firstSamplePtsUs else 0L

/** Crops H.264 608-pixel macroblock padding back to the 600-pixel active waveguide width when the bitstream omitted crop metadata. */
internal fun computeDisplayCropX(activeWidth: Int, activeHeight: Int): Float =
    if (activeWidth == 608 && activeHeight == 600) 600f / 608f else 1f

/** Inspects a video file's first video track dimensions and whether it carries an audio track, or null if unreadable. */
internal fun probeVideoTrack(file: File): VideoTrackMeta? {
    if (!file.isFile || file.length() <= 0L) return null
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(file.path)
        var width = 0
        var height = 0
        var hasVideo = false
        var hasAudio = false
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            when {
                mime.startsWith("video/") && !hasVideo -> {
                    hasVideo = true
                    width = activeDimension(fmt, MediaFormat.KEY_WIDTH, "crop-left", "crop-right")
                    height = activeDimension(fmt, MediaFormat.KEY_HEIGHT, "crop-top", "crop-bottom")
                }
                mime.startsWith("audio/") -> hasAudio = true
            }
        }
        if (hasVideo && width > 0 && height > 0) VideoTrackMeta(width, height, hasAudio) else null
    } catch (_: Exception) {
        null
    } finally {
        extractor.release()
    }
}

private fun activeDimension(format: MediaFormat, sizeKey: String, minCropKey: String, maxCropKey: String): Int {
    if (format.containsKey(minCropKey) && format.containsKey(maxCropKey)) {
        val span = format.getInteger(maxCropKey) - format.getInteger(minCropKey) + 1
        if (span > 0) return span
    }
    return if (format.containsKey(sizeKey)) format.getInteger(sizeKey) else 0
}

/**
 * Composites Meta Ray-Ban Display's separate 600×600 waveguide screen recording onto the POV camera video in a single
 * GPU pass. The rounded backing dims the scene uniformly. Bright HUD graphics remain legible
 * independently of that tint. When the display sleeps the camera continues unobscured.
 */
@OptIn(UnstableApi::class)
internal class DisplayOverlayEffect(private val displayFile: File) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = try {
        DisplayOverlayProgram(displayFile, useHdr)
    } catch (e: Exception) {
        throw VideoFrameProcessingException(e)
    }
}

@OptIn(UnstableApi::class)
private class DisplayOverlayProgram(
    displayFile: File,
    useHdr: Boolean,
) : BaseGlShaderProgram(useHdr, 1) {

    private val program = GlProgram(VERTEX, FRAGMENT).apply {
        setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
    }
    private val hudTexId = createExternalTexture()
    private val decoder = DisplayVideoDecoder(displayFile, hudTexId)
    private val hudTransform = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var hudRect = computeHudRect(1, 1).toFloatArray()
    private var mainBaseUs: Long? = null

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        hudRect = computeHudRect(inputWidth, inputHeight).toFloatArray()
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            val base = mainBaseUs ?: presentationTimeUs.also { mainBaseUs = it }
            val targetUs = (presentationTimeUs - base).coerceAtLeast(0L)
            val hasHud = decoder.advanceTo(targetUs, hudTransform)

            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setSamplerTexIdUniform("uHudSampler", hudTexId, 1)
            program.setFloatsUniform("uHudRect", hudRect)
            program.setFloatsUniform("uHudTransform", hudTransform)
            program.setFloatUniform("uHudCropX", decoder.cropX)
            program.setFloatUniform("uHasHud", if (hasHud) 1f else 0f)
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        runCatching { decoder.release() }
        runCatching { GLES20.glDeleteTextures(1, intArrayOf(hudTexId), 0) }
        try {
            program.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    private companion object {
        fun createExternalTexture(): Int {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            val id = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
            GlUtil.checkGlError()
            return id
        }

        const val VERTEX = """
#extension GL_OES_EGL_image_external : require
precision highp float;
attribute vec4 aFramePosition;
uniform samplerExternalOES uHudSampler;
uniform mat4 uHudTransform;
uniform float uHudCropX;
uniform float uHasHud;
varying vec2 vTexSamplingCoord;
varying float vDisplayVisibility;

// The four vertices make the same frame-wide decision. Probe the active display only,
// without reading pixels back to the CPU or applying a separate key to each fragment.
float displayVisibility() {
  if (uHasHud < 0.5) return 0.0;
  float peak = 0.0;
  for (int y = 0; y < 50; ++y) {
    for (int x = 0; x < 50; ++x) {
      // Stagger the 12px tiles so a thin line cannot fall between whole rows of probes.
      vec2 tile = vec2(float(x), float(y));
      vec2 uv = (tile * 12.0 + mod(tile.yx * vec2(5.0, 7.0), 12.0) + 0.5) / 600.0;
      vec2 coord = (uHudTransform * vec4(uv.x * uHudCropX, uv.y, 0.0, 1.0)).xy;
      vec3 c = texture2D(uHudSampler, coord).rgb;
      peak = max(peak, max(c.r, max(c.g, c.b)));
      if (peak >= 0.10) return 1.0;
    }
  }
  return smoothstep(0.05, 0.10, peak);
}

void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
  vDisplayVisibility = displayVisibility();
}
"""

        const val FRAGMENT = """
#extension GL_OES_EGL_image_external : require
precision highp float;
uniform sampler2D uTexSampler;
uniform samplerExternalOES uHudSampler;
uniform vec4 uHudRect;
uniform mat4 uHudTransform;
uniform float uHudCropX;
varying float vDisplayVisibility;
varying vec2 vTexSamplingCoord;

const float BACKDROP_OPACITY = 0.44;

// Local UVs span the active 600x600 display, before uHudCropX removes any codec padding.
const float HALF_TEXEL = 0.5 / 600.0;

float roundedSquareMask(vec2 uv, float radius) {
  vec2 centered = abs(uv - vec2(0.5)) - vec2(0.5 - radius);
  float dist = length(max(centered, 0.0)) + min(max(centered.x, centered.y), 0.0) - radius;
  return 1.0 - smoothstep(-0.004, 0.004, dist);
}

vec3 sampleHud(vec2 uv) {
  // Clamp to pixel centers so bilinear filtering never pulls in the padded column at x=600.
  vec2 clamped = clamp(uv, HALF_TEXEL, 1.0 - HALF_TEXEL);
  vec4 hudCoord = uHudTransform * vec4(clamped.x * uHudCropX, 1.0 - clamped.y, 0.0, 1.0);
  return texture2D(uHudSampler, clamp(hudCoord.xy, 0.0, 1.0)).rgb;
}

void main() {
  vec4 bg = texture2D(uTexSampler, vTexSamplingCoord);
  if (vDisplayVisibility <= 0.0) {
    gl_FragColor = bg;
    return;
  }
  vec2 topDown = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
  if (topDown.x < uHudRect.x || topDown.x > uHudRect.z || topDown.y < uHudRect.y || topDown.y > uHudRect.w) {
    gl_FragColor = bg;
    return;
  }
  vec2 local = (topDown - uHudRect.xy) / (uHudRect.zw - uHudRect.xy);
  float cornerMask = roundedSquareMask(local, 0.045);
  if (cornerMask <= 0.001) {
    gl_FragColor = bg;
    return;
  }

  // External YUV decoders can return slightly negative RGB around black and saturated
  // edges. A fractional power of a negative value is undefined on the GPU.
  vec3 rgb = max(sampleHud(local), vec3(0.0001));
  vec3 hud = min(pow(rgb, vec3(0.78)) * 1.12, vec3(1.0));
  // Keep the camera visible through black. Reserve the same headroom in each
  // channel for the display so colored icons stay saturated over a bright scene.
  vec3 backdrop = bg.rgb * (1.0 - BACKDROP_OPACITY);
  vec3 light = hud * 0.94;
  float peak = max(light.r, max(light.g, light.b));
  vec3 panel = light + backdrop * (1.0 - peak);
  gl_FragColor = vec4(mix(bg.rgb, panel, vDisplayVisibility * cornerMask), bg.a);
}
"""
    }
}

/**
 * Step-forward H.264 decoder for the sparse VFR 600×600 Display recording track, synced to the POV frame clock on
 * Transformer's GL thread. Uses a dedicated callback thread for [SurfaceTexture.OnFrameAvailableListener] so waiting
 * for a rendered frame never deadlocks the GL thread.
 */
private class DisplayVideoDecoder(
    displayFile: File,
    texId: Int,
) {
    private data class PendingFrame(val bufferIndex: Int, val ptsUs: Long)

    private val callbackThread = HandlerThread("display-overlay-st").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)
    private val surfaceTexture = SurfaceTexture(texId)
    private val surface = Surface(surfaceTexture)
    private val extractor = MediaExtractor()
    private val codec: MediaCodec?
    private val bufferInfo = MediaCodec.BufferInfo()
    private val frameLock = ReentrantLock()
    private val frameReady = frameLock.newCondition()

    private var frameAvailable = false
    private var inputEos = false
    private var outputEos = false
    private var hasLatchedFrame = false
    private var displayBaseUs: Long? = null
    private var pending: PendingFrame? = null

    @Volatile
    var cropX: Float = 1f
        private set

    init {
        surfaceTexture.setOnFrameAvailableListener(
            {
                frameLock.withLock {
                    frameAvailable = true
                    frameReady.signalAll()
                }
            },
            callbackHandler,
        )
        var createdCodec: MediaCodec? = null
        try {
            extractor.setDataSource(displayFile.path)
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) {
                    trackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (trackIndex >= 0 && trackFormat != null) {
                extractor.selectTrack(trackIndex)
                val w = activeDimension(trackFormat, MediaFormat.KEY_WIDTH, "crop-left", "crop-right")
                val h = activeDimension(trackFormat, MediaFormat.KEY_HEIGHT, "crop-top", "crop-bottom")
                cropX = computeDisplayCropX(w, h)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
                createdCodec = MediaCodec.createDecoderByType(mime).apply {
                    configure(trackFormat, surface, null, 0)
                    start()
                }
            } else {
                outputEos = true
            }
        } catch (e: Exception) {
            runCatching { createdCodec?.release() }
            release()
            throw e
        }
        codec = createdCodec
    }

    /**
     * Advances the display texture up to [targetUs] (relative to the POV video start) and updates [transformMatrix].
     * Returns true once at least one display frame has been latched (holding the last frame across VFR gaps and EOS).
     */
    fun advanceTo(targetUs: Long, transformMatrix: FloatArray): Boolean {
        val decoder = codec ?: return false
        while (true) {
            val next = pending ?: decodeNext(decoder)?.also { pending = it } ?: break
            val base = displayBaseUs ?: computeDisplayBaseUs(next.ptsUs).also { displayBaseUs = it }
            val relativePtsUs = (next.ptsUs - base).coerceAtLeast(0L)
            if (relativePtsUs > targetUs) break
            pending = null
            renderFrame(decoder, next.bufferIndex, transformMatrix)
            hasLatchedFrame = true
        }
        return hasLatchedFrame
    }

    private fun decodeNext(decoder: MediaCodec): PendingFrame? {
        if (outputEos) return null
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(DECODE_TIMEOUT_SEC)
        while (!outputEos && System.nanoTime() < deadlineNs) {
            if (!inputEos) {
                val inIndex = decoder.dequeueInputBuffer(DEQUEUE_WAIT_US)
                if (inIndex >= 0) {
                    val buf = decoder.getInputBuffer(inIndex)
                    val sampleSize = if (buf != null) extractor.readSampleData(buf, 0) else -1
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEos = true
                    } else {
                        val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                        val codecFlags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        decoder.queueInputBuffer(inIndex, 0, sampleSize, ptsUs, codecFlags)
                        extractor.advance()
                    }
                }
            }
            val outIndex = decoder.dequeueOutputBuffer(bufferInfo, DEQUEUE_WAIT_US)
            when {
                outIndex >= 0 -> {
                    val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (bufferInfo.size > 0) {
                        if (eos) outputEos = true
                        return PendingFrame(outIndex, bufferInfo.presentationTimeUs)
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                    if (eos) {
                        outputEos = true
                        return null
                    }
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = decoder.outputFormat
                    val w = activeDimension(fmt, MediaFormat.KEY_WIDTH, "crop-left", "crop-right")
                    val h = activeDimension(fmt, MediaFormat.KEY_HEIGHT, "crop-top", "crop-bottom")
                    cropX = computeDisplayCropX(w, h)
                }
            }
        }
        outputEos = true
        return null
    }

    private fun renderFrame(decoder: MediaCodec, bufferIndex: Int, transformMatrix: FloatArray) {
        frameLock.withLock { frameAvailable = false }
        decoder.releaseOutputBuffer(bufferIndex, true)
        val arrived = frameLock.withLock {
            var remainingNs = TimeUnit.MILLISECONDS.toNanos(FRAME_WAIT_MS)
            while (!frameAvailable && remainingNs > 0L) {
                remainingNs = frameReady.awaitNanos(remainingNs)
            }
            frameAvailable
        }
        if (arrived) {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(transformMatrix)
        }
    }

    fun release() {
        pending?.let { p -> runCatching { codec?.releaseOutputBuffer(p.bufferIndex, false) } }
        pending = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { extractor.release() }
        runCatching { surface.release() }
        runCatching { surfaceTexture.release() }
        callbackThread.quitSafely()
    }

    private companion object {
        const val DEQUEUE_WAIT_US = 10_000L
        const val DECODE_TIMEOUT_SEC = 10L
        const val FRAME_WAIT_MS = 500L
    }
}

private const val HUD_SHORT_SIDE_SHARE = 0.54f
private const val HUD_CENTER_X = 0.50f
private const val HUD_CENTER_Y = 0.52f
private const val MAX_WAKE_OFFSET_US = 60_000_000L
