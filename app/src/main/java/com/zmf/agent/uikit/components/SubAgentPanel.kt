package com.zmf.agent.uikit.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.uikit.theme.Palette
import com.zmf.agent.uikit.theme.UiColors
import com.zmf.agent.uikit.theme.baselineTextDensity
import kotlinx.coroutines.delay

/** 面板成员行状态：运行中、完成、失败。 */
enum class SubAgentRowState { RUNNING, DONE, FAILED }

/**
 * 子智能体面板的一行数据。
 *
 * 面板只读摘要，不持有正文；标题、状态、起止时间与归档标记均由调用方从摘要索引或运行态合并后传入。
 */
data class SubAgentRowUi(
    val id: String,
    val title: String,
    val state: SubAgentRowState,
    val startedAt: Long,
    val finishedAt: Long,
    val archived: Boolean = false,
    val updatedAt: Long = 0L
)

private const val ROW_HEIGHT_DP = 38
private const val MAX_ROWS = 5

/**
 * 右上角胶囊与上下文洞察页共用的子智能体面板。
 *
 * 只保留「子智能体」标题、数量与成员行；成员行依次为状态图标、标题、用时与进入箭头。
 * 列表最大高度为 5 行，超出后列表内部滚动；归档成员保留并显示「已归档」。
 * 面板是紧凑的浮卡：固定设计字号，不随全局基准字号放大；宽度与行高均收窄。
 * 面板不提供清空、归档与恢复按钮，用户侧动作只有进入成员。
 */
@Composable
fun SubAgentPanel(
    rows: List<SubAgentRowUi>,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val baseDensity = LocalDensity.current
    val sorted = remember(rows) { rows.sortedByDescending { it.updatedAt } }
    val hasRunning = sorted.any { it.state == SubAgentRowState.RUNNING }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(hasRunning) {
        while (hasRunning) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    CompositionLocalProvider(LocalDensity provides baselineTextDensity(baseDensity)) {
        Surface(
            modifier = modifier
                .widthIn(min = 208.dp, max = 232.dp)
                .pointerInput(Unit) { detectTapGestures { } },
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(14.dp),
            shadowElevation = 2.dp,
            border = androidx.compose.foundation.BorderStroke(
                1.dp,
                if (isDark) Palette.DarkStroke else Palette.LightStroke
            )
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(30.dp)
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "子智能体",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = onSurface,
                        maxLines = 1,
                        softWrap = false
                    )
                    Spacer(Modifier.width(5.dp))
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .background(onSurface.copy(alpha = 0.08f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = sorted.size.toString(),
                            modifier = Modifier.offset(y = (-0.5).dp),
                            fontSize = 10.sp,
                            lineHeight = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = onSurface.copy(alpha = 0.65f),
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                if (sorted.isEmpty()) {
                    Text(
                        text = "暂无子智能体",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        fontSize = 11.sp,
                        color = onSurface.copy(alpha = 0.45f),
                        maxLines = 1,
                        softWrap = false
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = (ROW_HEIGHT_DP * MAX_ROWS).dp)
                    ) {
                        items(sorted, key = { it.id }) { row ->
                            SubAgentRow(
                                row = row,
                                now = now,
                                onOpen = { onOpen(row.id) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubAgentRow(
    row: SubAgentRowUi,
    now: Long,
    onOpen: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(ROW_HEIGHT_DP.dp)
            .clickable(onClick = onOpen)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SubAgentStateIcon(row.state)
        Spacer(Modifier.width(8.dp))
        Text(
            text = row.title.ifBlank { "子智能体" },
            modifier = Modifier.weight(1f),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = onSurface.copy(alpha = 0.92f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = if (row.archived) "已归档" else subAgentDurationText(row, now),
            fontSize = 11.sp,
            color = onSurface.copy(alpha = 0.45f),
            maxLines = 1,
            softWrap = false
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = "›",
            fontSize = 12.sp,
            color = onSurface.copy(alpha = 0.35f),
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun SubAgentStateIcon(state: SubAgentRowState) {
    val accent = UiColors.accentFg
    val success = UiColors.success
    val error = MaterialTheme.colorScheme.error
    val surface = MaterialTheme.colorScheme.surface
    // 运行态与 DSH 的 StateDot 同构：浅色整环作轨道，一段弧线绕环旋转。
    // 只有运行态才建立无限动画，完成与失败两态维持静态绘制。
    val rotation = if (state == SubAgentRowState.RUNNING) {
        val transition = rememberInfiniteTransition(label = "subAgentRunning")
        val angle by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1500, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "subAgentRunningAngle"
        )
        angle
    } else {
        0f
    }
    Canvas(modifier = Modifier.size(14.dp)) {
        // 取 DSH 状态图标的 24 单位比例：线宽 2、环外缘 10.5、画布 24。
        val stroke = size.width / 12f
        val inset = size.width / 16f
        val center = Offset(size.width / 2f, size.height / 2f)
        val radius = size.minDimension / 2f - inset - stroke / 2f
        when (state) {
            SubAgentRowState.RUNNING -> {
                drawCircle(
                    color = accent.copy(alpha = 0.25f),
                    radius = radius,
                    center = center,
                    style = Stroke(width = stroke)
                )
                drawArc(
                    color = accent,
                    startAngle = -90f + rotation,
                    sweepAngle = 110f,
                    useCenter = false,
                    topLeft = Offset(inset + stroke / 2f, inset + stroke / 2f),
                    size = Size(
                        size.width - inset * 2f - stroke,
                        size.height - inset * 2f - stroke
                    ),
                    style = Stroke(width = stroke, cap = StrokeCap.Round)
                )
            }
            SubAgentRowState.DONE -> {
                // 完成态为绿色圆环内嵌对号，与 DSH 的线稿状态图标一致；不再使用实心圆底。
                drawCircle(
                    color = success,
                    radius = radius,
                    center = center,
                    style = Stroke(width = stroke)
                )
                val check = Path().apply {
                    moveTo(size.width * 0.667f, size.height * 0.375f)
                    lineTo(size.width * 0.4375f, size.height * 0.604f)
                    lineTo(size.width * 0.333f, size.height * 0.5f)
                }
                drawPath(
                    path = check,
                    color = success,
                    style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
            SubAgentRowState.FAILED -> {
                drawCircle(color = error, radius = size.minDimension / 2f, center = center)
                val cross = Path().apply {
                    moveTo(size.width * 0.30f, size.height * 0.30f)
                    lineTo(size.width * 0.70f, size.height * 0.70f)
                }
                drawPath(
                    path = cross,
                    color = surface,
                    style = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round)
                )
                val cross2 = Path().apply {
                    moveTo(size.width * 0.70f, size.height * 0.30f)
                    lineTo(size.width * 0.30f, size.height * 0.70f)
                }
                drawPath(
                    path = cross2,
                    color = surface,
                    style = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }
    }
}

private fun subAgentDurationText(row: SubAgentRowUi, now: Long): String {
    val end = when {
        row.state == SubAgentRowState.RUNNING -> now
        row.finishedAt > 0L -> row.finishedAt
        else -> 0L
    }
    if (row.startedAt <= 0L || end <= 0L) return "—"
    val millis = (end - row.startedAt).coerceAtLeast(0L)
    val seconds = millis / 1000
    return when {
        seconds < 60 -> seconds.toString() + " 秒"
        seconds < 3600 -> (seconds / 60).toString() + " 分 " + (seconds % 60).toString() + " 秒"
        else -> (seconds / 3600).toString() + " 小时 " + ((seconds % 3600) / 60).toString() + " 分"
    }
}
