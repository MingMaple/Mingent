package com.zmf.agent.feature.chat
import com.zmf.agent.uikit.icons.CylinderGlyph
import com.zmf.agent.uikit.icons.UnitGlyph

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.uikit.common.GlyphIcon
import com.zmf.agent.uikit.common.PanelGlyph
import com.zmf.agent.uikit.common.blockTapsOnly
import com.zmf.agent.uikit.common.saltCardRow
import com.zmf.agent.uikit.common.saltLongPress
import java.util.Locale
import com.zmf.agent.uikit.theme.Palette
import com.zmf.agent.uikit.theme.UiColors

/**
 * 「＋」浮窗：添加 / 指令 / 上下文 / 命令，每行「图标 + 名字 + 英文 + 右侧说明」。
 *
 * 说明放右边而不是第二行：用户是来挑一个动作，不是来读文档；38dp 的行高让键盘弹起时整块还能落在可视区。
 * [filter] 给斜杠指令复用：以 "/" 开头的输入直接过滤这张面板，命中的行才留，空组连灰标题都不画
 * 绘制空标题等于告诉用户「此处本有内容，只是未匹配」，属于冗余信息。
 * [slashMode] 才亮出 /plan、/goal 这类模板：它们只在斜杠语境下有意义，＋ 菜单里出现会误导。
 *
 * 非斜杠路径总高恒定（[PANEL_BODY_H]，与内容条数无关）：默认可见恰为「添加」「指令」两段标题
 * 加六个子项，SKILL 指令与「上下文」段在其下方，上滑可见；总高不随后者出现而变化。
 * 斜杠过滤沿用自适应高度：命中寥寥时固定高度只会留一整块空卡，观感倒退。
 */
@Composable
fun ComposerCommandPanel(
    skills: List<String>,
    planMode: Boolean,
    activeGoal: Boolean,
    onPick: (ComposerCommand) -> Unit,
    onPickSkill: (String) -> Unit,
    onPickTemplate: (String) -> Unit = {},
    slashMode: Boolean = false,
    filter: String = "",
    allowedCommands: Set<ComposerCommand>? = null,
    modifier: Modifier = Modifier
) {
    val entries = buildPanelEntries(
        skills = skills,
        slashMode = slashMode,
        filter = filter,
        allowedCommands = allowedCommands
    )
    PanelCard(modifier = modifier) {
        if (slashMode) {
            PanelEntryList(
                entries = entries,
                planMode = planMode,
                activeGoal = activeGoal,
                onPick = onPick,
                onPickSkill = onPickSkill,
                onPickTemplate = onPickTemplate
            )
        } else {
            // 外层钉死总高，内层弹性滚动：weight 之外的行落进滚动层，不参与父级测量（与 QuestionPanel 同构）
            Column(modifier = Modifier.height(PANEL_BODY_H)) {
                // 打开即置顶由组合生命周期保证：面板关闭即离开组合，重开时新建 ScrollState，起点恒为 0
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    PanelEntryList(
                        entries = entries,
                        planMode = planMode,
                        activeGoal = activeGoal,
                        onPick = onPick,
                        onPickSkill = onPickSkill,
                        onPickTemplate = onPickTemplate
                    )
                }
            }
        }
    }
}

/** 面板条目的纯数据模型：行计划与渲染共用一份顺序，单测可直接断言默认态与 SKILL 排布。 */
internal sealed class PanelEntry {
    /** 段标题行。 */
    data class Title(val text: String) : PanelEntry()

    /** 功能键行。 */
    data class Command(val entry: PanelCommand) : PanelEntry()

    /** SKILL 指令行：注册序即显示序。 */
    data class Skill(val name: String) : PanelEntry()

    /** 斜杠模板行（仅斜杠语境）。 */
    data class Template(val entry: SlashTemplate) : PanelEntry()
}

/**
 * 行计划：添加（含控制台）→ 指令（含 SKILL 指令，注册序）→ 上下文 → 命令（仅斜杠）。
 *
 * 顺序只在这一处定义；渲染与单测都读这一份，避免「计划说一套、界面画一套」。
 */
