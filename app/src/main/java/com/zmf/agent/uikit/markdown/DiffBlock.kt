package com.zmf.agent.uikit.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.uikit.common.saltRowClickable
import com.zmf.agent.uikit.theme.UiColors

/**
 * 工具卡的展开体：统一差异逐行渲染。
 *
 * 与 DSH 的 `DiffBlock` 同构——每文件一行路径头，之后按删除 / 新增 / 上下文三类逐行，
 * 相邻块之间插 `⋯` 空档，**不显示行号**；超过 [maxLines] 时取头尾两段、中间折叠，
 * 折叠行由卡内第二道「展开其余 N 行」开关放回（对应 DSH 的 `FoldToggle`）。
 *
 * 配色只取主题语义色：新增行用 [UiColors.success]、删除行用 `colorScheme.error`，
 * 且只以 12% 淡底铺整行、正文仍用中性墨色——11sp 的绿字在浅底上撑不住 4.5:1，
 * 语义由底色的行宽承担，文字的对比度不被牺牲。
 *
 * @param hunks 要渲染的改动；为空时不占位。
 * @param modifier 外层修饰符。
 * @param containerColor 差异体底色，通常与卡内其他正文区同一档。
 * @param maxLines 折叠前可见的行数上限（含路径头与空档）。
 * @param stateKey 内层折叠状态的记忆键；同一张卡的参数变化时用它区分。
 */
@Composable
fun DiffBlock(
    hunks: List<DiffHunk>,
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Transparent,
    maxLines: Int = CHAT_DIFF_MAX_LINES,
    stateKey: Any? = null
) {
    val rows = remember(hunks) { diffRows(hunks) }
    if (rows.isEmpty()) return
    var expanded by rememberSaveable(stateKey) { mutableStateOf(false) }
    val viewport = remember(rows, maxLines, expanded) { diffViewport(rows, maxLines, expanded) }
    val addTint = UiColors.success.copy(alpha = 0.12f)
    val delTint = MaterialTheme.colorScheme.error.copy(alpha = 0.12f)
    val ink = MaterialTheme.colorScheme.onSurface
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(containerColor, RoundedCornerShape(10.dp))
            .padding(vertical = 4.dp)
    ) {
        viewport.head.forEach { row -> DiffLine(row, ink, addTint, delTint) }
        if (viewport.hidden > 0) {
            Text(
                text = if (expanded) "收起" else "展开其余 " + viewport.hidden + " 行",
                fontSize = 11.sp,
                color = ink.copy(alpha = 0.45f),
                modifier = Modifier
                    .fillMaxWidth()
                    .saltRowClickable(RoundedCornerShape(6.dp)) { expanded = !expanded }
                    .padding(horizontal = 10.dp, vertical = 3.dp)
            )
        }
        viewport.tail.forEach { row -> DiffLine(row, ink, addTint, delTint) }
    }
}

/** 一行差异：前缀按类别补（删除 `- `、新增 `+ `、上下文两个空格），底色按类别铺整行。 */
@Composable
private fun DiffLine(row: DiffRow, ink: Color, addTint: Color, delTint: Color) {
    val prefix = when (row.kind) {
        DiffRowKind.DEL -> "- "
        DiffRowKind.ADD -> "+ "
        DiffRowKind.CONTEXT -> "  "
        DiffRowKind.PATH, DiffRowKind.GAP -> ""
    }
    val background = when (row.kind) {
        DiffRowKind.DEL -> delTint
        DiffRowKind.ADD -> addTint
        else -> Color.Transparent
    }
    val color = when (row.kind) {
        DiffRowKind.PATH -> ink.copy(alpha = 0.5f)
        DiffRowKind.GAP -> ink.copy(alpha = 0.32f)
        DiffRowKind.CONTEXT -> ink.copy(alpha = 0.62f)
        else -> ink.copy(alpha = 0.82f)
    }
    Text(
        text = prefix + row.text,
        modifier = Modifier
            .fillMaxWidth()
            .background(background)
            .padding(horizontal = 10.dp, vertical = 1.dp),
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        color = color
    )
}
