package com.zmf.agent.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.plugin.ToolPlugins
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.feature.chat.BrowserAutomation
import com.zmf.agent.feature.chat.BrowserHolder
import com.zmf.agent.feature.chat.BrowserState
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File

/**
 * Web 租赁态的**调试触发面**（只在 coexist 变体里编译与声明）。
 *
 * 助手的租赁／静默态只能由模型经 `browser_*` 工具建立，coexist 变体的外部可触发面为 0，
 * V4 验收的 5 条助手侧判据（只读点击与长按、终止按钮、静默↔前台、多标签隔离）因此没有
 * adb 入口可采证。本组件提供确定性触发：
 *
 * ```
 * adb shell am broadcast -n io.github.mingmaple.mingent.dev/.debug.WebDebugReceiver \
 *     -a com.zmf.agent.debug.WEB_DEBUG --es k mingent-web --es op open   --es url http://10.0.2.2:8123/hits.html
 * adb shell am broadcast -n io.github.mingmaple.mingent.dev/.debug.WebDebugReceiver \
 *     -a com.zmf.agent.debug.WEB_DEBUG --es k mingent-web --es op lease  --es tab <tabId>
 * adb shell am broadcast -n io.github.mingmaple.mingent.dev/.debug.WebDebugReceiver \
 *     -a com.zmf.agent.debug.WEB_DEBUG --es k mingent-web --es op release
 * adb shell am broadcast -n io.github.mingmaple.mingent.dev/.debug.WebDebugReceiver \
 *     -a com.zmf.agent.debug.WEB_DEBUG --es k mingent-web --es op silent --es tab <tabId>
 * adb shell am broadcast -n io.github.mingmaple.mingent.dev/.debug.WebDebugReceiver \
 *     -a com.zmf.agent.debug.WEB_DEBUG --es k mingent-web --es op present --es tab <tabId>
 * ```
 *
 * 各 op：`open`（开新 web 标签并回执 tab id）、`lease`（建立只读租赁，等同助手 act），
 * `release`（解除全部租赁）、`silent`（转静默，标签撤出标签条）、`present`（静默转前台，
 * 同一 WebView 实例挂回标签条）、`tool`（按工具名与 JSON 参数直接调用一次已装配的内置工具，
 * 验证助手侧工具链路；如 `--es tool browser_settings --es args '{"action":"get"}'`）。
 * tab id 与工具结果经 `adb logcat -s MingentWebDbg` 读取。
 *
 * 安全边界与 [SessionInventoryReceiver] 同构（四点）：
 * 1. 正式包没有这个类，也没有这条组件声明（`src/coexist/` 只并入 coexist 变体）；
 * 2. 只操作本应用进程内的浏览页状态，不读写落盘、不发网络请求；
 * 3. `open` 只放行 http/https（复用 [BrowserHolder.isHttpUrl] 白名单）；
 * 4. 双门槛：action 与 `--es k` 都必须对上，不对上直接返回。
 */
class WebDebugReceiver : BroadcastReceiver() {

    companion object {
        /** 与 manifest 里声明的 action 一致。 */
        const val ACTION = "com.zmf.agent.debug.WEB_DEBUG"

        /** 触发口令：防误触。 */
        const val TOKEN_KEY = "k"
        const val TOKEN = "mingent-web"

        /** logcat 摘要的 tag（`adb logcat -s MingentWebDbg`）。 */
        const val TAG = "MingentWebDbg"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        if (intent.getStringExtra(TOKEN_KEY) != TOKEN) {
            Log.w(TAG, "口令不符，忽略")
            return
        }
        val op = intent.getStringExtra("op").orEmpty()
        val tab = intent.getStringExtra("tab").orEmpty()
        val url = intent.getStringExtra("url").orEmpty()
        // WebView 与浏览页状态都只在主线程成立：onReceive 本身就在主线程，直接执行
        when (op) {
            "open" -> {
                val created = BrowserHolder.openInSession("", url, byAgent = false, activate = true)
                Log.i(TAG, "open url=" + url + " tab=" + (created?.id ?: -1))
            }
            "lease" -> {
                BrowserAutomation.debugLease(tab)
                Log.i(TAG, "lease tab=" + tab)
            }
            "release" -> {
                BrowserAutomation.debugRelease()
                Log.i(TAG, "release all")
            }
            "silent" -> {
                tab.toLongOrNull()?.let { BrowserState.setSilent(it, true) }
                Log.i(TAG, "silent tab=" + tab)
            }
            "present" -> {
                tab.toLongOrNull()?.let {
                    BrowserState.setSilent(it, false)
                    BrowserState.activate(it)
                }
                Log.i(TAG, "present tab=" + tab)
            }
            "tool" -> {
                val toolName = intent.getStringExtra("tool").orEmpty()
                // 参数优先取 Base64 形式（args64）：adb shell 的引号规则会吞掉 JSON 里的引号与花括号
                val encoded = intent.getStringExtra("args64")
                val decoded = encoded?.let {
                    runCatching { String(android.util.Base64.decode(it, android.util.Base64.DEFAULT)) }.getOrNull()
                }
                val rawArgs = (decoded ?: intent.getStringExtra("args").orEmpty()).ifBlank { "{}" }
                val tool = ToolPlugins.tools().firstOrNull { it.name == toolName }
                if (tool == null) {
                    Log.w(TAG, "tool 不存在或未装配：" + toolName)
                    return
                }
                val args = runCatching { JSONObject(rawArgs) }.getOrElse {
                    Log.w(TAG, "tool 参数不是合法 JSON：" + rawArgs)
                    return
                }
                val appContext = context.applicationContext
                // 工具里会切回主线程（Cookie 读写、标签导航）：不能在主线程上 runBlocking 等它，改到后台线程执行
                Thread {
                    val ctx = ToolContext(
                        context = appContext,
                        permission = PermissionLevel.FULL,
                        workspaceRoot = File(appContext.filesDir, "workspace"),
                        sessionId = BrowserState.ownerSessionId
                    )
                    val result = runBlocking { tool.invoke(args, ctx) }
                    Log.i(TAG, "tool=" + toolName + " ok=" + result.ok + " text=" + result.text.take(3000))
                }.start()
            }
            else -> Log.w(TAG, "未知 op：" + op)
        }
    }
}
