package com.zmf.agent.feature.chat

/**
 * 网页链接在浏览器内的处理方式。
 *
 * 分类只依据 scheme，不触碰系统能力；真正的唤起动作留给 BrowserHolder。
 */
internal enum class BrowserLinkAction {
    /** 由 WebView 在当前标签内加载。 */
    LOAD_IN_WEBVIEW,

    /** 交给系统，按隐式 Intent 唤起已安装应用。 */
    OPEN_EXTERNAL,

    /** 不加载也不唤起，只记录日志。 */
    BLOCK
}

/**
 * 按 scheme 判定网页链接的处理方式。
 *
 * `http` 与 `https` 留在内置浏览器；`intent` 与其余非保留 scheme 交给系统，
 * 用于网站唤起已安装应用。文件、脚本与本地内容类 scheme 继续阻断：
 * 网页不得借本应用读取私有文件或执行脚本。
 */
internal fun browserLinkAction(raw: String?): BrowserLinkAction {
    val scheme = browserLinkScheme(raw) ?: return BrowserLinkAction.BLOCK
    return when (scheme) {
        "http", "https" -> BrowserLinkAction.LOAD_IN_WEBVIEW
        in BLOCKED_BROWSER_SCHEMES -> BrowserLinkAction.BLOCK
        else -> BrowserLinkAction.OPEN_EXTERNAL
    }
}

/**
 * 取链接 scheme 的小写形式；没有合法 scheme 时返回 null。
 *
 * scheme 只认 ASCII 字母开头，后续可含数字、加号、句点与连字符，与 URI 语法一致。
 */
internal fun browserLinkScheme(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    val colon = value.indexOf(':')
    if (colon <= 0) return null
    val scheme = value.substring(0, colon)
    if (!SCHEME_PATTERN.matches(scheme)) return null
    return scheme.lowercase()
}

private val SCHEME_PATTERN = Regex("[A-Za-z][A-Za-z0-9+.-]*")

/** 继续阻断的本地与脚本类 scheme；不在表中的自定义 scheme 才允许交给系统。 */
private val BLOCKED_BROWSER_SCHEMES = setOf(
    "file",
    "content",
    "javascript",
    "data",
    "blob",
    "about",
    "chrome",
    "view-source"
)