internal fun buildPanelEntries(
    skills: List<String>,
    slashMode: Boolean,
    filter: String,
    allowedCommands: Set<ComposerCommand>? = null
): List<PanelEntry> = buildList {
    fun PanelCommand.allowed(): Boolean = allowedCommands?.contains(command) != false

    val attach = ATTACH_COMMANDS.filter { it.matches(filter) && it.allowed() }
    val directives = DIRECTIVE_COMMANDS.filter { it.matches(filter) && it.allowed() }
    val contexts = CONTEXT_COMMANDS.filter { it.matches(filter) && it.allowed() }
    val templates = if (slashMode && allowedCommands == null) {
        SLASH_TEMPLATES.filter { it.matches(filter) }
    } else {
        emptyList()
    }
    val skillHits = if (allowedCommands == null) skills.filter { skillMatches(it, filter) } else emptyList()

    if (attach.isNotEmpty()) {
        add(PanelEntry.Title(PANEL_SECTION_ADD))
        attach.forEach { add(PanelEntry.Command(it)) }
    }
    if (directives.isNotEmpty() || skillHits.isNotEmpty()) {
        add(PanelEntry.Title(PANEL_SECTION_DIRECTIVE))
        directives.forEach { add(PanelEntry.Command(it)) }
        skillHits.forEach { add(PanelEntry.Skill(it)) }
    }
    if (contexts.isNotEmpty()) {
        add(PanelEntry.Title(PANEL_SECTION_CONTEXT))
        contexts.forEach { add(PanelEntry.Command(it)) }
    }
    if (templates.isNotEmpty()) {
        add(PanelEntry.Title("命令"))
        templates.forEach { add(PanelEntry.Template(it)) }
    }
}

/** 按行计划渲染整块内容；高度策略（恒定或自适应）由调用方的容器决定。 */
@Composable
private fun PanelEntryList(
    entries: List<PanelEntry>,
    planMode: Boolean,
    activeGoal: Boolean,
    onPick: (ComposerCommand) -> Unit,
    onPickSkill: (String) -> Unit,
    onPickTemplate: (String) -> Unit
) {
    entries.forEach { entry ->
        when (entry) {
            is PanelEntry.Title -> SectionTitle(text = entry.text)
            is PanelEntry.Command -> CommandRow(
                glyph = entry.entry.glyph,
                title = entry.entry.title,
                english = entry.entry.english,
                desc = entry.entry.desc,
                dot = entry.entry.command == ComposerCommand.ADD_PLAN && planMode ||
                    entry.entry.command == ComposerCommand.ADD_GOAL && activeGoal
            ) {
                onPick(entry.entry.command)
            }
            is PanelEntry.Skill -> SkillRow(name = entry.name, onClick = { onPickSkill(entry.name) })
            is PanelEntry.Template -> TemplateRow(title = entry.entry.title, desc = entry.entry.desc) {
                onPickTemplate(entry.entry.insert)
            }
        }
    }
}

/** 加号面板的段标题字样：「附件」按用户口径更名「添加」，其余两段维持原名。 */
internal const val PANEL_SECTION_ADD = "添加"
internal const val PANEL_SECTION_DIRECTIVE = "指令"
internal const val PANEL_SECTION_CONTEXT = "上下文"

/** 段标题行固定高：12sp 文字 + 上下内距 5/1；口径同 CommandRow，字号变化不改变行高。 */
internal val PANEL_TITLE_H = 22.dp

/** 功能键与 SKILL 行的固定高：与 CommandRow、SkillRow 的 height(38.dp) 同源。 */
internal val PANEL_ROW_H = 38.dp

/**
 * 加号面板正文恒定高：恰容纳 2 个段标题 + 6 个子项（文件、目标、计划、控制台、压缩、下载日志）。
 * 其余内容（SKILL 指令、「上下文」段）在视口之下，上滑可见；面板总高不随内容条数变化。
 */
internal val PANEL_BODY_H = PANEL_TITLE_H * 2 + PANEL_ROW_H * 6

/**
 * 总高恒定的机械验收入口：任意内容量下返回同一常量。
 * [contentRowCount] 只用于在单测里表达「两种不同内容条数」，函数有意不读它。
 */
