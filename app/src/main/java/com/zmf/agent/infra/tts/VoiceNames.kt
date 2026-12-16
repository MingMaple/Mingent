package com.zmf.agent.infra.tts

/** 固定音色：中文短名与性别归属；性别一并记在表内，接口缺项时仍能显示完整。 */
private class FixedVoice(val name: String, val gender: String)

/**
 * 中文固定音色的短名表，键为接口返回的 `ShortName`。
 *
 * 大陆六项、台湾两项。辽宁与陕西两项方言不设固定名。
 * 界面不再提供方言音色，留着名字只会让旧选择继续露出来。
 */
private val FIXED_ZH_VOICES: Map<String, FixedVoice> = mapOf(
    "zh-CN-XiaoxiaoNeural" to FixedVoice("晓晓", "女声"),
    "zh-CN-XiaoyiNeural" to FixedVoice("晓伊", "女声"),
    "zh-CN-YunjianNeural" to FixedVoice("云健", "男声"),
    "zh-CN-YunxiNeural" to FixedVoice("云希", "男声"),
    "zh-CN-YunxiaNeural" to FixedVoice("云夏", "男声"),
    "zh-CN-YunyangNeural" to FixedVoice("云扬", "男声"),
    "zh-TW-HsiaoChenNeural" to FixedVoice("晓臻", "女声"),
    "zh-TW-HsiaoYuNeural" to FixedVoice("晓雨", "女声")
)

/** 接口名称的固定后缀，兜底取名时去掉。 */
private const val NEURAL_SUFFIX = "Neural"

/**
 * 音色的界面显示名，统一为「名字 · 性别」。
 *
 * 中文八项取自 [FIXED_ZH_VOICES]，性别以表为准；其余语言从 [shortName] 取名字段，
 * 去掉语言-地区前缀与 `Neural` 后缀。性别取自接口 `Gender`，无法识别时不写。
 * 结果不含 `Online (Natural)` 一类尾巴，可直接放入单行文本。
 */
fun displayName(shortName: String, gender: String): String {
    val id = shortName.trim()
    FIXED_ZH_VOICES[id]?.let { return it.name + " · " + it.gender }
    val name = nameOf(id)
    val genderText = genderText(gender)
    return if (genderText.isEmpty()) name else name + " · " + genderText
}

/**
 * 手机内置音色的界面显示名。
 *
 * 系统只给语种显示名（「中文（繁体）」「中文（中国）」一类），读不出简体还是繁体。
 * 同一台机上还会出现两种写法，这里按 locale 统一成三档：
 * 大陆简体、台湾繁体、不分地区的通用中文。其它中文变体保留代码，便于区分港台与方言。
 * 非中文语种仍用系统给的名称，不自作翻译。
 */
fun systemVoiceName(locale: String, systemName: String): String = when {
    locale.equals("zh-CN", ignoreCase = true) -> "中文（简体）"
    locale.equals("zh-TW", ignoreCase = true) -> "中文（繁体）"
    locale.equals("zh", ignoreCase = true) -> "中文（通用）"
    // 部分引擎按书写系统标注：Hant 为繁体、Hans 为简体，同样是可读名而不是代码
    locale.equals("zh-Hant", ignoreCase = true) -> "中文（繁体）"
    locale.equals("zh-Hans", ignoreCase = true) -> "中文（简体）"
    locale.startsWith("zh", ignoreCase = true) -> "中文（" + locale + "）"
    else -> systemName
}

/**
 * 取名字段：去掉前两段（语言、地区）与 `Neural` 后缀。
 *
 * 名字内部允许含连字符，故只削前缀；削减后为空时回退原始标识，界面不出现空行。
 */
private fun nameOf(shortName: String): String {
    val parts = shortName.split('-')
    val raw = if (parts.size > 2) parts.drop(2).joinToString("-") else parts.last()
    val name = raw.removeSuffix(NEURAL_SUFFIX).trim()
    return name.ifEmpty { shortName }
}

/** 接口性别值转中文；`Female`／`Male` 之外一律不写。 */
private fun genderText(gender: String): String = when (gender.trim().lowercase()) {
    "female" -> "女声"
    "male" -> "男声"
    else -> ""
}
