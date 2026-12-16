package com.zmf.agent.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.zmf.agent.core.store.WorkspaceIo

/**
 * 管理标签页里的逐级目录导航状态：当前目录 + 按序记录的跳转栈。
 *
 * DSH 的文件树是「平铺条目 + 展开集」，没有当前目录的概念（`sidebar-files__store.ts:92-100`）；
 * 我方按用户口径改为逐级导航，跳转栈替代表层返回历史：进入子目录、点路径条、编辑态跳转
 * 三种跳转一律把出发目录压栈，返回时倒序一层层退。
 */
internal class DirNavState {

    /** 当前所在目录（工作区相对路径，空串 = 工作区根）。 */
    var currentDir by mutableStateOf("")
        private set

    /**
     * 外部根（绝对路径）；非空表示当前在「工作区以外」的地址浏览，[currentDir] 相对它解析。
     *
     * 用户口径：文件页默认打开工作区，工作区以外的地址也能访问，由路径条输入绝对路径跳转；
     * 外部根与工作区根共用同一套逐级导航与跳转栈，返回按栈倒序退回。
     */
    var externalRoot by mutableStateOf<String?>(null)
        private set

    /** 跳转栈：每一次跳转都记录出发目录，返回按倒序弹出。 */
    val backStack = mutableStateListOf<String>()

    /** 与 [backStack] 同步的外部根栈：退回时一并恢复，保证跨「工作区↔外部」的返回不出错。 */
    private val externalStack = mutableListOf<String?>()

    /** 编辑态路径带来的列表过滤词；点列表与点路径条的跳转不产生过滤词。 */
    var filter by mutableStateOf<String?>(null)

    /** 重新读取计数：作为键触发目录清单重列。 */
    var reloadEpoch by mutableStateOf(0)

    /** 搜索面板开关：管理页顶栏「搜索文件」打开，选中结果或关闭时收起。 */
    var searchOpen by mutableStateOf(false)

    /** 进入一层目录：出发目录入栈。已在同一层时不动，不产生重复记录。 */
    fun enter(rel: String) {
        if (rel == currentDir) return
        backStack.add(currentDir)
        externalStack.add(externalRoot)
        currentDir = rel
        filter = null
    }

    /** 带过滤词的跳转（编辑态路径）：跳转本身同样入栈，保证倒序可退。 */
    fun jump(rel: String, filterWord: String?) {
        enter(rel)
        filter = filterWord
    }

    /** 跳回工作区内的目录（显式清掉外部根）；已在工作区同一层时只改过滤词。 */
    fun jumpWorkspace(rel: String, filterWord: String?) {
        if (externalRoot == null && rel == currentDir) {
            filter = filterWord
            return
        }
        backStack.add(currentDir)
        externalStack.add(externalRoot)
        externalRoot = null
        currentDir = rel
        filter = filterWord
    }

    /** 跳到工作区以外的绝对路径根（停在根层，过滤词可选）。 */
    fun jumpExternal(absRoot: String, filterWord: String?) {
        if (externalRoot == absRoot && currentDir.isEmpty()) {
            filter = filterWord
            return
        }
        backStack.add(currentDir)
        externalStack.add(externalRoot)
        externalRoot = absRoot
        currentDir = ""
        filter = filterWord
    }

    /** 退回上一层；栈空时返回 false，由调用方决定退到哪一层之外。 */
    fun back(): Boolean {
        if (backStack.isEmpty()) return false
        currentDir = backStack.removeAt(backStack.lastIndex)
        externalRoot = externalStack.removeAt(externalStack.lastIndex)
        filter = null
        return true
    }
}

/** 各会话各一份管理导航状态：进程内持有，不落盘，随会话切换挂起。 */
internal object FileBrowserState {

    private val states = mutableStateMapOf<String, DirNavState>()
    private var owner = ""

    /** 当前会话的状态；没有时建一份。 */
    fun currentOrNew(): DirNavState = states.getOrPut(owner) { DirNavState() }

    /** 会话切换：此后的读写都落到新会话那一格。旧会话的状态留在表里，切回即恢复。 */
    fun switchTo(sessionId: String) {
        owner = sessionId
    }

    /** 删除会话时丢弃它的导航状态。 */
    fun forget(sessionId: String) {
        states.remove(sessionId)
    }

    /** 返回键的第一优先级：先退当前会话的目录栈。 */
    fun back(): Boolean = states[owner]?.back() ?: false

    /** 重新读取当前会话的目录清单。 */
    fun reload() {
        currentOrNew().reloadEpoch++
    }
}

/** 编辑态输入路径的解析结果：目标目录 + 可选过滤词；[valid] 为 false 时不跳转。 */
internal data class EnteredPath(
    val dirRel: String,
    val filter: String?,
    val valid: Boolean,
    /** 仅外部绝对路径跳转时有值：目标外部根；工作区内解析恒为 null。 */
    val externalRoot: String? = null
)

