package com.zmf.agent.infra.tts

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 音色显示名的映射与兜底规则。
 *
 * 固定表八项逐条比对。
 * 兜底覆盖四种情形：未知语言、性别缺省、性别取值不认识、名字含连字符。
 * 方言与内置音色的语种名各有一组用例，防止界面再次出现读不懂的名称。
 */
class VoiceNamesTest {

    @Test
    fun `fixed table maps mainland and taiwan voices`() {
        assertEquals("晓晓 · 女声", displayName("zh-CN-XiaoxiaoNeural", "Female"))
        assertEquals("晓伊 · 女声", displayName("zh-CN-XiaoyiNeural", "Female"))
        assertEquals("云健 · 男声", displayName("zh-CN-YunjianNeural", "Male"))
        assertEquals("云希 · 男声", displayName("zh-CN-YunxiNeural", "Male"))
        assertEquals("云夏 · 男声", displayName("zh-CN-YunxiaNeural", "Male"))
        assertEquals("云扬 · 男声", displayName("zh-CN-YunyangNeural", "Male"))
        assertEquals("晓臻 · 女声", displayName("zh-TW-HsiaoChenNeural", "Female"))
        assertEquals("晓雨 · 女声", displayName("zh-TW-HsiaoYuNeural", "Female"))
    }

    @Test
    fun `fixed table keeps its gender when api omits it`() {
        // 表内项以表为准：接口没给性别也显示「女声」
        assertEquals("晓臻 · 女声", displayName("zh-TW-HsiaoChenNeural", ""))
        assertEquals("云扬 · 男声", displayName("zh-CN-YunyangNeural", ""))
    }

    @Test
    fun `dialect voices no longer hit the fixed table`() {
        // 界面不再提供方言音色，固定表也随之撤名：旧选择只能回落到接口名
        assertEquals("liaoning-Xiaobei · 女声", displayName("zh-CN-liaoning-XiaobeiNeural", "Female"))
        assertEquals("shaanxi-Xiaoni · 女声", displayName("zh-CN-shaanxi-XiaoniNeural", "Female"))
    }

    @Test
    fun `unknown locale falls back to name and gender`() {
        assertEquals("Aria · 女声", displayName("en-US-AriaNeural", "Female"))
        assertEquals("Guy · 男声", displayName("en-US-GuyNeural", "Male"))
        assertEquals("HiuMaan · 女声", displayName("zh-HK-HiuMaanNeural", "Female"))
    }

    @Test
    fun `blank or unknown gender omits the suffix`() {
        assertEquals("Aria", displayName("en-US-AriaNeural", ""))
        assertEquals("Aria", displayName("en-US-AriaNeural", "Neutral"))
    }

    @Test
    fun `name field keeps inner hyphens`() {
        assertEquals("Ava-Multilingual · 女声", displayName("en-US-Ava-MultilingualNeural", "female"))
    }

    @Test
    fun `identifier without prefix is used as the name`() {
        assertEquals("Aria", displayName("Aria", ""))
        assertEquals("Aria · 男声", displayName("Aria", "Male"))
    }

    @Test
    fun `system voice names read as simplified traditional and generic`() {
        assertEquals("中文（简体）", systemVoiceName("zh-CN", "中文 (中国)"))
        assertEquals("中文（繁体）", systemVoiceName("zh-TW", "中文 (台灣)"))
        assertEquals("中文（通用）", systemVoiceName("zh", "中文"))
        // 其它中文变体保留代码，港台与方言据此区分
        assertEquals("中文（zh-HK）", systemVoiceName("zh-HK", "中文 (香港)"))
    }

    @Test
    fun `non chinese system voice keeps the system name`() {
        assertEquals("英语 (美国)", systemVoiceName("en-US", "英语 (美国)"))
        // 空 locale 视为系统默认，不套中文标签
        assertEquals("", systemVoiceName("", ""))
    }
}
