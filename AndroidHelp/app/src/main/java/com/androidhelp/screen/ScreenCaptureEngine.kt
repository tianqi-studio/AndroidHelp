package com.androidhelp.screen

import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Display
import android.view.Surface
import com.androidhelp.log.LogRepository
import com.androidhelp.protocol.BinaryFlags
import com.androidhelp.protocol.BinaryType
import com.androidhelp.protocol.ErrorCode
import com.androidhelp.protocol.ProtocolException
import com.androidhelp.protocol.ScreenStartedPayload
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.roundToInt

/** 一次投屏会话的编码参数（已解析并夹取到合法范围）。 */
data class ScreenCaptureParams(
    /** original | 1080p | 720p */
    val scale: String,
    /** bps */
    val bitRate: Int,
    /** fps */
    val frameRate: Int,
)

/**
 * 投屏采集 + H.264 硬编码引擎（单次会话生命周期对象）。
 *
 * 管线：MediaProjection → VirtualDisplay（直接输出到 MediaCodec 的输入 Surface，不经过 ImageReader）
 *       → MediaCodec 异步回调取码流 → Listener.onFrame（由 ScreenSessionManager 打成二进制帧发送）。
 *
 * 关键约束（Android 14+）：
 *  - 调用方必须先启动 mediaProjection 类型的前台服务并 startForeground()，再调用本类的 start()；
 *  - 同一个 MediaProjection 令牌只调用一次 createVirtualDisplay()；
 *  - 旋转/尺寸变化不重新创建 VirtualDisplay，而是 VirtualDisplay.resize() + setSurface(新编码器 Surface)；
 *  - stop() 或系统停止回调会彻底释放 MediaCodec / Surface / VirtualDisplay / MediaProjection。
 */
