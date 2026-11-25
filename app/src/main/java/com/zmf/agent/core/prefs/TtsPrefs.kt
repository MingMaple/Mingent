package com.zmf.agent.core.prefs

import android.content.Context

/**
 * 语音朗读的偏好项。
 *
 * 与主题、基准字号共用 "app_prefs" 文件，随整份偏好一起进入备份导出；不新建 JSON 文件，
 * 因此无需登记 `DATA_FILES`。所有键均带默认值，旧版本升级后直接可用。
 */
object TtsPrefs {

    private const val PREFS_NAME = "app_prefs"
    private const val KEY_ENGINE = "tts_engine"
    private const val KEY_EDGE_VOICE = "tts_edge_voice"
    private const val KEY_SYSTEM_VOICE = "tts_system_voice"
    private const val KEY_RATE = "tts_rate"
    private const val KEY_AUTO_SPEAK = "tts_auto_speak"
    private const val KEY_ENABLED = "tts_enabled"
    private const val KEY_WRITE_FOR_SPEECH = "tts_write_for_speech"
    private const val KEY_WRITE_MEMORY = "tts_write_for_speech_memory"
    private const val KEY_AUTO_MEMORY = "tts_auto_speak_memory"

    /** 引擎取值：在线 Edge。 */
    const val ENGINE_EDGE = "edge"

    /** 引擎取值：手机内置。 */
    const val ENGINE_SYSTEM = "system"

    /** 缺省音色：中文女声，音色列表不可用时仍可朗读。 */
    const val DEFAULT_EDGE_VOICE = "zh-CN-XiaoxiaoNeural"

    /** 语速下限。 */
    const val RATE_MIN = 0.5f

    /** 语速上限。 */
    const val RATE_MAX = 3.0f

    /** 缺省语速。 */
    const val RATE_DEFAULT = 1.0f

    /** 朗读总开关的缺省值：默认开启。 */
    const val DEFAULT_ENABLED = true

    /** 「按朗读改写回复」的缺省值：默认关闭。
     *
     * 与朗读总开关分开的理由：注入会改变助手原本的书写方式，用户可能只是想听正常写法的回复。
     * 缺省关闭时，未主动开启的会话不向提示词写入任何书写要求。
     */
    const val DEFAULT_WRITE_FOR_SPEECH = false

    /** 「自动朗读新回复」的缺省值：默认关闭。 */
    const val DEFAULT_AUTO_SPEAK = false

    /** 两个子开关的取值组合，供总开关的记忆与恢复使用。 */
    data class ChildSwitches(val writeForSpeech: Boolean, val autoSpeak: Boolean) {
        companion object {
            /** 两个子开关各自的缺省值：总开关首次开启时按此恢复。 */
            val DEFAULTS = ChildSwitches(DEFAULT_WRITE_FOR_SPEECH, DEFAULT_AUTO_SPEAK)
        }
    }

    /**
     * 总开关切换后两个子开关的取值，以及需要写入记忆的那一份。
     *
     * 关闭总开关时两个子开关一律置为 false，当前值同时写进记忆；
     * 开启总开关时按记忆恢复，没有记忆（旧数据或首次开启）时按各自缺省值。
     * 纯函数：不读写偏好，便于单测覆盖「关→记→开→恢复」与「未记忆回默认」。
     */
    fun resolveMasterSwitch(
        enable: Boolean,
        current: ChildSwitches,
        remembered: ChildSwitches?
    ): MasterSwitchResult = if (enable) {
        MasterSwitchResult(remembered ?: ChildSwitches.DEFAULTS, remembered)
    } else {
        MasterSwitchResult(ChildSwitches(false, false), current)
    }

    /** [resolveMasterSwitch] 的结果：子开关新值与需要保存的记忆（无需更新记忆时为 null）。 */
    data class MasterSwitchResult(val children: ChildSwitches, val memory: ChildSwitches?)

    /** 读取引擎种类；未设置或取值不识别时回落在线引擎。 */
    fun loadEngine(context: Context): String {
        val saved = prefs(context).getString(KEY_ENGINE, null)
        return if (saved == ENGINE_SYSTEM) ENGINE_SYSTEM else ENGINE_EDGE
    }

    /** 写入引擎种类。 */
    fun saveEngine(context: Context, engine: String) {
        prefs(context).edit().putString(KEY_ENGINE, engine).apply()
    }

