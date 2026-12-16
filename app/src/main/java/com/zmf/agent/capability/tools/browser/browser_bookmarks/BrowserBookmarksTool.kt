package com.zmf.agent.capability.tools.browser.browser_bookmarks

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.port.DomResult
import com.zmf.agent.capability.tools.browser.support.data
import com.zmf.agent.capability.tools.browser.support.textOrNull
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/** 书签：查看、加入、重命名、删除、主页显示与上移。 */
class BrowserBookmarksTool : Tool {

    override val name = "browser_bookmarks"

    override val description =
        "查看或编辑内置浏览器的书签。action=list 列出全部书签（可按 query 过滤，含管理页顺序 order 与主页显示 home_visible）；" +
            "add 加入书签（url 必填，title 可选，缺省用域名）；rename 重命名（url 与 title 必填）；" +
            "remove 删除（url 必填，需 confirm=true；非用户明确要求时先确认）；" +
            "set_home_visible 设置主页显示（url 与 home_visible 必填）；" +
            "move_up 把书签上移一格（url 必填，已在首行时返回成功且 moved=false）。" +
            "新标签页主页按屏幕宽度显示前 4 至 6 枚中 home_visible=true 的书签，管理页顺序为唯一排序。只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["list", "add", "rename", "remove", "set_home_visible", "move_up"], "description": "动作，必填"},
            "url": {"type": "string", "description": "书签地址（add / rename / remove / set_home_visible / move_up 必填）"},
            "title": {"type": "string", "description": "书签标题（rename 必填；add 可选）"},
            "query": {"type": "string", "description": "list 时的过滤词"},
            "limit": {"type": "integer", "description": "list 返回条数上限，1–100，默认 50"},
            "confirm": {"type": "boolean", "description": "remove 时必须为 true"},
            "home_visible": {"type": "boolean", "description": "set_home_visible 时必填：true 显示在新标签页主页，false 不显示"},
            "description": {"type": "string", "description": "这一步在做什么，5–10 个词"}
          },
          "required": ["action"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override val mutates = true

    override val sandboxSensitive = false

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult {
        val web = data() ?: return unavailable()
        web.bind(ctx.context)
        return runBookmarkAction(
            args = args,
            onList = { query, limit -> web.bookmarkList(query, limit) },
            onAdd = { url, title -> web.bookmarkAdd(url, title) },
            onRename = { url, title -> web.bookmarkRename(url, title) },
            onRemove = { url, confirm -> web.bookmarkRemove(url, confirm) },
            onSetHomeVisible = { url, visible -> web.bookmarkSetHomeVisible(url, visible) },
            onMoveUp = { url -> web.bookmarkMoveUp(url) }
        ).toToolResult()
    }
}

private val BOOKMARK_ACTIONS = setOf("list", "add", "rename", "remove", "set_home_visible", "move_up")

/**
 * 书签工具的参数校验与端口分派；与 Android Context 解耦，供单测直接覆盖动作映射。
 */
internal suspend fun runBookmarkAction(
    args: JSONObject,
    onList: suspend (String?, Int) -> DomResult,
    onAdd: suspend (String, String?) -> DomResult,
    onRename: suspend (String, String) -> DomResult,
    onRemove: suspend (String, Boolean) -> DomResult,
    onSetHomeVisible: suspend (String, Boolean) -> DomResult,
    onMoveUp: suspend (String) -> DomResult
): DomResult {
    val action = args.optString("action", "").trim().lowercase()
    if (action !in BOOKMARK_ACTIONS) {
        return invalid("action 只接受 list、add、rename、remove、set_home_visible 或 move_up：按清单补齐后重试")
    }
    return when (action) {
        "list" -> onList(args.textOrNull("query"), args.optInt("limit", 50).coerceIn(1, 100))
        "add" -> {
            val url = args.textOrNull("url") ?: return invalid("add 需要 url：给出 http 或 https 地址后重试")
            onAdd(url, args.textOrNull("title"))
        }
        "rename" -> {
            val url = args.textOrNull("url") ?: return invalid("rename 需要 url：给出要改名的书签地址后重试")
            val title = args.textOrNull("title") ?: return invalid("rename 需要 title：给出新标题后重试")
            onRename(url, title)
        }
        "remove" -> {
            val url = args.textOrNull("url") ?: return invalid("remove 需要 url：给出要删除的书签地址后重试")
            onRemove(url, args.optBoolean("confirm", false))
        }
        "set_home_visible" -> {
            val url = args.textOrNull("url") ?: return invalid("set_home_visible 需要 url：给出书签地址后重试")
            val raw = args.opt("home_visible")
            if (raw !is Boolean) {
                return invalid("set_home_visible 需要布尔参数 home_visible：补齐后重试")
            }
            onSetHomeVisible(url, raw)
        }
        else -> {
            val url = args.textOrNull("url") ?: return invalid("move_up 需要 url：给出书签地址后重试")
            onMoveUp(url)
        }
    }
}

private fun invalid(message: String): DomResult =
    DomResult.Failure("E_INVALID_ARGUMENT", message)