class ScreenCaptureEngine(
    context: Context,
    private val log: LogRepository,
    val streamId: Int,
    private val params: ScreenCaptureParams,
    private val listener: Listener,
) {
    interface Listener {
        /** 编码输出：type 为 BinaryType.SCREEN_CODEC_CONFIG 或 SCREEN_FRAME；payload 已按协议组装 */
        fun onFrame(type: Int, flags: Int, payload: ByteArray)

        /** 旋转/尺寸变化并重建编码管线后回调 */
        fun onConfigChanged(width: Int, height: Int, rotation: Int, bitRate: Int, frameRate: Int)

        /** 系统/用户停止了 MediaProjection（如从系统状态栏停止共享）；引擎已释放全部资源 */
        fun onStoppedBySystem(message: String?)

        /** 编码器或管线内部错误；引擎已释放全部资源 */
        fun onError(code: String, message: String)
    }

    private val appContext = context.applicationContext
    private val displayManager: DisplayManager? = appContext.getSystemService(DisplayManager::class.java)
    private val densityDpi: Int = appContext.resources.displayMetrics.densityDpi

    private val handlerThread = HandlerThread("ah-screen-engine").apply { start() }
    private val handler = Handler(handlerThread.looper)

    private val running = AtomicBoolean(false)

    @Volatile private var projection: MediaProjection? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var inputSurface: Surface? = null

    @Volatile private var realWidth = 0
    @Volatile private var realHeight = 0
    @Volatile private var currentWidth = 0
    @Volatile private var currentHeight = 0
    @Volatile private var currentRotation = 0
    @Volatile private var lastCsd: ByteArray? = null

    private data class DisplayInfo(val width: Int, val height: Int, val rotation: Int)

    // ------------------------------------------------------------------
    // 启动 / 停止
    // ------------------------------------------------------------------

    /**
     * 建立投屏管线（阻塞调用，应在 IO 线程执行）。
     * 失败会抛出 [ProtocolException]（code 为 E_SCREEN_PERMISSION_REQUIRED / E_ENCODER_ERROR / E_SCREEN_UNAVAILABLE）。
     */
    fun start(resultCode: Int, data: Intent): ScreenStartedPayload {
        val mpm = appContext.getSystemService(MediaProjectionManager::class.java)
            ?: throw ProtocolException(ErrorCode.SCREEN_UNAVAILABLE, "系统不支持 MediaProjectionManager")
        val mp: MediaProjection = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (e: SecurityException) {
            throw ProtocolException(
                ErrorCode.SCREEN_PERMISSION_REQUIRED,
                "投屏授权无效或已被使用（Android 14+ 每次授权只能用于一次投屏），请在 App 中重新授权：${e.message}",
            )
        } ?: throw ProtocolException(ErrorCode.SCREEN_PERMISSION_REQUIRED, "获取 MediaProjection 失败：授权令牌可能已失效，请重新授权")
        projection = mp
        running.set(true)
        try {
            // Android 14+ 必须在 createVirtualDisplay 之前注册回调
            mp.registerCallback(projectionCallback, handler)

            val info = readDisplayInfo()
            realWidth = info.width
            realHeight = info.height
            currentRotation = info.rotation

            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val caps = runCatching {
                c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
            }.getOrNull()
            val (w, h) = computeSize(realWidth, realHeight, params.scale, caps)
            configureEncoder(c, w, h, params.bitRate, params.frameRate)
            val surface = c.createInputSurface()
            c.start()
            codec = c
            inputSurface = surface
            currentWidth = w
            currentHeight = h

            val vd = mp.createVirtualDisplay(
                "AndroidHelp-Screen",
                w,
                h,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                handler,
            ) ?: throw ProtocolException(ErrorCode.SCREEN_UNAVAILABLE, "createVirtualDisplay 返回 null")
            virtualDisplay = vd
            displayManager?.registerDisplayListener(displayListener, handler)

            log.i(
                TAG,
                "投屏管线已建立：streamId=$streamId ${w}x${h}@${params.frameRate}fps ${params.bitRate / 1000}kbps " +
                    "（scale=${params.scale}，物理屏幕 ${realWidth}x${realHeight} rot=${currentRotation}）",
            )
            return ScreenStartedPayload(
                streamId = streamId,
                width = w,
                height = h,
                bitRate = params.bitRate,
                frameRate = params.frameRate,
                codec = "h264",
                rotation = currentRotation,
            )
        } catch (e: Exception) {
            running.set(false)
            releaseAll()
            handlerThread.quitSafely()
            throw when (e) {
                is ProtocolException -> e
                is SecurityException -> ProtocolException(
                    ErrorCode.SCREEN_PERMISSION_REQUIRED,
                    "没有投屏权限：${e.message ?: "请重新授权"}",
                )
                else -> ProtocolException(
                    ErrorCode.ENCODER_ERROR,
                    "初始化投屏管线失败：${e.message ?: e.javaClass.simpleName}",
                )
            }
        }
    }

    /** 控制端请求关键帧（重新同步帧）。 */
    fun requestKeyFrame() {
        handler.post {
            if (!running.get()) return@post
            val c = codec ?: return@post
            try {
                c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                log.d(TAG, "已向编码器请求关键帧")
            } catch (e: Exception) {
                log.w(TAG, "请求关键帧失败：${e.message}")
            }
        }
    }

    /**
     * 主动停止并释放全部资源（阻塞直到释放完成，最多等 3 秒）。
     * 若引擎已经因系统停止/错误自行释放，则本方法直接返回。
     */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        if (Looper.myLooper() == handlerThread.looper) {
            releaseAll()
            handlerThread.quitSafely()
            return
        }
        val latch = CountDownLatch(1)
        val posted = handler.post {
            runCatching { releaseAll() }
            latch.countDown()
            handlerThread.quitSafely()
        }
        if (posted) {
            latch.await(3, TimeUnit.SECONDS)
        } else {
            handlerThread.quitSafely()
        }
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private fun configureEncoder(codec: MediaCodec, width: Int, height: Int, bitRate: Int, frameRate: Int) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        }
        codec.setCallback(codecCallback, handler)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    private fun readDisplayInfo(): DisplayInfo {
        val display: Display? = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val point = Point()
        if (display != null) {
            @Suppress("DEPRECATION")
            display.getRealSize(point)
        }
        var w = point.x
        var h = point.y
        if (w <= 0 || h <= 0) {
            val m = appContext.resources.displayMetrics
            w = m.widthPixels
            h = m.heightPixels
        }
        return DisplayInfo(
            width = w.coerceAtLeast(2),
            height = h.coerceAtLeast(2),
            rotation = display?.rotation ?: Surface.ROTATION_0,
        )
    }

    /**
     * 目标采集尺寸：
     *  - original：原始分辨率；
     *  - 1080p：短边不超过 1080；720p：短边不超过 720（不放大）；
     *  - 对齐到编码器要求的宽高对齐值，并夹取到编码器支持的范围；若编码器仍不支持则逐步缩小。
     */
    private fun computeSize(realW: Int, realH: Int, scale: String, caps: MediaCodecInfo.VideoCapabilities?): Pair<Int, Int> {
        val shortSide = min(realW, realH).coerceAtLeast(1)
        val limit = when (scale) {
            "1080p" -> 1080
            "720p" -> 720
            else -> shortSide
        }
        val factor = min(1.0, limit.toDouble() / shortSide)
        var w = (realW * factor).roundToInt().coerceAtLeast(2)
        var h = (realH * factor).roundToInt().coerceAtLeast(2)
        val wa = caps?.widthAlignment?.takeIf { it > 0 } ?: 2
        val ha = caps?.heightAlignment?.takeIf { it > 0 } ?: 2
        w = ((w / wa) * wa).coerceAtLeast(wa)
        h = ((h / ha) * ha).coerceAtLeast(ha)
        if (caps != null) {
            val wr = caps.supportedWidths
            val hr = caps.supportedHeights
            w = w.coerceIn(wr.lower, min(wr.upper, 4096))
            h = h.coerceIn(hr.lower, min(hr.upper, 4096))
            w = ((w / wa) * wa).coerceAtLeast(wa)
            h = ((h / ha) * ha).coerceAtLeast(ha)
            var tries = 0
            while (tries < 24 && w > wa && h > ha && !caps.isSizeSupported(w, h)) {
                w = (((w * 9) / 10) / wa) * wa
                h = (((h * 9) / 10) / ha) * ha
                tries++
            }
            if (w <= 0) w = wa
            if (h <= 0) h = ha
        }
        return w to h
    }

    private fun releaseAll() {
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        val vd = virtualDisplay
        val c = codec
        val s = inputSurface
        val mp = projection
        virtualDisplay = null
        codec = null
        inputSurface = null
        projection = null
        lastCsd = null

        if (vd != null) {
            runCatching { vd.setSurface(null) }
            runCatching { vd.release() }
        }
        if (c != null) {
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        if (s != null) runCatching { s.release() }
        if (mp != null) {
            runCatching { mp.unregisterCallback(projectionCallback) }
            runCatching { mp.stop() }
        }
        log.d(TAG, "投屏资源已释放（streamId=$streamId）")
    }

    private fun handleInternalError(code: String, message: String) {
        log.e(TAG, message)
        if (running.compareAndSet(true, false)) {
            runCatching { releaseAll() }
            handlerThread.quitSafely()
            listener.onError(code, message)
        }
    }

    // ------------------------------------------------------------------
    // 回调（全部运行在 handlerThread 上）
    // ------------------------------------------------------------------

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            log.i(TAG, "系统回调：MediaProjection 已停止（用户从系统界面停止共享或令牌失效）")
            if (running.compareAndSet(true, false)) {
                runCatching { releaseAll() }
                handlerThread.quitSafely()
                listener.onStoppedBySystem("系统或用户停止了屏幕共享")
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !running.get()) return
            val info = readDisplayInfo()
            if (info.width == realWidth && info.height == realHeight && info.rotation == currentRotation) return
            log.i(
                TAG,
                "屏幕变化：${realWidth}x${realHeight} rot=$currentRotation → ${info.width}x${info.height} rot=${info.rotation}，重建编码管线",
            )
            try {
                restartPipeline(info)
            } catch (e: Exception) {
                handleInternalError(ErrorCode.ENCODER_ERROR, "屏幕旋转/尺寸变化后重建投屏管线失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** 旋转/尺寸变化：不重新 createVirtualDisplay，只释放旧编码器后 resize + setSurface(新 Surface)。 */
    private fun restartPipeline(info: DisplayInfo) {
        val vd = virtualDisplay ?: throw IllegalStateException("VirtualDisplay 已释放")
        val oldCodec = codec
        val oldSurface = inputSurface
        codec = null
        inputSurface = null
        runCatching { vd.setSurface(null) }
        if (oldCodec != null) {
            runCatching { oldCodec.stop() }
            runCatching { oldCodec.release() }
        }
        if (oldSurface != null) runCatching { oldSurface.release() }

        val newCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val caps = runCatching {
            newCodec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
        }.getOrNull()
        val (w, h) = computeSize(info.width, info.height, params.scale, caps)
        configureEncoder(newCodec, w, h, params.bitRate, params.frameRate)
        val surface = newCodec.createInputSurface()
        newCodec.start()

        realWidth = info.width
        realHeight = info.height
        currentRotation = info.rotation
        currentWidth = w
        currentHeight = h
        lastCsd = null
        codec = newCodec
        inputSurface = surface

        vd.resize(w, h, densityDpi)
        vd.setSurface(surface)
        listener.onConfigChanged(w, h, info.rotation, params.bitRate, params.frameRate)
    }

    private val codecCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            // Surface 输入模式下不会回调此方法
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (!running.get()) {
                runCatching { codec.releaseOutputBuffer(index, false) }
                return
            }
            try {
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (isConfig) {
                    val csd = copyOutputBuffer(codec, index, info)
                    codec.releaseOutputBuffer(index, false)
                    if (csd != null && csd.isNotEmpty()) {
                        lastCsd = csd
                        listener.onFrame(BinaryType.SCREEN_CODEC_CONFIG, 0, csd)
                    }
                    return
                }
                if (info.size > 0) {
                    val data = copyOutputBuffer(codec, index, info)
                    codec.releaseOutputBuffer(index, false)
                    if (data != null && data.isNotEmpty()) {
                        val payload = ByteArray(8 + data.size)
                        ByteBuffer.wrap(payload, 0, 8).order(ByteOrder.BIG_ENDIAN).putLong(info.presentationTimeUs)
                        System.arraycopy(data, 0, payload, 8, data.size)
                        val flags = if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) BinaryFlags.KEYFRAME else 0
                        listener.onFrame(BinaryType.SCREEN_FRAME, flags, payload)
                    }
                } else {
                    codec.releaseOutputBuffer(index, false)
                }
            } catch (e: Exception) {
                log.w(TAG, "处理编码输出缓冲区异常：${e.message}")
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            handleInternalError(ErrorCode.ENCODER_ERROR, "MediaCodec 编码器错误：${e.message ?: "errorCode=${e.errorCode}"}")
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            // 部分编码器只通过输出格式的 csd-0 返回 SPS/PPS（不单独产出 CODEC_CONFIG 缓冲），这里兼容处理
            val csdBuffer = format.getByteBuffer("csd-0") ?: return
            val bytes = ByteArray(csdBuffer.remaining())
            csdBuffer.get(bytes)
            val prev = lastCsd
            if (bytes.isNotEmpty() && (prev == null || !bytes.contentEquals(prev))) {
                lastCsd = bytes
                listener.onFrame(BinaryType.SCREEN_CODEC_CONFIG, 0, bytes)
            }
            log.d(TAG, "编码输出格式已确定：$format")
        }
    }

    private fun copyOutputBuffer(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo): ByteArray? {
        if (info.size <= 0) return null
        val buf = codec.getOutputBuffer(index) ?: return null
        val start = info.offset.coerceAtLeast(0)
        if (start >= buf.capacity()) return null
        val size = min(info.size, buf.capacity() - start)
        buf.position(start)
        buf.limit(start + size)
        val out = ByteArray(size)
        buf.get(out)
        return out
    }

    companion object {
        private const val TAG = "ScreenEngine"
    }
}