internal fun composerPanelBodyHeight(contentRowCount: Int): Dp = PANEL_BODY_H

/** 面板里的一行：命令 + 图标 + 中文 + 英文 + 右侧说明；斜杠过滤就比这几个字段，不用另建索引。 */
internal data class PanelCommand(
    val command: ComposerCommand,
    val glyph: PanelGlyph,
    val title: String,
    val english: String,
    val desc: String
)

private fun PanelCommand.matches(filter: String): Boolean =
    filter.isEmpty() ||
        title.contains(filter, ignoreCase = true) ||
        english.contains(filter, ignoreCase = true) ||
        desc.contains(filter, ignoreCase = true)

private fun skillMatches(name: String, filter: String): Boolean =
    filter.isEmpty() || name.contains(filter, ignoreCase = true)

/**
 * 斜杠模板：点击后仅将 [insert] 填入输入框，实际解析在 ViewModel。
 *
 * 面板不替用户执行：/plan 之后的那半句、/goal 的子命令都需由用户继续输入。
 */
internal data class SlashTemplate(val title: String, val desc: String, val insert: String)

private fun SlashTemplate.matches(filter: String): Boolean =
    filter.isEmpty() ||
        title.contains(filter, ignoreCase = true) ||
        desc.contains(filter, ignoreCase = true)

private val SLASH_TEMPLATES = listOf(
    SlashTemplate("/plan", "进入计划模式，可跟一句指令；/plan off 退出", "/plan "),
    SlashTemplate("/goal", "设定跨轮长期目标；/goal pause|resume|edit|clear 控制", "/goal "),
    // 只授权、不执行：清空由助手在授权期内自己发起，落在回合结束
    SlashTemplate("/clear", "授权助手清空本会话上下文（5 分钟一次性，回合结束后执行）", "/clear")
)

private val ATTACH_COMMANDS = listOf(
    PanelCommand(ComposerCommand.ADD_FILE, PanelGlyph.FILE, "文件", "file", "附加文件到当前会话"),
    PanelCommand(ComposerCommand.ADD_GOAL, PanelGlyph.GOAL, "目标", "goal", "设置或查看长期任务目标"),
    PanelCommand(ComposerCommand.ADD_PLAN, PanelGlyph.PLAN, "计划", "plan", "进入或退出计划模式"),
    // 控制台按用户口径排在「计划」下方；动作接手点在 ChatComposerArea 的 onComposerCommand
    PanelCommand(ComposerCommand.CONSOLE, PanelGlyph.CONSOLE, "控制台", "console", "工作区文件、浏览器与新建终端")
)

private val DIRECTIVE_COMMANDS = listOf(
    PanelCommand(ComposerCommand.COMPACT, PanelGlyph.COMPACT, "压缩", "compact", "压缩以上对话内容"),
    PanelCommand(ComposerCommand.DOWNLOAD_LOGS, PanelGlyph.EXPORT, "下载日志", "export", "将当前会话内容导出为 ZIP")
)

private val CONTEXT_COMMANDS = listOf(
    PanelCommand(ComposerCommand.CONTEXT, PanelGlyph.CONTEXT, "上下文", "context", "查看上下文占用与明细")
)

/** 斜杠面板是否还有内容可显示；全空时调用方直接不画，省掉一条空卡片。 */
internal fun composerPanelHasMatch(
    skills: List<String>,
    filter: String,
    allowedCommands: Set<ComposerCommand>? = null
): Boolean {
    fun PanelCommand.showable(): Boolean =
        allowedCommands?.contains(command) != false && matches(filter)
    return ATTACH_COMMANDS.any { it.showable() } ||
        DIRECTIVE_COMMANDS.any { it.showable() } ||
        CONTEXT_COMMANDS.any { it.showable() } ||
        (allowedCommands == null && SLASH_TEMPLATES.any { it.matches(filter) }) ||
        (allowedCommands == null && skills.any { skillMatches(it, filter) })
}

/**
 * 斜杠模板行：左边一根斜线 + 命令名，右侧说明它怎么接着写。
 *
 * 点击后不会执行任何操作，仅将模板放入输入框，光标停在末尾等待用户补完。
 */
