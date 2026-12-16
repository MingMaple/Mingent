package com.zmf.agent.infra.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread
import java.io.File

/** 日志标签，与两个引擎共用同一检索口径。 */
private const val TAG = "MingentTts"

/**
 * 朗读音频的本地播放器。
 *
 * 一个实例服务整次朗读：切段只做 reset 与换数据源，音频焦点也只申请一次。
 * 逐段释放重建会让段边界出现可听空档，并让来电等打断后的恢复变得不可靠。
 * 分句、队列与降级由上层处理。实例非线程安全，全部方法须在主线程调用。
 */
class TtsPlayer {

    /** 暂停的起因，决定焦点回来时是否自动续播。 */
    private enum class PauseCause {
        /** 用户点击的暂停：只有用户再次点击才继续。 */
        USER,
        /** 焦点被来电、导航等暂时占用：焦点归还后自动继续。 */
        TRANSIENT,
        /** 焦点被永久拿走：留在暂停态，交给用户决定。 */
        PERMANENT
    }

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        onFocusChange(change)
    }

    private var player: MediaPlayer? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var hasFocus = false
    private var paused = false
    private var pauseCause: PauseCause? = null
    private var completion: (() -> Unit)? = null
    private var errorHandler: (() -> Unit)? = null
    private var interruptedHandler: ((transient: Boolean) -> Unit)? = null
    private var resumedHandler: (() -> Unit)? = null

    /**
     * 播放一个本地音频文件，播完回调 [onComplete]。
     *
     * 同一实例连续播放多段时复用底层 [MediaPlayer] 与音频焦点，切段只重设数据源。
     * 焦点申请被拒时仍继续播放，避免用户点击后没有任何反应。
     *
     * [onError] 在解码失败或文件损坏时回调：调用方据此结束本段，而不是一直等待完成。
     * [onInterrupted] 在音频焦点被拿走时回调，播放器已自行暂停，参数表示是否为暂时丢失。
     * [onResumed] 仅在暂时丢失后自动续播时回调，供上层把暂停态同步回播放态。
     */
    @MainThread
    fun play(
        context: Context,
        file: File,
        onComplete: () -> Unit,
        onError: (() -> Unit)? = null,
        onInterrupted: ((transient: Boolean) -> Unit)? = null,
        onResumed: (() -> Unit)? = null
    ) {
        completion = onComplete
        errorHandler = onError
        interruptedHandler = onInterrupted
        resumedHandler = onResumed
        paused = false
        pauseCause = null
        if (!hasFocus) {
            val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (manager != null) requestFocus(manager)
        }
        val mediaPlayer = player ?: MediaPlayer().also { player = it }
        try {
            // reset 作废上一段的数据源与监听，播放器本身继续沿用
            mediaPlayer.reset()
            mediaPlayer.setAudioAttributes(attributes)
            mediaPlayer.setDataSource(file.absolutePath)
            // 准备完成时若处于暂停（焦点在准备期间丢失），不自动出声
            mediaPlayer.setOnPreparedListener { if (!paused) it.start() }
            mediaPlayer.setOnCompletionListener { onPlaybackFinished() }
            mediaPlayer.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "播放失败：what=" + what + " extra=" + extra)
                val handler = errorHandler
                release()
                handler?.invoke()
                true
            }
            mediaPlayer.prepareAsync()
        } catch (e: Exception) {
            Log.w(TAG, "播放准备失败：" + e.javaClass.simpleName)
            val handler = errorHandler
            release()
            handler?.invoke()
        }
    }

    /** 用户暂停；焦点暂时丢失引起的暂停另走 [PauseCause.TRANSIENT]，两者不混用。 */
    @MainThread
    fun pause() {
        pauseInternal(PauseCause.USER)
    }

    /** 从暂停处继续；无论因何暂停，用户或焦点事件都能走这里恢复。 */
    @MainThread
    fun resume() {
        val mediaPlayer = player ?: return
        if (!paused) return
        // 先清暂停标记再 start：尚在准备中时 start 会抛错，交给 onPrepared 接续
        paused = false
        pauseCause = null
        try {
            mediaPlayer.start()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "继续播放失败：" + e.javaClass.simpleName)
        }
    }

    /** 停止播放并释放底层资源，不再回调完成。 */
    @MainThread
    fun stop() {
        release()
    }

    /** 释放播放器与音频焦点；重复调用无副作用，停止与读完都由上层调用。 */
    @MainThread
    fun release() {
        completion = null
        errorHandler = null
        interruptedHandler = null
        resumedHandler = null
        paused = false
        pauseCause = null
        player?.let { mediaPlayer ->
            runCatching { if (mediaPlayer.isPlaying) mediaPlayer.stop() }
            runCatching { mediaPlayer.reset() }
            runCatching { mediaPlayer.release() }
        }
        player = null
        abandonFocus()
    }

    /** 当前播放位置（毫秒）；没有播放器或状态不在允许范围时返回 0。 */
    @get:MainThread
    val positionMs: Int
        get() = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)

    /** 当前音频总时长（毫秒）；尚未准备完成时返回 0。 */
    @get:MainThread
    val durationMs: Int
        get() = runCatching { player?.duration ?: 0 }.getOrDefault(0)

    /** 申请音频焦点：同一份请求对象复用，避免打断后重复注册监听。 */
    private fun requestFocus(manager: AudioManager) {
        audioManager = manager
        val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(focusListener, Handler(Looper.getMainLooper()))
            .build()
            .also { focusRequest = it }
        hasFocus = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!hasFocus) Log.i(TAG, "音频焦点未授予，仍按用户操作播放")
    }

    private fun abandonFocus() {
        val manager = audioManager
        val request = focusRequest
        if (manager != null && request != null) {
            runCatching { manager.abandonAudioFocusRequest(request) }
        }
        audioManager = null
        focusRequest = null
        hasFocus = false
    }

    /**
     * 焦点变化：暂时丢失只暂停，焦点归还后自动续播；永久丢失停在暂停态。
     *
     * 自动续播只认 [PauseCause.TRANSIENT]：用户手动暂停与永久丢失都不会被自动打断。
     */
    private fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                // 永久丢失不会再有 GAIN，撤掉请求，下一次播放重新申请
                pauseInternal(PauseCause.PERMANENT)
                abandonFocus()
                interruptedHandler?.invoke(false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // 朗读不压低音量继续：语音被别的音源盖住等于没读
                hasFocus = false
                pauseInternal(PauseCause.TRANSIENT)
                interruptedHandler?.invoke(true)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                resumeIfTransient()
            }
            else -> Unit
        }
    }

    /** 只在「暂时丢失」造成的暂停上续播，并通知上层把状态改回播放中。 */
    private fun resumeIfTransient() {
        if (!paused || pauseCause != PauseCause.TRANSIENT) return
        resume()
        resumedHandler?.invoke()
    }

    /** 统一的暂停实现：先记起因与状态，再视播放状态决定是否真的调 pause。 */
    private fun pauseInternal(cause: PauseCause) {
        if (paused) return
        paused = true
        pauseCause = cause
        val mediaPlayer = player ?: return
        try {
            if (mediaPlayer.isPlaying) mediaPlayer.pause()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "暂停失败：" + e.javaClass.simpleName)
        }
    }

    /** 一段播完：只清回调，不释放播放器与焦点，下一段直接 reset 复用。 */
    private fun onPlaybackFinished() {
        val callback = completion
        completion = null
        errorHandler = null
        interruptedHandler = null
        resumedHandler = null
        paused = false
        pauseCause = null
        callback?.invoke()
    }
}