/** 当前浏览位置的绝对路径展示（工作区用工作区 IO 的展示路径，外部根用真实绝对路径）。 */
internal fun currentDisplayPath(io: WorkspaceIo, nav: DirNavState): String {
    val ext = nav.externalRoot
    if (ext == null) return io.displayPath(nav.currentDir)
    val base = ext.replace('\\', '/').trimEnd('/')
    val tail = nav.currentDir.trim('/')
    if (tail.isEmpty()) return base.ifEmpty { "/" }
    return if (base.isEmpty()) "/$tail" else "$base/$tail"
}

/**
 * 把编辑态输入的路径归一成「目标目录 + 过滤词」。
 *
 * DSH 没有对应实现（它的目录选择框只列目录，非目录直接被服务端拒绝），规则为我方自定
 * （调研汇总偏离项 #4）：
 * - 绝对路径必须位于工作区根之下，越界视为不合法；
 * - 尾段是已存在的文件：消去尾部，只打开它所在的文件夹；
 * - 尾段是目录：直接打开该目录；
 * - 尾段不存在：打开它所在的目录，尾段作为列表过滤词；
 * - 目标目录本身不存在视为不合法。
 *
 * 相对路径同样接受：按当前工作区根解析。存在性判定由调用方注入（[WorkspaceIo] 的两问），
 * 本函数不持有 IO，便于单测。
 */
internal fun resolveEnteredPath(
    displayRoot: String,
    input: String,
    exists: (String) -> Boolean,
    isDirectory: (String) -> Boolean
): EnteredPath {
    val normalized = input.trim().replace('\\', '/').trimEnd('/')
    if (normalized.isEmpty()) return EnteredPath("", null, false)
    val rel = if (normalized.startsWith("/")) {
        val root = displayRoot.trimEnd('/')
        if (root.isEmpty()) return EnteredPath("", null, false)
        if (normalized != root && !normalized.startsWith(root + "/")) {
            return EnteredPath("", null, false)
        }
        normalized.removePrefix(root).trimStart('/')
    } else {
        normalized.trimStart('/')
    }
    if (rel.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
        return EnteredPath("", null, false)
    }
    val tail = rel.substringAfterLast('/', "")
    val dirRel = if (tail.isEmpty()) rel else rel.substringBeforeLast('/', "")
    return when {
        // 输入就是根或目录本身
        tail.isEmpty() ->
            if (isDirectory(rel)) EnteredPath(rel, null, true) else EnteredPath("", null, false)
        isDirectory(rel) -> EnteredPath(rel, null, true)
        // 尾段是已存在的文件：只打开其所在文件夹
        exists(rel) ->
            if (isDirectory(dirRel)) EnteredPath(dirRel, null, true) else EnteredPath("", null, false)
        // 尾段不存在：落到其所在目录，尾段作为过滤词
        else ->
            if (isDirectory(dirRel)) EnteredPath(dirRel, tail, true) else EnteredPath("", null, false)
    }
}

/**
 * 把编辑态输入的外部绝对路径归一成「外部根 + 过滤词」。
 *
 * 与 [resolveEnteredPath] 同一套尾部规则，但目标是工作区外的真实文件系统：
 * - 输入必须是绝对路径，`.`/`..` 段一律拒绝；
 * - 目标是目录 → 停在它；是已存在的文件 → 停在父目录；
 * - 目标不存在但父目录存在 → 停在父目录，尾段作过滤词；
 * - 父目录也不存在 → 不合法。
 *
 * @return [EnteredPath.dirRel] 恒为空串（停在外部根层），根路径放在 [EnteredPath.externalRoot]。
 */
internal fun resolveExternalPath(
    input: String,
    exists: (String) -> Boolean,
    isDirectory: (String) -> Boolean
): EnteredPath {
    val normalized = input.trim().replace('\\', '/').trimEnd('/')
    if (!normalized.startsWith("/")) return EnteredPath("", null, false)
    val parts = normalized.substring(1).split('/').filter { it.isNotEmpty() }
    if (parts.any { it == "." || it == ".." }) return EnteredPath("", null, false)
    val abs = if (parts.isEmpty()) "/" else "/" + parts.joinToString("/")
    if (isDirectory(abs)) return EnteredPath("", null, true, abs)
    if (exists(abs)) {
        val parent = abs.substringBeforeLast('/', "").ifEmpty { "/" }
        return if (isDirectory(parent)) EnteredPath("", null, true, parent) else EnteredPath("", null, false)
    }
    val parent = abs.substringBeforeLast('/', "").ifEmpty { "/" }
    val tail = if (parts.isEmpty()) "" else parts.last()
    return if (isDirectory(parent)) EnteredPath("", tail, true, parent) else EnteredPath("", null, false)
}