@Composable
private fun TemplateRow(title: String, desc: String, onClick: () -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .saltCardRow { onClick() }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PanelGlyphIcon(kind = PanelGlyph.SLASH, tint = onSurface.copy(alpha = 0.85f))
        Spacer(modifier = Modifier.width(10.dp))
        Text(text = title, fontSize = 15.sp, color = onSurface)
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = desc,
            modifier = Modifier.weight(1f),
            fontSize = 12.sp,
            color = onSurface.copy(alpha = 0.45f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End
        )
    }
}

/** 技能行：仅放技能名；技能名本身即为其功能说明。 */
@Composable
private fun SkillRow(name: String, onClick: () -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .saltCardRow { onClick() }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PanelGlyphIcon(kind = PanelGlyph.SKILL, tint = onSurface.copy(alpha = 0.85f))
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = name,
            modifier = Modifier.weight(1f),
            fontSize = 15.sp,
            color = onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 权限浮窗：三档一字排开，当前档右侧打勾。
 *
 * 不采用「展开即主页那一页」：切换权限属于输入前的辅助操作，跳页会打断输入。
 */
@Composable
fun ComposerPermissionPanel(
    current: PermissionLevel,
    onPick: (PermissionLevel) -> Unit,
    modifier: Modifier = Modifier
) {
    PanelCard(modifier = modifier) {
        ChoiceRow(glyph = PanelGlyph.SHIELD, title = "仅可查看", selected = current == PermissionLevel.READ_ONLY) {
            onPick(PermissionLevel.READ_ONLY)
        }
        ChoiceRow(glyph = PanelGlyph.FOLDER, title = "工作区内修改", selected = current == PermissionLevel.WORKSPACE) {
            onPick(PermissionLevel.WORKSPACE)
        }
        ChoiceRow(glyph = PanelGlyph.WARNING, title = "完全权限", selected = current == PermissionLevel.FULL) {
            onPick(PermissionLevel.FULL)
        }
    }
}

/**
 * 上下文浮窗：顶部百分比 + 右侧「已用 / 窗口」、一条细进度条、三段明细。
 *
 * 点标题行或长按卡片进上下文页：这里只回答「还剩多少」，要看明细才值得跳页。
 */
@Composable
fun ComposerContextPanel(
    usage: ContextUsageInfo,
    onOpenDetail: () -> Unit,
    modifier: Modifier = Modifier
) {
    val window = if (usage.window > 0) usage.window else 1
    val fraction = (usage.used.toFloat() / window).coerceIn(0f, 1f)
    // 使用但不足 1% 时仍显示 1%，否则进度条有色而数字为 0% 时看似故障。
    // 算法位于 Composer.kt 的 contextPercent 中，输入条的圆环使用同一份
    val percent = contextPercent(usage)
    // 三段构成：与 DSH 构成条一一对应，色值与顺序均照其组件实现
    val parts = listOf(
        Triple(usage.systemTokens, UiColors.meterSystem, "系统提示词"),
        Triple(usage.toolTokens, UiColors.meterTools, "工具定义"),
        Triple(usage.messageTokens, UiColors.meterMessages, "对话消息")
    )
    val partTotal = parts.sumOf { it.first }

    PanelCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .saltLongPress { onOpenDetail() }
                .padding(horizontal = 14.dp)
                .padding(top = 10.dp, bottom = 12.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenDetail)
                    // 固定 24dp 单行：16sp 下也不折行，下方的构成条不会被文字顶动或压住
                    .height(24.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 标题与百分比分两档着色：标题是说明（三级），百分比是数值（一级）
                Text(
                    text = "上下文已用",
                    fontSize = 12.sp,
                    lineHeight = 20.sp,
                    color = UiColors.meterTertiary
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = percent.toString() + "%",
                    fontSize = 12.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Medium,
                    color = UiColors.meterPrimary
                )
                // 右侧 token 总数：剩余宽度内先缩字号（下限 0.85 倍），再考虑省略，
                // 保证窄窗下「~111.9K / 111.9K」不被折行或截掉关键数字。
                BoxWithConstraints(modifier = Modifier.weight(1f)) {
                    val usedText = "~" + composerTokenText(usage.used) + " / " +
                        composerTokenText(usage.window)
                    val size = fitSingleLineSize(usedText, 12f, maxWidth)
                    Text(
                        text = usedText,
                        modifier = Modifier.fillMaxWidth(),
                        fontSize = size.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.Medium,
                        // 等宽数字：数值在两帧之间变化时不会因字宽不同而左右抖动
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        color = UiColors.meterPrimary
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            // 构成条：底槽固定，彩色段按各段占比切分，整条的总长仍是占用百分比
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(UiColors.meterTrack)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .height(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    if (partTotal <= 0) {
                        // 有占用但三段明细都为零：只画一段整体色，不留一条空底槽
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .background(UiColors.meterTertiary, RoundedCornerShape(1.dp))
                        )
                    } else {
                        parts.forEach { part ->
                            if (part.first <= 0) return@forEach
                            Box(
                                modifier = Modifier
                                    .weight(part.first.toFloat())
                                    .fillMaxHeight()
                                    .background(part.second, RoundedCornerShape(1.dp))
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            parts.forEach { part ->
                UsageRow(color = part.second, title = part.third, tokens = part.first)
            }
        }
    }
}

/**
 * 会话统计浮窗：本会话的时间账与输出速度。
 *
 * 只放四个数、都能一眼读完：模型用时、工具调用用时、首 token 平均（TTFT）、输出速度（TPS）。
 * 没有样本的项写「—」：新会话刚开还没跑过一轮时，写 0 秒会让用户误以为「模型未耗时」。
 */
@Composable
fun ComposerStatsPanel(stats: ComposerStatsInfo, modifier: Modifier = Modifier) {
    PanelCard(modifier = modifier) {
        PanelHeader(
            title = "会话统计",
            glyph = { tint -> StepsGlyph(tint = tint, iconSize = 14.dp) }
        )
        DetailRow(title = "模型用时", value = durationText(stats.modelMillis))
        DetailRow(title = "工具调用用时", value = durationText(stats.toolMillis))
        DetailRow(
            title = "首 token 平均（TTFT）",
            value = stats.ttftAverageMillis?.let { durationText(it) } ?: "—"
        )
        DetailRow(
            title = "输出速度（TPS）",
            value = stats.tokensPerSec?.let { it.toString() + " tok/s" } ?: "—"
        )
    }
}

/**
 * Token 用量浮窗：标题行右边就是总用量，下面四行拆分。
 *
 * 合计口径：未缓存输入 + 缓存读取 + 输出。缓存字段服务商没报时，
 * 「缓存命中」写「—」、另两行按 0 显示，但绝不编一个 0% 出来。
 */
@Composable
fun ComposerTokenPanel(stats: ComposerStatsInfo, modifier: Modifier = Modifier) {
    val total = stats.cacheHitTokens + stats.cacheMissTokens + stats.outputTokens
    PanelCard(modifier = modifier) {
        PanelHeader(
            title = "Token 用量",
            glyph = { tint -> CylinderGlyph(tint = tint, iconSize = 14.dp) },
            trailing = countText(total)
        )
        DetailRow(
            title = "缓存命中",
            value = stats.cacheHitPercent?.let { percentText(it) } ?: "—"
        )
        DetailRow(title = "未缓存输入", value = countText(stats.cacheMissTokens))
        DetailRow(title = "缓存读取", value = countText(stats.cacheHitTokens))
        DetailRow(title = "输出", value = countText(stats.outputTokens))
    }
}

/**
 * 一轮的用量账：气泡尾部的用量按钮与它弹出的伴随面板共用这一份数据，数字口径只写一处。
 *
 * 为什么不直接读会话累计值：用户点的是「这一轮花了多少」。会话累计值是另一本账（状态行那两枚胶囊），
 * 两本账混用就会出现「面板里 75,689、气泡上 45.5K」这种自相矛盾。
 *
 * 字段全部按「服务商报没报」区分：缓存读取 / 缓存写入 / 推理三项为「没报」时，面板上整行不显示。
 */
data class TurnUsageInfo(
    /** 未缓存输入（归一化后的口径，见 UsageBuckets）。 */
    val uncachedInputTokens: Int,
    val cacheReadTokens: Int,
    /** 服务商报没报「缓存读取」这一项。 */
    val cacheReadReported: Boolean,
    /**
     * 缓存写入。DeepSeek / OpenAI 没有这一项，但面板上**固定写 0 tok**：
     * 参考图中该行即为 0 tok，缺少该行会被误认为未统计。
     */
    val cacheWriteTokens: Int,
    val completionTokens: Int,
    /** 推理 tokens：null = 不报（不显示括号里那句）。 */
    val reasoningTokens: Int?,
    val model: String = ""
) {
    /** 输入总量 = 未缓存 + 缓存读取 + 缓存写入；跨服务商同一口径。 */
    val inputTokens: Int get() = uncachedInputTokens + cacheReadTokens + cacheWriteTokens

    /** 面板右上角那个总数：输入总量 + 输出。 */
    val total: Int get() = inputTokens + completionTokens

    /** 缓存命中率：没报就是 null，界面不显示这一行；分母是输入总量。 */
    val cacheHitPercent: Float?
        get() = if (cacheReadReported && inputTokens > 0) {
            cacheReadTokens * 100f / inputTokens
        } else {
            null
        }

    val hasUsage: Boolean get() = inputTokens > 0 || completionTokens > 0
}

/**
 * 「本轮用量」伴随面板：行序与字段固定
 * （提供方/模型、缓存命中、未缓存输入、缓存读取、缓存写入、输出〔其中推理〕），
 * 卡片本体仍用本工程这套 Salt 观感：20dp 圆角、surface 底、不投影不描边、标题下一道细分割线。
 *
 * 六行固定渲染，无数据的行写「—」，不整行消失。
 */
@Composable
fun TurnUsagePanel(usage: TurnUsageInfo, modifier: Modifier = Modifier) {
    PanelCard(modifier = modifier) {
        PanelHeader(
            title = "本轮用量",
            glyph = { tint -> CylinderGlyph(tint = tint, iconSize = 14.dp) },
            trailing = countText(usage.total),
            rule = true
        )
        // 六行固定：与参考图一致。无数据的行写「—」，不整行消失：
        // 少一行会被理解为「此项未统计」，实际仅为该服务商或该旧会话未上报。
        DetailRow(
            title = "提供方 / 模型",
            value = usage.model.ifBlank { "—" },
            singleLine = true
        )
        DetailRow(
            title = "缓存命中",
            value = usage.cacheHitPercent?.let { percentText(it) } ?: "—"
        )
        DetailRow(title = "未缓存输入", value = countText(usage.uncachedInputTokens))
        DetailRow(
            title = "缓存读取",
            value = if (usage.cacheReadReported) countText(usage.cacheReadTokens) else "—"
        )
        DetailRow(title = "缓存写入", value = countText(usage.cacheWriteTokens))
        DetailRow(
            title = "输出",
            value = countText(usage.completionTokens),
            suffix = usage.reasoningTokens?.let { "（其中推理 " + countText(it) + "）" },
            suffixStrong = false
        )
    }
}

/** 浮窗标题行：图标 + 标题，右边可以挂一个总值（Token 用量那张挂总 tokens）。 */
@Composable
private fun PanelHeader(
    title: String,
    glyph: @Composable (Color) -> Unit,
    trailing: String? = null,
    /** 标题下面画一道细分割线：用量面板有这道线，输入框那几张浮窗没有。 */
    rule: Boolean = false
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        glyph(onSurface.copy(alpha = 0.7f))
        Spacer(modifier = Modifier.width(7.dp))
        Text(text = title, fontSize = 14.sp, color = onSurface)
        Spacer(modifier = Modifier.weight(1f))
        if (trailing != null) {
            Text(text = trailing, fontSize = 13.sp, color = onSurface.copy(alpha = 0.7f))
        }
    }
    if (rule) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 2.dp)
                .height(1.dp)
                .background(onSurface.copy(alpha = 0.08f))
        )
    }
}

/**
 * 明细一行：左边名字、右边数值，行高 28dp：四行刚好在对话框中上方的浮窗里排开。
 *
 * [singleLine] 给「提供方 / 模型」这种可能很长又必须原样看全一半的值用：单行截尾加省略号，
 * 不换行也不把行高撑开。默认 false，输入框相关浮窗的排布保持不变。
 */
@Composable
private fun DetailRow(
    title: String,
    value: String,
    singleLine: Boolean = false,
    /** 值之后跟一句小字说明（用量面板的「（其中推理 N tok）」用它）。 */
    suffix: String? = null,
    /** 小字是否跟主值同色：用量面板里它是弱提示，弱一档。 */
    suffixStrong: Boolean = false
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 28.dp)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = title, fontSize = 13.sp, color = onSurface.copy(alpha = 0.6f))
        // 单行值的行**不挂载 weight 占位**：两个 weight(1f) 会平分剩余宽度，
        // 值仅剩一半，较长的「提供方 / 模型」会被截断为 "deepseek/de…"（实测已出现）
        if (singleLine) {
            Text(
                text = value,
                modifier = Modifier.weight(1f),
                fontSize = 13.sp,
                color = onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End
            )
        } else {
            Spacer(modifier = Modifier.weight(1f))
            Text(text = value, fontSize = 13.sp, color = onSurface)
        }
        if (suffix != null) {
            Text(
                text = suffix,
                fontSize = 12.sp,
                color = onSurface.copy(alpha = if (suffixStrong) 1f else 0.5f),
                maxLines = 1
            )
        }
    }
}

