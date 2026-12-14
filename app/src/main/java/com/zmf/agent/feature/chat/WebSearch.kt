package com.zmf.agent.feature.chat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.URLEncoder

/**
 * 浏览器搜索引擎：名称与查询模板（`%s` 处替换为编码后的查询词）。
 *
 * 依据调研 08 §8.4：内置引擎单选列表，地址/搜索输入按「像不像网址」决定走地址还是搜索；
 * 所选引擎落在 [WebBrowserPrefs]，新标签页搜索框、设置页与「搜索或输入网址」弹窗共用。
 * 第二轮追加自定义引擎：用户填名称与模板（必须含 `%s`），存 [WebBrowserPrefs]。
 */
internal data class WebSearchEngine(val id: String, val name: String, val template: String)

/** 自定义搜索引擎的 JSON 编解码；坏条目丢弃，不影响其余引擎。 */
internal object CustomEngineCodec {
    fun encode(engines: List<WebSearchEngine>): String {
        val array = org.json.JSONArray()
        engines.forEach {
            array.put(
                org.json.JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("template", it.template)
            )
        }
        return array.toString()
    }

    fun decode(raw: String?): List<WebSearchEngine> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = org.json.JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                val template = obj.optString("template").trim()
                if (!id.startsWith(CUSTOM_ID_PREFIX) || name.isEmpty() || template.isEmpty()) {
                    return@mapNotNull null
                }
                WebSearchEngine(id, name, template)
            }
        }.getOrDefault(emptyList())
    }

    const val CUSTOM_ID_PREFIX = "custom-"
}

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

    /**
     * 自定义引擎变更计数：设置页增删引擎后自增，引擎菜单与选择列表据此重读。
     *
     * 不落盘，只作 Compose 的重组信号；真值在 [WebBrowserPrefs.customEngines]。
     */
    var version by mutableStateOf(0)
        private set

    /** 目录发生变更（自定义引擎增删）时调用。 */
    fun bump() {
        version++
    }

    /** 全部可选引擎：内置在前，自定义在后。 */
    fun all(context: Context): List<WebSearchEngine> = builtins + WebBrowserPrefs.customEngines(context)

    /** 按 id 取内置引擎；未知 id 回落到默认（百度）。 */
    fun byId(id: String?): WebSearchEngine =
        builtins.firstOrNull { it.id == id } ?: builtins.first()

    /** 按 id 取引擎（含自定义）；未知 id 回落到默认（百度）。 */
    fun byId(context: Context, id: String?): WebSearchEngine =
        all(context).firstOrNull { it.id == id } ?: builtins.first()

    /** 校验自定义引擎名称；合法返回 null，不合法返回给用户看的说明。 */
    fun validateCustomName(name: String): String? {
        val text = name.trim()
        return when {
            text.isEmpty() -> "填写引擎名称"
            text.length > 16 -> "名称不超过 16 个字"
            else -> null
        }
    }

    /** 校验自定义引擎模板；合法返回 null，不合法返回给用户看的说明。 */
    fun validateTemplate(template: String): String? {
        val text = template.trim()
        return when {
            text.isEmpty() -> "填写搜索地址模板"
            !text.startsWith("http://") && !text.startsWith("https://") -> "模板需以 http:// 或 https:// 开头"
            !text.contains("%s") -> "模板需包含 %s，它会替换为搜索词"
            text.any { it.isWhitespace() } -> "模板不能包含空格"
            else -> null
        }
    }

    /** 新增自定义引擎：生成 id、追加到末尾并落盘；名称或模板不合法返回 null。 */
    fun addCustom(context: Context, name: String, template: String): WebSearchEngine? {
        if (validateCustomName(name) != null || validateTemplate(template) != null) return null
        val current = WebBrowserPrefs.customEngines(context)
        var id = CustomEngineCodec.CUSTOM_ID_PREFIX + System.currentTimeMillis()
        while (current.any { it.id == id }) id += "x"
        val engine = WebSearchEngine(id, name.trim(), template.trim())
        WebBrowserPrefs.setCustomEngines(context, current + engine)
        return engine
    }

    /** 删除一个自定义引擎，返回删除前的整张表（供撤销写回）；不在表内返回 null。 */
    fun removeCustom(context: Context, id: String): List<WebSearchEngine>? {
        val current = WebBrowserPrefs.customEngines(context)
        if (current.none { it.id == id }) return null
        WebBrowserPrefs.setCustomEngines(context, current.filterNot { it.id == id })
        return current
    }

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