    /** 读取在线音色 id；空值回落 [DEFAULT_EDGE_VOICE]。 */
    fun loadEdgeVoice(context: Context): String =
        prefs(context).getString(KEY_EDGE_VOICE, null)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_EDGE_VOICE

    /** 写入在线音色 id。 */
    fun saveEdgeVoice(context: Context, voiceId: String) {
        prefs(context).edit().putString(KEY_EDGE_VOICE, voiceId).apply()
    }

    /** 读取系统引擎音色 id；空串表示使用引擎默认音色。 */
    fun loadSystemVoice(context: Context): String =
        prefs(context).getString(KEY_SYSTEM_VOICE, "").orEmpty()

    /** 写入系统引擎音色 id。 */
    fun saveSystemVoice(context: Context, voiceId: String) {
        prefs(context).edit().putString(KEY_SYSTEM_VOICE, voiceId).apply()
    }

    /** 读取语速倍率，越界值收敛到 [RATE_MIN]–[RATE_MAX]。 */
    fun loadRate(context: Context): Float =
        prefs(context).getFloat(KEY_RATE, RATE_DEFAULT).coerceIn(RATE_MIN, RATE_MAX)

    /** 写入语速倍率。 */
    fun saveRate(context: Context, rate: Float) {
        prefs(context).edit().putFloat(KEY_RATE, rate.coerceIn(RATE_MIN, RATE_MAX)).apply()
    }

    /** 语音朗读总开关：关闭后气泡上的朗读入口与朗读条一并隐藏，正在朗读的也停下。默认开启。 */
    fun loadEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    /** 写入总开关（不处理子开关；设置页应改用 [setEnabled]）。 */
    fun saveEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /**
     * 切换总开关，并同步两个子开关与它们的记忆。
     *
     * 关闭时把两个子开关的当前值记进记忆键并置 false；开启时按记忆恢复。
     * 记忆缺失时按各自缺省值恢复，因此旧版本数据直接升级不会出现空状态。
     *
     * @return 两个子开关切换后的取值，供界面同步本地状态。
     */
    fun setEnabled(context: Context, enabled: Boolean): ChildSwitches {
        val result = resolveMasterSwitch(
            enable = enabled,
            current = ChildSwitches(loadWriteForSpeech(context), loadAutoSpeak(context)),
            remembered = loadChildMemory(context)
        )
        val edit = prefs(context).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putBoolean(KEY_WRITE_FOR_SPEECH, result.children.writeForSpeech)
            .putBoolean(KEY_AUTO_SPEAK, result.children.autoSpeak)
        result.memory?.let {
            edit.putBoolean(KEY_WRITE_MEMORY, it.writeForSpeech)
                .putBoolean(KEY_AUTO_MEMORY, it.autoSpeak)
        }
        edit.apply()
        return result.children
    }

    /** 读取两个子开关的记忆；从未关闭过总开关或旧数据没有该键时返回 null。 */
    fun loadChildMemory(context: Context): ChildSwitches? {
        val p = prefs(context)
        if (!p.contains(KEY_WRITE_MEMORY) && !p.contains(KEY_AUTO_MEMORY)) return null
        return ChildSwitches(
            p.getBoolean(KEY_WRITE_MEMORY, DEFAULT_WRITE_FOR_SPEECH),
            p.getBoolean(KEY_AUTO_MEMORY, DEFAULT_AUTO_SPEAK)
        )
    }

    /**
     * 「按朗读改写回复」：为 true 时向提示词注入适合朗读的书写要求，默认关闭。
     *
     * 它只决定提示词是否注入，不影响朗读本身：关闭后朗读照常进行，回复保持平常的写法。
     */
    fun loadWriteForSpeech(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WRITE_FOR_SPEECH, DEFAULT_WRITE_FOR_SPEECH)

    /** 写入「按朗读改写回复」。 */
    fun saveWriteForSpeech(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WRITE_FOR_SPEECH, enabled).apply()
    }

    /** 是否在回合结束后自动朗读最新回复，默认关闭。 */
    fun loadAutoSpeak(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SPEAK, DEFAULT_AUTO_SPEAK)

    /** 写入自动朗读开关。 */
    fun saveAutoSpeak(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SPEAK, enabled).apply()
    }

    /** 音色展示名：语速与音色在界面上的唯一取词处，避免各页各写一套。 */
    fun engineLabel(engine: String): String =
        if (engine == ENGINE_SYSTEM) "手机内置" else "在线 Edge"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