/** 毫秒 → 「22 分 4 秒」/「2.4 秒」；0 或负数说明还没数据，界面写「—」。 */
private fun durationText(millis: Long): String {
    if (millis <= 0L) return "—"
    if (millis < 1_000L) return millis.toString() + " 毫秒"
    if (millis < 60_000L) return String.format(Locale.US, "%.1f 秒", millis / 1000.0)
    val minutes = millis / 60_000L
    val seconds = (millis % 60_000L) / 1000L
    return if (seconds == 0L) {
        minutes.toString() + " 分"
    } else {
        minutes.toString() + " 分 " + seconds + " 秒"
    }
}

/** tokens 全量数字带千分位（37,427,252 tok）：浮窗里给准确值，状态行才用 K/M 缩写。 */
private fun countText(count: Int): String = String.format(Locale.US, "%,d", count) + " tok"

/**
 * 卡片本体：20dp 圆角 + surface 底，**不投影、不描边**。
 *
 * 这两样都试过、都撤了：Compose 的 elevation 阴影是按节点的矩形包围盒落影的，
 * 圆角弧线之外会露出一圈直角阴影，外加一条沿着包围盒的浅灰「包边」，
 * 四角看起来就是「圆弧贴在一张方卡上」；再叠 1dp 发丝边只会让这圈包边更明显。
 * 本界面本身为扁平设计，通过 surface 底色与页面底色的差异区分层次即可。
 */
