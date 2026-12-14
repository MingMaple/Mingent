package com.zmf.agent.feature.chat

import java.net.URLEncoder

/**
 * 浏览器搜索引擎：名称与查询模板（`%s` 处替换为编码后的查询词）。
 *
 * 依据调研 08 §8.4：内置引擎单选列表，地址/搜索输入按「像不像网址」决定走地址还是搜索；
 * 所选引擎落在 [WebBrowserPrefs]，新标签页搜索框、设置页与「搜索或输入网址」弹窗共用。
 */
internal data class WebSearchEngine(val id: String, val name: String, val template: String)

internal object WebSearchEngines {

    /** 内置引擎：对齐 Via 的国内可用面（百度 / 必应 / 谷歌 / DuckDuckGo / 秘塔 AI / 搜狗）。 */
    val builtins: List<WebSearchEngine> = listOf(
        WebSearchEngine("baidu", "百度", "https://www.baidu.com/s?wd=%s"),
        WebSearchEngine("bing", "必应", "https://www.bing.com/search?q=%s"),
        WebSearchEngine("google", "谷歌", "https://www.google.com/search?q=%s"),
        WebSearchEngine("duckduckgo", "DuckDuckGo", "https://duckduckgo.com/?q=%s"),
        WebSearchEngine("metaso", "秘塔 AI", "https://metaso.cn/?q=%s"),
        WebSearchEngine("sogou", "搜狗", "https://www.sogou.com/web?query=%s")
    )

    /** 按 id 取引擎；未知 id 回落到默认（百度）。 */
    fun byId(id: String?): WebSearchEngine =
        builtins.firstOrNull { it.id == id } ?: builtins.first()

    /** 把查询词编码后填入模板；模板缺少 `%s` 时退化为「模板 + 查询词」。 */
    fun searchUrl(engine: WebSearchEngine, query: String): String {
        val encoded = URLEncoder.encode(query, "UTF-8")
        return if (engine.template.contains("%s")) engine.template.replace("%s", encoded)
        else engine.template + encoded
    }

    /**
     * 输入判读：像网址走地址（http/https 补协议），否则用当前引擎搜索。
     *
     * @return 可直接交给浏览器的地址；输入为空时返回 null。
     */
    fun resolve(input: String, engine: WebSearchEngine): String? {
        val text = input.trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) return text
        val looksHost = text.none { it.isWhitespace() } &&
            (text.contains('.') || text.startsWith("localhost") || text.startsWith("127."))
        if (looksHost && !text.contains("://")) {
            val scheme = if (text.startsWith("localhost") || text.startsWith("127.")) "http://" else "https://"
            return scheme + text
        }
        return searchUrl(engine, text)
    }
}
