package com.zmf.agent.infra.tts

import android.content.Context
import java.io.File

/** 朗读引擎的种类：在线 Edge 合成与手机内置语音引擎。 */
enum class TtsEngineKind {

    /** 微软 Edge「大声朗读」的在线端点，需要联网。 */
    EDGE,

    /** 手机内置的 `TextToSpeech`，离线可用性取决于厂商语音数据。 */
    SYSTEM
}

/** 一个可选音色；[label] 为界面展示名，[id] 为引擎侧标识。 */
data class TtsVoice(
    val engine: TtsEngineKind,
    val id: String,
    val label: String,
    val locale: String,
    val gender: String = ""
)

/** 合成失败的分类，决定提示文案与是否降级到系统引擎。 */
enum class TtsFailure {

    /** 网络不可达或连接中断。 */
    NETWORK,

    /** 端点拒绝了请求（校验失败、限流或服务变更）。 */
    REJECTED,

    /** 文本没有可朗读的内容，或超出单段上限。 */
    CONTENT,

    /** 引擎自身不可用（未安装语音数据、初始化失败）。 */
    UNAVAILABLE
}

/** 朗读链路的统一异常：携带分类，界面据此提示与降级。 */
class TtsException(
    val failure: TtsFailure,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * 朗读引擎的统一出口。
 *
 * 两个实现（[EdgeTtsClient]、[SystemTtsEngine]）都只负责「把一段文本合成为本地音频文件」，
 * 播放、分段与队列由上层统一处理：这样暂停、停止、锁屏续听与通知栏控制只需一套实现。
 */
interface TtsEngine {

    val kind: TtsEngineKind

    /**
     * 拉取可用音色。
     *
     * 在线引擎按语言分组返回，系统引擎返回本机已装语音数据；失败抛 [TtsException]，
     * 调用方保留上一次结果，不得因列表失败阻断朗读。
     */
    suspend fun voices(context: Context): List<TtsVoice>

    /**
     * 把一段文本合成为音频文件。
     *
     * [rate] 为语速倍率（0.5–2.0，1.0 为原速）；[target] 为输出文件路径，由调用方负责目录与清理。
     * 同一段文本重复合成应覆盖 [target]，不得追加。
     */
    suspend fun synthesize(
        context: Context,
        text: String,
        voice: TtsVoice,
        rate: Float,
        target: File
    ): File

    /** 释放引擎持有的资源；之后再次使用需重新创建实例。 */
    fun release()
}