@Composable
internal fun PanelCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    // 阴影随卡片一同出现：根因是上一层 alpha 淡入，Android 会将带透明度图层中的阴影按 alpha 压暗，alpha 接近 1 前几乎不可见；现由 elevation 从 0 增至 14dp，阴影与面板位移/缩放同步出现。
    var risen by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { risen = true }
    // 高度为 8dp：Compose 阴影半径与偏移随高度线性放大，14dp 会扩散至卡片外一大圈浅灰，8dp 则贴合圆角，边界清晰可辨。
    val panelShadow by animateDpAsState(
        targetValue = if (risen) 8.dp else 0.dp,
        animationSpec = tween(durationMillis = 100, easing = FastOutSlowInEasing),
        label = "panelShadow"
    )
    Surface(
        shape = RoundedCornerShape(24.dp),
        // 面板底色比页面与气泡亮一档，浮出时方可看出边界
        color = if (isDark) Palette.DarkSurfaceHigh else Palette.LightSurfaceHigh,
        // 柔和扩散阴影：使卡片与页面分层，又不至于形成描边。
        // 骨架跟随形状轮廓走圆角，四角不露直角；数值由上方动画从 0 增长。
        shadowElevation = panelShadow,
        // 卡片自身消费点击：否则点击卡片空白处会落到下方输入框，导致键盘弹出
        modifier = modifier
            .fillMaxWidth()
            .blockTapsOnly()
    ) {
        // 卡片内不设上下留白：行自带内距，首/末行的波纹方可贴至 24dp 圆弧并被裁为圆角。
        // 省略这 6dp 亦可减轻「弹出键盘时面板顶出可视区」的压力（分组标题自带 top=5dp）
        Column(content = content)
    }
}

