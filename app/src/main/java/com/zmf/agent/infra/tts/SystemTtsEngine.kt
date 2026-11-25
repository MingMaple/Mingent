package com.zmf.agent.infra.tts

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 单段字符上限，与在线引擎的字节上限取齐，分句可共用一套。 */
private const val MAX_TEXT_CHARS = 3500

private const val MIN_RATE = 0.5f
private const val MAX_RATE = 2.0f

/**
 * 手机内置 `TextToSpeech` 的封装。
 *
 * 初始化异步且依赖厂商引擎，失败归为 [TtsFailure.UNAVAILABLE]。
 * 引擎实例按需创建，[release] 之后可重建；引擎调用只由上层串行发起。
 */
class SystemTtsEngine : TtsEngine {

    override val kind: TtsEngineKind = TtsEngineKind.SYSTEM

    @Volatile
    private var engine: TextToSpeech? = null

    /**
     * 列出本机已装语音数据。
     *
     * 未装语音数据的音色会被厂商引擎一并列出，这里按特征位过滤；
     * 列表为空不视为错误，界面自行提示去系统设置下载。
     */
    override suspend fun voices(context: Context): List<TtsVoice> {
        val tts = obtain(context)
        val available = tts.voices ?: emptySet()
        val notInstalled = TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED
        return available
            .filter { it.features?.contains(notInstalled) != true }
            .map { voice ->
                // 厂商引擎的 voice.name 常只是语言代码（如「zh」），多语种会重名；
                // id 因此拼上 locale 保证唯一，否则选择列表会把它们当成同一条。
                val tag = voice.locale.toLanguageTag()
                val display = voice.locale.getDisplayName(Locale.SIMPLIFIED_CHINESE)
                val label = systemVoiceName(tag, if (display.isBlank()) voice.name else display)
                TtsVoice(
                    engine = TtsEngineKind.SYSTEM,
                    id = voice.name + "@" + tag,
                    label = label,
                    locale = tag
                )
            }
    }

    /**
     * 合成为 WAV 文件。
     *
     * 语种不支持或引擎拒绝请求时归为 [TtsFailure.UNAVAILABLE]；
     * 文本超限归为 [TtsFailure.CONTENT]，由上层重新分句。
     */
    override suspend fun synthesize(
        context: Context,
        text: String,
        voice: TtsVoice,
        rate: Float,
        target: File
    ): File {
        val content = text.trim()
        if (content.isEmpty()) {
            throw TtsException(TtsFailure.CONTENT, "没有可朗读的文本")
        }
        val limit = minOf(TextToSpeech.getMaxSpeechInputLength(), MAX_TEXT_CHARS)
        if (content.length > limit) {
            throw TtsException(TtsFailure.CONTENT, "单段文本超出系统引擎上限")
        }
        val tts = obtain(context)
        target.parentFile?.mkdirs()
        if (target.exists()) target.delete()
        val utteranceId = "mingent-tts-" + System.nanoTime()
        suspendCancellableCoroutine<Unit> { continuation ->
            try {
                configure(tts, voice, rate)
            } catch (e: TtsException) {
                continuation.resumeWithException(e)
                return@suspendCancellableCoroutine
            }
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(utteranceId: String?) {
                    if (continuation.isActive) continuation.resume(Unit)
                }

                /** 旧签名仍被部分厂商引擎回调，保留同一失败口径。 */
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onError(utteranceId: String?) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            TtsException(TtsFailure.UNAVAILABLE, "系统语音引擎合成失败")
                        )
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            TtsException(
                                TtsFailure.UNAVAILABLE,
                                "系统语音引擎合成失败（" + errorCode + "）"
                            )
                        )
                    }
                }
            })
            continuation.invokeOnCancellation { runCatching { tts.stop() } }
            val result = tts.synthesizeToFile(content, Bundle(), target, utteranceId)
            if (result != TextToSpeech.SUCCESS && continuation.isActive) {
                continuation.resumeWithException(
                    TtsException(TtsFailure.UNAVAILABLE, "系统语音引擎拒绝了合成请求")
                )
            }
        }
        return target
    }

    /** 停止朗读并释放引擎；重复调用无副作用。 */
    override fun release() {
        val current = engine ?: return
        engine = null
        runCatching { current.stop() }
        runCatching { current.shutdown() }
    }

    /** 按需创建引擎；初始化回调经主线程调度，不阻塞调用协程所在的线程。 */
    private suspend fun obtain(context: Context): TextToSpeech {
        engine?.let { return it }
        val appContext = context.applicationContext
        val created = withContext(Dispatchers.Main.immediate) {
            engine ?: create(appContext).also { engine = it }
        }
        return created
    }

    /**
     * 创建引擎并等待初始化回调。
     *
     * 少数厂商引擎会在构造调用内同步投递回调，此时引擎实例尚未赋值；
     * 因此回调先把状态记下来，等实例就位后再统一结算，避免误判为「引擎不可用」。
     */
    private suspend fun create(context: Context): TextToSpeech =
        suspendCancellableCoroutine { continuation ->
            val holder = arrayOfNulls<TextToSpeech>(1)
            var settled = false
            var earlyStatus: Int? = null
            fun settle(engine: TextToSpeech?, status: Int) {
                if (settled) return
                settled = true
                if (engine == null) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            TtsException(TtsFailure.UNAVAILABLE, "系统语音引擎不可用")
                        )
                    }
                    return
                }
                if (status == TextToSpeech.SUCCESS) {
                    if (continuation.isActive) continuation.resume(engine)
                } else {
                    runCatching { engine.shutdown() }
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            TtsException(TtsFailure.UNAVAILABLE, "系统语音引擎不可用")
                        )
                    }
                }
            }
            val listener = TextToSpeech.OnInitListener { status ->
                val engine = holder[0]
                if (engine == null) earlyStatus = status else settle(engine, status)
            }
            val engine = TextToSpeech(context, listener)
            holder[0] = engine
            earlyStatus?.let { settle(engine, it) }
            continuation.invokeOnCancellation { runCatching { engine.shutdown() } }
        }

    /** 应用语速、语种与音色；厂商引擎拒绝音色设置时保留默认音色。 */
    private fun configure(tts: TextToSpeech, voice: TtsVoice, rate: Float) {
        tts.setSpeechRate(rate.coerceIn(MIN_RATE, MAX_RATE))
        tts.setPitch(1f)
        if (voice.locale.isNotBlank()) {
            val locale = Locale.forLanguageTag(voice.locale)
            if (tts.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE) {
                throw TtsException(TtsFailure.UNAVAILABLE, "系统语音引擎缺少该语种的数据")
            }
        }
        // id 形如「name@locale」，与 voices() 的生成口径一致；同名的多语种音色据此区分
        val match = tts.voices?.firstOrNull {
            it.name + "@" + it.locale.toLanguageTag() == voice.id
        }
        if (match != null) {
            runCatching { tts.voice = match }
        }
    }
}
