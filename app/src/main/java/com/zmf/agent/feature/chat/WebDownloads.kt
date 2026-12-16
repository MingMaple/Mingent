package com.zmf.agent.feature.chat

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.prefs.UiStateStore
import com.zmf.agent.core.store.DownloadRecord
import com.zmf.agent.core.store.DownloadStore
import com.zmf.agent.infra.download.DownloadHub
import com.zmf.agent.infra.download.DownloadPhase
import com.zmf.agent.infra.download.EngineState
import com.zmf.agent.infra.download.guessMimeOf
import com.zmf.agent.uikit.common.NoticeCenter
import androidx.webkit.ProfileStore

/**
 * 浏览器侧的下载视图辅助：状态读数、打开/分享已完成文件、退出清数据。
 *
 * 下载引擎、记录与落位都在 `infra/download`（[DownloadHub] / [DownloadEngine]），
 * 浏览器与助手工具共用同一份记录；本文件只保留需要界面/Intent 的薄层。
 */

/** 一条下载记录的当前状态（自管任务与旧系统记录统一折算）。 */
internal fun downloadStateOf(context: Context, record: DownloadRecord): EngineState =
    DownloadHub.stateOf(context, record)

/** 旧版无会话归属的浏览器下载记录：只包含 browser 域且 sessionId 为空。 */
internal fun legacyBrowserDownloads(entries: List<DownloadRecord>): List<DownloadRecord> =
    entries.filter { it.scope == DownloadHub.SCOPE_BROWSER && it.sessionId.isBlank() }

/**
 * 下载记录是否属于指定 Web 作用域：旧记录（归属为空）对任意作用域可见，其余按作用域比较。
 * 解析器可注入，供单元测试脱离子智能体登记表验证主子会话共用与跨主会话隔离。
 */
internal fun belongsToWebScope(
    recordSessionId: String,
    sessionId: String,
    scopeOf: (String) -> String = ::webScopeOf
): Boolean = recordSessionId.isBlank() || scopeOf(recordSessionId) == scopeOf(sessionId)

/**
 * 旧版下载记录没有会话归属：首次访问浏览器下载页或调用下载工具时归入当前会话一次并写回，
 * 此后不会跨会话重复出现。归属写入时解析为 Web 作用域（主会话与其子智能体共用一份）。
 */
internal fun adoptLegacyBrowserDownloads(context: Context, sessionId: String) {
    if (sessionId.isBlank()) return
    val scope = webScopeOf(sessionId)
    if (scope.isBlank()) return
    val legacy = legacyBrowserDownloads(DownloadStore.entries(context))
    legacy.forEach { entry ->
        DownloadStore.update(context, entry.id) { it.copy(sessionId = scope) }
    }
}

/** 注册下载完成提示：任务完成后由 [DownloadHub.onCompleted] 回调到应用内提示条。 */
internal fun registerDownloadNotice() {
    DownloadHub.onCompleted = { name ->
        NoticeCenter.success("下载完成：" + name)
    }
}

/** 下载是否正在进行（含等待开始）。 */
internal val EngineState.isRunning: Boolean
    get() = phase == DownloadPhase.RUNNING || phase == DownloadPhase.PENDING

/** 下载是否已完成。 */
internal val EngineState.isDone: Boolean
    get() = phase == DownloadPhase.DONE

/** 下载是否处于暂停（可继续）。 */
internal val EngineState.isPaused: Boolean
    get() = phase == DownloadPhase.PAUSED

/** 下载是否失败。 */
internal val EngineState.isFailed: Boolean
    get() = phase == DownloadPhase.FAILED

/** 打开已完成的下载文件：自管任务走本地地址，旧系统记录走 DownloadManager。返回是否成功发起。 */
internal fun openDownloadedFile(context: Context, record: DownloadRecord): Boolean {
    if (record.managed) {
        val uri = record.localUri.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return false
        val mime = record.mimeType.ifBlank { guessMimeOf(record.name) }
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }
    val manager = runCatching {
        context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    }.getOrNull() ?: return false
    val uri = runCatching { manager.getUriForDownloadedFile(record.id) }.getOrNull() ?: return false
    val mime = runCatching {
        manager.getMimeTypeForDownloadedFile(record.id)
    }.getOrNull()
    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime ?: "*/*")
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching { context.startActivity(intent); true }.getOrDefault(false)
}

/** 分享已完成的下载文件（自管任务用本地地址，旧系统记录由系统下载提供者授权）。 */
internal fun shareDownloadedFile(context: Context, record: DownloadRecord): Boolean {
    val uri: Uri
    val mime: String
    if (record.managed) {
        if (record.localUri.isBlank()) return false
        uri = runCatching { Uri.parse(record.localUri) }.getOrNull() ?: return false
        mime = record.mimeType.ifBlank { guessMimeOf(record.name) }
    } else {
        val manager = runCatching {
            context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        }.getOrNull() ?: return false
        uri = runCatching { manager.getUriForDownloadedFile(record.id) }.getOrNull() ?: return false
        mime = runCatching { manager.getMimeTypeForDownloadedFile(record.id) }.getOrNull() ?: "*/*"
    }
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = mime
        putExtra(android.content.Intent.EXTRA_STREAM, uri)
        putExtra(android.content.Intent.EXTRA_SUBJECT, record.name)
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = android.content.Intent.createChooser(intent, "分享文件").apply {
        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching { context.startActivity(chooser); true }.getOrDefault(false)
}

/**
 * 退出时清除网页数据：设置里打开「退出时清除数据」后，在三处触发——
 * ① 用户关闭最后一个网页标签（`BrowserHolder.close`）；② 应用从最近任务被划掉
 * （`WebExitGuardService.onTaskRemoved`）；③ Activity 真正结束（`MainActivity.onDestroy` 且 finishing）。
 * 清 Cookie、网页存储、浏览记录、下载记录、标签恢复表与界面格局；书签与已下载的文件保留。
 * 单纯切到后台再回来不清。
 */
internal object WebExitCleanup {

    fun clearIfEnabled(context: Context) {
        if (!WebBrowserPrefs.clearOnExit(context)) return
        clearAll(context)
    }

    fun clearAll(context: Context) {
        val app = context.applicationContext
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
        runCatching { WebStorage.getInstance().deleteAllData() }
        if (BrowserHolder.profileSupported) {
            runCatching {
                val store = ProfileStore.getInstance()
                store.allProfileNames.forEach { name ->
                    val profile = store.getProfile(name) ?: return@forEach
                    runCatching {
                        profile.cookieManager.removeAllCookies(null)
                        profile.cookieManager.flush()
                    }
                    runCatching { profile.webStorage.deleteAllData() }
                }
            }.onFailure { FileLog.log("browser", "清除全部会话 Profile 失败: " + it.message) }
        }
        WebHistoryStore.clearAll(app)
        WebCookieHostStore.clearAll(app)
        WebLoginCookieStore.clearAll(app)
        DownloadHub.clearAllActive(app)
        // 记录已由 clearAllActive 清掉；这里清掉标签恢复表与旧格局记录：否则下次启动会把页面重新打开
        WebTabStore.replaceAll(app, emptyMap())
        runCatching { UiStateStore.clearAll(app) }
        FileLog.log("browser", "退出时清除数据已完成")
    }
}