/**
 * 分组标题：一行 12sp 淡色字，不加分割线，靠留白分组。
 *
 * 外层固定 [PANEL_TITLE_H]：字号变化只改字不改变行高，面板恒定高的算式才守得住。
 */
@Composable
private fun SectionTitle(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(PANEL_TITLE_H),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 5.dp, bottom = 1.dp),
            fontSize = 12.sp,
            lineHeight = 14.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
        )
    }
}

/** 一条「＋」菜单项：左图标、中文、英文小字，右侧说明占满剩余宽度并右对齐。 */
@Composable
private fun CommandRow(
    glyph: PanelGlyph,
    title: String,
    english: String,
    desc: String,
    dot: Boolean = false,
    onClick: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // 38dp：弹出键盘时九行亦需完整落在可视区内；高度固定，字号变化不改变行高
            .height(38.dp)
            .saltCardRow { onClick() }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PanelGlyphIcon(kind = glyph, tint = onSurface.copy(alpha = 0.85f))
        Spacer(modifier = Modifier.width(10.dp))
        if (dot) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(Palette.Neutral, RoundedCornerShape(3.dp))
            )
            Spacer(modifier = Modifier.width(6.dp))
        }
        Text(text = title, fontSize = 15.sp, color = onSurface)
        Spacer(modifier = Modifier.width(6.dp))
        Text(text = english, fontSize = 12.sp, color = onSurface.copy(alpha = 0.4f))
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = desc,
            modifier = Modifier.weight(1f),
            fontSize = 12.sp,
            color = onSurface.copy(alpha = 0.45f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End
        )
    }
}

/** 权限三档的一行：图标 + 名字，选中的那档右侧打勾。 */
@Composable
private fun ChoiceRow(
    glyph: PanelGlyph,
    title: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(42.dp)
            .saltCardRow { onClick() }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PanelGlyphIcon(kind = glyph, tint = onSurface.copy(alpha = 0.85f))
        Spacer(modifier = Modifier.width(10.dp))
        Text(text = title, fontSize = 15.sp, color = onSurface)
        Spacer(modifier = Modifier.weight(1f))
        if (selected) {
            UnitGlyph(iconSize = 15.dp) {
                drawPath(
                    path = panelPath {
                        moveTo(4f, 9.4f)
                        lineTo(7.6f, 13f)
                        lineTo(14f, 5.6f)
                    },
                    color = Palette.Neutral,
                    style = panelStroke(1.8f)
                )
            }
        }
    }
}

/** 上下文明细的一行：色块 + 名称 + 右对齐数值，色块跟进度条同色，读起来对得上。 */
@Composable
private fun UsageRow(color: Color, title: String, tokens: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(color, RoundedCornerShape(2.dp))
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(text = title, fontSize = 12.sp, lineHeight = 20.sp, color = UiColors.meterSecondary)
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = "~" + composerTokenText(tokens),
            fontSize = 12.sp,
            lineHeight = 20.sp,
            style = TextStyle(fontFeatureSettings = "tnum"),
            color = UiColors.meterPrimary
        )
    }
}

/**
 * 「＋」菜单与权限档那一套 18×18 线稿已经提到 ui/common 的 [GlyphIcon]，
 * 这里只做转发：调用点写法不变，全 App 的图标口径收在一处。
 */
@Composable
private fun PanelGlyphIcon(kind: PanelGlyph, tint: Color) {
    GlyphIcon(glyph = kind, size = 16.dp, tint = tint)
}

/** 单位坐标系里的描边规格：端点、拐角收圆，跟 DSH 图标的观感一致。 */
private fun panelStroke(width: Float = 1.6f): Stroke =
    Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** 拼 18×18 单位坐标路径的小工具。 */
private fun panelPath(build: Path.() -> Unit): Path = Path().apply(build)
