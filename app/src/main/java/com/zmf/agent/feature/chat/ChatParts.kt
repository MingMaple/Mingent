package com.zmf.agent.feature.chat

import com.zmf.agent.uikit.common.stableStatusBarPadding
import com.zmf.agent.uikit.components.FoldToggle
import com.zmf.agent.infra.image.decodeSampledBitmap
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.zmf.agent.core.store.PlanDoc
import com.zmf.agent.capability.subagent.SubAgentNotices
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.capability.jobs.JobRegistry
import com.zmf.agent.capability.tts.TtsRuntime
import com.zmf.agent.capability.tts.TtsScript
import com.zmf.agent.capability.tts.TtsSource
import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.FigureRef
import com.zmf.agent.core.model.ORIGIN_JOB
import com.zmf.agent.core.model.ORIGIN_RECOVERY
import com.zmf.agent.core.model.ORIGIN_SUBAGENT
import com.zmf.agent.core.model.isToolImageCarrier
import com.zmf.agent.core.text.MarkdownPlainText
import com.zmf.agent.uikit.components.salt.SaltSwitch
import com.zmf.agent.uikit.theme.Motion
import com.zmf.agent.uikit.theme.Palette
import com.zmf.agent.uikit.theme.UiColors
import com.zmf.agent.uikit.gesture.blockHorizontalAtEdge
import com.zmf.agent.uikit.icons.fileIconOf
import com.zmf.agent.uikit.layout.LocalUiWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import com.zmf.agent.uikit.markdown.MarkdownText
import com.zmf.agent.uikit.common.NoticeCenter

@Composable
internal fun ChatTopBar(
    viewModel: ChatViewModel,
    onMenuClick: () -> Unit,
    /** 覆盖式抽屉才需要菜单按钮；横屏常驻抽屉时隐藏，把宽度留给入口与状态点。 */
    menuVisible: Boolean = true,
    /** 横屏高度紧凑时收紧纵向内距，触摸目标不缩小。 */
    compact: Boolean = false,
    /** 轨迹以右侧辅窗格存在时才提供顶栏入口（该模式下没有整屏左滑手势）。 */
    traceAvailable: Boolean = false,
    onTraceClick: () -> Unit = {},
    /** 子智能体总数：0 时右上角不出现胶囊（跑完也留着，方便回看对话）。 */
    subAgentCount: Int,
    /** 其中正在运行的数量，只用来决定指示灯颜色。 */
    subAgentRunning: Int,
    onSubAgentClick: () -> Unit,
    /** 当前会话已产出的计划：无任何计划时右上角按钮不保留位置。 */
    plans: List<PlanDoc>,
    onPlanClick: () -> Unit,
    /** 内置浏览器中是否存在活动页面：存在时才显示网页图标。 */
    browserOpen: Boolean,
    onBrowserClick: () -> Unit,
    /** 已打开的预览标签数：为 0 时不显示预览入口（没有可看的内容就不占位）。 */
    previewCount: Int = 0,
    onPreviewClick: () -> Unit = {}
) {
    // 状态点：请求中蓝 / 网络或请求失败红 / 其余绿
    val dotColor = when {
        viewModel.isStreaming -> UiColors.accentFg
        !viewModel.networkAvailable -> MaterialTheme.colorScheme.error
        viewModel.lastRequestOk == false -> MaterialTheme.colorScheme.error
        else -> UiColors.success
    }
    // 顶栏按系统状态栏的实际高度留白，与设备无关：stableStatusBarPadding 竖屏取「忽略可见性」
    // 的 inset（状态栏临时出现时不跳动），横屏沿用按可见性计算的 inset（常态为 0）。
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .stableStatusBarPadding()
            // 固定顶栏高度：常规 48dp、紧凑 36dp，字号变化不改变栏高与图标位置
            .height(if (compact) 36.dp else 48.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (menuVisible) {
            Text(
                text = "☰",
                modifier = Modifier.clickable(onClick = onMenuClick).padding(horizontal = 8.dp, vertical = 4.dp),
                fontSize = 20.sp,
                color = MaterialTheme.colorScheme.onBackground
            )
        }
        // 中间不放置「Agent」标题：两侧 Spacer 支撑，☰ 在左、状态点在右
        Spacer(Modifier.weight(1f))
        Spacer(Modifier.weight(1f))
        // 子智能体胶囊：只要还有记录就留着，点了展开卡片（状态点保持最右）
        if (subAgentCount > 0) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onSubAgentClick() }
                    // 固定 34dp：14sp 基准下的胶囊高度，字号变化不再改变高度
                    .height(34.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .background(
                            if (subAgentRunning > 0) UiColors.accentFg else UiColors.success,
                            CircleShape
                        )
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = subAgentCount.toString() + " 个子智能体",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                )
            }
            Spacer(Modifier.width(10.dp))
        }
        // 三枚入口按体系中固定的顺序排列：计划 → 浏览 → 预览。
        // 只在各自确有内容时出现：挂一枚点不开的淡色图标，会暗示此处不可交互
        if (plans.isNotEmpty()) {
            PlanGlyph(onClick = onPlanClick)
            Spacer(Modifier.width(10.dp))
        }
        // 网页图标：只有存在活着的页面时才出现。它出现在「从浏览页返回主页之后」，
        // 语义为「网页仍打开，点击即返回」，因此绘制窗口而不是链接
        if (browserOpen) {
            BrowserGlyph(onClick = onBrowserClick)
            Spacer(Modifier.width(10.dp))
        }
        // 预览入口：统计预览页里的全部标签（文件标签页与管理页合计），两者都不存在时消失。
        // 管理页由控制台或预览页标签区加号打开，出现即点亮图标（用户口径的图标判据统一在此一处）。
        if (previewCount > 0) {
            FilesGlyph(onClick = onPreviewClick)
            Spacer(Modifier.width(10.dp))
        }
        // 轨迹辅窗格模式没有整屏左滑手势，入口放在顶栏；覆盖式与整屏滑入模式不出现
        if (traceAvailable) {
            TraceGlyph(onClick = onTraceClick)
            Spacer(Modifier.width(10.dp))
        }
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(dotColor, CircleShape)
        )
        Spacer(Modifier.width(8.dp))
    }
}

/**
 * 右上角的「计划」按钮：一张手画的清单图标（外框 + 三条横线）。
 *
 * 为什么用 Canvas 而不是 emoji/文字：这一排只有状态点和一个胶囊，混进一个字符图标会显得字号不齐；
 * 手画的和抽屉里那几个图形是同一套语言。
 *
 * 取 [Palette.Neutral]，与 [BrowserGlyph] 同色：这一排是「入口」不是「状态」，
 * 绿只留给最右边的状态点；入口图标跟着自己的深/浅中性走，不单独染色。
 */
@Composable
internal fun PlanGlyph(onClick: () -> Unit) {
    // 仅在该计划确实存在时绘制，因此不存在淡色空态
    val color = Palette.Neutral
    val strokeWidth = with(LocalDensity.current) { 1.5.dp.toPx() }
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(17.dp)) {
            val w = size.width
            val h = size.height
            val corner = CornerRadius(2.5.dp.toPx())
            drawRoundRect(
                color = color,
                topLeft = Offset(0.5.dp.toPx(), 0.5.dp.toPx()),
                size = Size(w - 1.dp.toPx(), h - 1.dp.toPx()),
                cornerRadius = corner,
                style = Stroke(width = strokeWidth)
            )
            // 三条横线：间距 3.5dp，长度递减，读起来像一份条目清单
            for (index in 0 until 3) {
                val y = h * 0.32f + index * 3.6.dp.toPx()
                val right = w - if (index == 2) 5.dp.toPx() else 3.5.dp.toPx()
                drawLine(
                    color = color,
                    start = Offset(3.5.dp.toPx(), y),
                    end = Offset(right, y),
                    strokeWidth = strokeWidth
                )
            }
        }
    }
}

/**
 * 右上角的「网页」图标：地球形线稿（外圈圆 + 赤道线 + 经线弧）。
 *
 * 仅在浏览器存在页面时出现。用户从浏览页返回主页后，该图标是「网页仍打开，点击即返回」
 * 的唯一入口；线宽与 PlanGlyph 一致，同一行内视觉不冲突。
 */
@Composable
internal fun BrowserGlyph(onClick: () -> Unit) {
    val color = Palette.Neutral
    val strokeWidth = with(LocalDensity.current) { 1.5.dp.toPx() }
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(17.dp)) {
            val w = size.width
            val h = size.height
            val half = 0.5.dp.toPx()
            drawCircle(
                color = color,
                radius = w / 2f - half,
                center = Offset(w / 2f, h / 2f),
                style = Stroke(width = strokeWidth)
            )
            drawLine(
                color = color,
                start = Offset(half, h / 2f),
                end = Offset(w - half, h / 2f),
                strokeWidth = strokeWidth
            )
            drawOval(
                color = color,
                topLeft = Offset(w * 0.28f, half),
                size = Size(w * 0.44f, h - half * 2),
                style = Stroke(width = strokeWidth)
            )
        }
    }
}

/**
 * 右上角的「轨迹」入口：一条竖线串三颗圆点，表示一轮里的时间线。
 *
 * 与计划、网页两枚图标同一套线宽与颜色；仅在轨迹以右侧辅窗格展示时出现。
 */
@Composable
internal fun TraceGlyph(onClick: () -> Unit) {
    val color = Palette.Neutral
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(17.dp)) {
            val w = size.width
            val h = size.height
            val stroke = 1.5.dp.toPx()
            val x = w * 0.32f
            drawLine(
                color = color,
                start = Offset(x, h * 0.12f),
                end = Offset(x, h * 0.88f),
                strokeWidth = stroke,
                cap = StrokeCap.Round
            )
            for (index in 0 until 3) {
                drawCircle(
                    color = color,
                    radius = 1.6.dp.toPx(),
                    center = Offset(x, h * (0.18f + index * 0.32f))
                )
                drawLine(
                    color = color.copy(alpha = 0.75f),
                    start = Offset(x + 3.dp.toPx(), h * (0.18f + index * 0.32f)),
                    end = Offset(w - 0.5.dp.toPx(), h * (0.18f + index * 0.32f)),
                    strokeWidth = stroke
                )
            }
        }
    }
}

/**
 * 右上角的「预览」入口：一叠纸（前一张右上角折起，后一张只露出左边与下边）。
 *
 * 与计划、网页、轨迹同一套线宽与颜色；没有任何打开的标签时不绘制。
 * 不画正文横线：17dp 下「圆角矩形 + 横线」与计划图标几乎同形，靠折角与叠层才分得开。
 */
@Composable
internal fun FilesGlyph(onClick: () -> Unit) {
    val color = Palette.Neutral
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(17.dp)) {
            val w = size.width
            val h = size.height
            val stroke = 1.5.dp.toPx()
            val left = w * 0.24f
            val right = w * 0.92f
            val top = h * 0.08f
            val bottom = h * 0.8f
            val fold = w * 0.34f
            // 后一张纸：只露出左边与下边，读作「一叠」而不是单页
            drawPath(
                path = Path().apply {
                    moveTo(left - 2.4.dp.toPx(), top + 2.6.dp.toPx())
                    lineTo(left - 2.4.dp.toPx(), bottom + 2.dp.toPx())
                    lineTo(right - 2.dp.toPx(), bottom + 2.dp.toPx())
                },
                color = color.copy(alpha = 0.6f),
                style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
            // 前一张纸：右上角留出折角缺口
            drawPath(
                path = Path().apply {
                    moveTo(left, top)
                    lineTo(right - fold, top)
                    lineTo(right, top + fold)
                    lineTo(right, bottom)
                    lineTo(left, bottom)
                    close()
                },
                color = color,
                style = Stroke(width = stroke, join = StrokeJoin.Round)
            )
            // 折角的两条边
            drawPath(
                path = Path().apply {
                    moveTo(right - fold, top)
                    lineTo(right - fold, top + fold)
                    lineTo(right, top + fold)
                },
                color = color,
                style = Stroke(width = stroke, join = StrokeJoin.Round)
            )
        }
    }
}
/** 极简弹窗：没有标题、没有按钮，只有可点的行；点外部或返回键关闭。 */
@Composable
internal fun MinimalDialog(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.86f),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                content = content
            )
        }
    }
}

/**
 * 体积文案：按量级给 KB / MB / GB，MB 以上取整：仅用于判断「包体是否偏大」，
 * 精确到小数反而无法体现差别（与 SentFileCard 的规则相同，但该处为单个附件，保留一位小数）。
 */
internal fun exportSizeText(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L ->
        "%.1f".format(Locale.US, bytes / 1024.0 / 1024.0 / 1024.0) + "GB"
    bytes >= 1024L * 1024L -> ((bytes + 1024L * 1024L / 2L) / (1024L * 1024L)).toString() + "MB"
    bytes >= 1024L -> ((bytes + 512L) / 1024L).toString() + "KB"
    else -> bytes.toString() + "B"
}

/** 导出选项的一行：左边标题+一句提示，右边 Salt 风开关。 */
@Composable
internal fun BackupToggleRow(
    title: String,
    hint: String,
    checked: Boolean,
    onToggle: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = hint,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
            )
        }
        SaltSwitch(checked = checked, onCheckedChange = { onToggle() })
    }
}

/** 待发送缩略图统一 64dp 见方：和文件 chip 一样高，同一行里不会一高一矮。 */
internal val PendingThumbSide = 64.dp

/** 待发送的单个附件：文件与图片排在同一行，因此需要统一的表现形式。 */
internal data class PendingEntry(
    val pending: PendingFile,
    val isImage: Boolean,
    /** 在其所属队列中的索引：删除经由 detachFile / detachImage，按此规则定位。 */
    val index: Int,
    /** 文件落进工作区的时刻，用来还原「文件与图片谁先加的」。 */
    val stamp: Long
)

/**
 * 把分开存的两条队列拼成一条「按添加顺序」的列表。
 *
 * ViewModel 里 attachments 与 pendingImages 是两个列表，谁先谁后没有记录；
 * 好在两者都是「选完立刻复制/压图进工作区」，所以文件系统的 lastModified 就是添加时刻
 * （图片名里也带这串毫秒，口径一致）。同一时刻（粗粒度文件系统只精确到秒）按「文件在前」兜底，
 * 保证同样的输入每次排出来同一样。
 */
internal fun mergePending(
    root: File,
    files: List<PendingFile>,
    images: List<PendingFile>
): List<PendingEntry> {
    val out = ArrayList<PendingEntry>(files.size + images.size)
    files.forEachIndexed { i, p -> out.add(PendingEntry(p, false, i, stampOf(root, p))) }
    images.forEachIndexed { i, p -> out.add(PendingEntry(p, true, i, stampOf(root, p))) }
    out.sortWith(compareBy({ it.stamp }, { if (it.isImage) 1 else 0 }))
    return out
}

/** 取不到（文件已被清除）时视为最早，至少不会遗漏该项。 */
internal fun stampOf(root: File, pending: PendingFile): Long =
    runCatching { File(root, pending.relPath).lastModified() }.getOrDefault(0L)

/**
 * 待发送图片的缩略图：固定 64dp 见方、圆角 12dp。
 *
 * 尺寸固定而不是按原图比例：该行还包含文件 chip，比例尺寸会使整行高度不一致；
 * 同时不绘制任何白色或半透明白色底：此前该底色会覆盖相邻的文件 chip，形成两个层次。
 * 解码只在 bitmaps 为空（文件不存在或不是图片）时才画一块占位灰，仍可点击 ✕ 删除。
 */
@Composable
internal fun PendingImageThumb(
    relPath: String,
    root: File,
    onClick: () -> Unit,
    onRemove: () -> Unit
) {
    val bitmap = rememberThumbnail(File(root, relPath), THUMB_EDGE_PX)
    val onSurface = MaterialTheme.colorScheme.onSurface
    Box(modifier = Modifier.size(PendingThumbSide)) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(RoundedCornerShape(12.dp))
                .then(if (bitmap == null) Modifier.background(onSurface.copy(alpha = 0.12f)) else Modifier)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(text = "图片", fontSize = 12.sp, color = onSurface.copy(alpha = 0.5f))
            }
        }
        // 删除键压在右上角：底色只是一层深色半透明，够看清又不抢图片
        Text(
            text = "✕",
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(2.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.35f))
                .clickable(onClick = onRemove)
                .padding(horizontal = 4.dp, vertical = 1.dp),
            fontSize = 10.sp,
            color = Palette.OnAccent
        )
    }
}

/**
 * 待发送的文件 chip：类型图标 + 名字 + 角上的 ✕，和图片缩略图同一行排。
 *
 * 图标按 [com.zmf.agent.core.model.FileKinds] 判定类别（同一张后缀表，不另写一套）：
 * 只写文件名的 chip 读不出「这是什么」，加上一枚类型图标后，md / pdf / 表格一眼可分。
 */
@Composable
internal fun PendingFileChip(name: String, onRemove: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            // 固定容器高 36dp：行高 24sp，上下余量由居中分配，字号变化只放大文字
            .height(36.dp)
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = fileIconOf(name),
            contentDescription = null,
            modifier = Modifier
                .size(14.dp)
                .padding(end = 0.dp),
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = name,
            modifier = Modifier.widthIn(max = 140.dp),
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = "✕",
            modifier = Modifier
                .clickable(onClick = onRemove)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
        )
    }
}

/**
 * 列表项：用户消息单独一行；一个助手回合 = 到下一条提问之前的全部内容。
 *
 * [UserItem.roundsFromEnd] 是这条提问距离最新一轮的轮次差（最新一条为 0）：
 * 气泡折叠阈值按它分两档，比每次从后向前遍历消息更高效，也能在列表复用后保持稳定。
 */
internal sealed interface ChatItem {
    data class UserItem(
        val index: Int,
        val message: ChatMessage,
        val roundsFromEnd: Int = 0
    ) : ChatItem

    /**
     * 一个助手回合。[trigger] 非空表示这一轮由系统转交通知触发（后台任务结算、子智能体结论回传）：
     * 该通知本身不画成用户气泡，只在回合上方留一行说明（与 DSH 的触发说明一致）。
     */
    data class AssistantItem(
        val indices: List<Int>,
        val userIndex: Int,
        val trigger: String? = null
    ) : ChatItem

    /**
     * 消息流顶部的单行状态按钮（与 DSH 同构）。
     *
     * 它**不是**摘要行、也不显示条数与时间：只表示「更早还有内容 + 现在能不能取」。
     * 为什么不做「收敛成 N 条」的摘要行：DSH 实测就没有这种行，历史行一律保留，
     * 折叠只发生在请求视图（`summaryUpTo`）那一层。
     */
    data class LoadEarlier(val state: EarlierState) : ChatItem
}

/** 折叠行的五态（文案见 [ChatMessageList]）。 */
internal enum class EarlierState { IDLE, LOADING, BUSY, ERROR, END }


/**
 * 系统转交通知（后台任务结算、子智能体结论、崩溃恢复标记）的说明文案；null 表示不是这类消息。
 *
 * 它们不是用户发言：主页跳过气泡、只在紧随其后的回合上方留一行触发说明；
 * 小窗等其它渲染路径同样按此判据跳过，避免同一条通知在不同界面呈现出两种身份。
 */
internal fun userNoticeLabel(message: ChatMessage): String? {
    if (message.role != "user") return null
    // 旧数据没有 origin 标记：按固定抬头识别，历史里那几条也不再画成用户气泡
    return when {
        message.origin == ORIGIN_JOB ||
            (message.programmatic && message.content.startsWith(JobRegistry.NOTICE_PREFIX)) ->
            "后台任务状态更新"
        message.origin == ORIGIN_SUBAGENT ||
            (message.programmatic && message.content.startsWith(SubAgentNotices.NOTICE_PREFIX)) ->
            "子智能体结论回传"
        // P32：崩溃恢复的中断标记（合成 closer）。画成触发行而不是用户气泡，
        // 让「上次中断过」在界面上一眼可见；正文已告知模型不要盲目重试
        message.origin == ORIGIN_RECOVERY -> "上次运行中断标记"
        else -> null
    }
}

internal fun buildChatItems(all: List<ChatMessage>, hasMore: Boolean = false): List<ChatItem> {
    val out = ArrayList<ChatItem>()
    if (hasMore) out.add(ChatItem.LoadEarlier(EarlierState.IDLE))
    var i = 0
    var lastUserIndex = -1
    // 系统转交通知不是用户发言：跳过气泡，只在紧随其后的回合上方留一行触发说明（见 [userNoticeLabel]）。
    val noticeLabel: (ChatMessage) -> String? = ::userNoticeLabel
    // 先数一遍总轮数：轮次差 = 总数 - 当前序号 - 1，单次遍历即可，不必每条消息再扫一次
    // 图片回填消息不算一轮（它不是用户开口，见 [isToolImageCarrier]）
    val totalRounds = all.count { noticeLabel(it) == null && !isToolImageCarrier(it) && it.role == "user" }
    var roundOrdinal = 0
    var trigger: String? = null
    while (i < all.size) {
        val message = all[i]
        when {
            noticeLabel(message) != null -> {
                trigger = noticeLabel(message)
                i++
            }

            // 工具图片回填：图片已画在该工具卡内部（与 DSH 的 tool.call.images 同构），
              // 这条消息本身不渲染任何元素——既不画气泡，也不画触发行。
            isToolImageCarrier(message) -> i++

            message.role == "user" -> {
                lastUserIndex = i
                out.add(ChatItem.UserItem(i, message, totalRounds - roundOrdinal - 1))
                roundOrdinal++
                i++
            }

            message.role == "assistant" -> {
                val indices = ArrayList<Int>()
                // 通知夹在回合中间时同样跳过：它与前后两段助手内容属于同一轮。
                // 普通用户消息必须终止收集：否则相邻回合被并成一条，后续提问的气泡连同轮次边界一起消失
                while (i < all.size &&
                    (all[i].role != "user" || noticeLabel(all[i]) != null || isToolImageCarrier(all[i]))
                ) {
                    if (all[i].role == "assistant") indices.add(i)
                    val label = noticeLabel(all[i])
                    if (label != null) trigger = label
                    i++
                }
                if (indices.isNotEmpty()) {
                    out.add(ChatItem.AssistantItem(indices, lastUserIndex, trigger))
                    trigger = null
                }
            }

            else -> i++
        }
    }
    return out
}

/** 已发送图片缩略图的边长：恒定值，不管原图多大、长宽比多少，发出去都占同样大的一块。 */
internal val SentThumbSide = 96.dp

/** 缩略图与文件卡共用的圆角。 */
internal val SentCardShape = RoundedCornerShape(14.dp)

/** 文件卡的固定宽度：名字再长也不撑宽，超出用省略号。 */
internal val SentFileCardWidth = 168.dp

/**
 * 一条用户消息 = 竖排两块：上面是附件卡行（文件卡 + 图片缩略图，超出横滑），下面是文字气泡。
 *
 * 卡片在前、文字在后，沿用 DeepSeek 手机端的顺序：图片与文件是「随这条消息一并发送的附件」，
 * 不属于气泡中的内容。无文字时整块不绘制气泡：纯图片消息不保留空白气泡。
 */
@Composable
internal fun UserRow(
    message: ChatMessage,
    // 距离最新一轮的轮次差：0 = 最新一条提问。折叠触发点按它分三档
    roundsFromEnd: Int,
    imageRoot: File,
    onCopy: (String) -> Unit,
    onSelectText: (String) -> Unit,
    onRollback: () -> Unit,
    onImageClick: (List<String>, Int, Rect?) -> Unit,
    onImageLongPress: (String, Offset) -> Unit,
    onOpenFile: (String) -> Unit
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val bubbleColor = if (isDark) Palette.BubbleUserDark else Palette.BubbleUserLight
    val text = userBubbleText(message)
    // 折叠约定：按轮次差分三档，阈值随「离当前越近越宽松」递增——
    // 本轮（轮次差 0）超过屏高 80% 才折，最近两轮（1–2）取 60%，三轮以前（≥3）取 45%。
    // 折叠点落在整段末尾（由 MarkdownText 按块取整），不会出现「最后一行只剩半个字」。
    // 展开态只活在这一屏，列表滚走再回来回到折叠态。
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val foldRatio = when {
        roundsFromEnd >= 3 -> 0.45f
        roundsFromEnd >= 1 -> 0.60f
        else -> 0.80f
    }
    val foldAt = screenHeight * foldRatio
    // 折叠高度按当前正文实际字号折算为 dp：九行（1.45 倍行高），并受屏高 45% 封顶。
    // 按 TextUnit 折算为 dp，折叠高度随基准字号同步。
    val bodyFontSize = 15.sp
    val foldedHeight = minOf(
        with(LocalDensity.current) { (bodyFontSize * 1.45f).toDp() } * 9f,
        screenHeight * 0.45f
    )
    var expanded by rememberSaveable { mutableStateOf(false) }
    // 附件从正文那段说明反向解析：发送时「附件在前、图片在后」拼进 prompt，这里保持同一顺序
    val files = remember(message.content) { attachmentPaths(message) }
    val images = message.images
    val bubbleShape = RoundedCornerShape(
        topStart = 20.dp,
        topEnd = 20.dp,
        bottomStart = 20.dp,
        bottomEnd = 6.dp
    )

    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Column(
            modifier = Modifier.widthIn(max = LocalUiWindow.current.userBubbleMaxWidth),
            horizontalAlignment = Alignment.End
        ) {
            if (files.isNotEmpty() || images.isNotEmpty()) {
                // 与待发附件行相同：拦截器与横向行共用一份 state，到达边界后的余量就地消耗
                val rowScroll = rememberScrollState()
                Row(
                    modifier = Modifier
                        .blockHorizontalAtEdge(rowScroll)
                        .horizontalScroll(rowScroll)
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    files.forEach { rel ->
                        // 预览层按绝对路径定位文件；附件在消息里存的是相对工作区的路径
                        SentFileCard(
                            relPath = rel,
                            root = imageRoot,
                            onClick = { onOpenFile(File(imageRoot, rel).absolutePath) }
                        )
                    }
                    images.forEachIndexed { index, rel ->
                        SentImageThumb(
                            relPath = rel,
                            root = imageRoot,
                            onTap = { rect -> onImageClick(images, index, rect) },
                            onLongPress = { anchor -> onImageLongPress(rel, anchor) }
                        )
                    }
                }
            }
            if (text.isNotEmpty()) {
                if (files.isNotEmpty() || images.isNotEmpty()) Spacer(Modifier.height(8.dp))
                // 动作按钮置于气泡尾部，不依赖长按弹窗：
                // 用户看到那一行图标就知道能做什么，不用先猜「可以长按」
                // 不用 Surface：它的 shape 会挂一层裁剪图层（graphicsLayer + clip），
                // 气泡展开到十几屏高时这层图层的尺寸也涨到几万像素，那之后的子节点
                // 连点击都收不到（27187px 的气泡实测：按钮看得见、点不动）。
                // background(color, shape) 画出来的圆角与 Surface 一致，且不建图层。
                Box(
                    // 展开 / 收起只动气泡高度：正文按整份排版好再逐步露出，不会重新折行
                    modifier = Modifier
                        .animateContentSize(
                        animationSpec = tween(180),
                        alignment = Alignment.TopStart
                    ).background(bubbleColor, bubbleShape)
                ) {
                    // 不在气泡里开竖向滚动：文字正常铺开，阅读交给整页列表。
                    // 超过 foldAt 时才折叠，折叠点取整段末尾（见 MarkdownText 的按块折叠）。
                    MarkdownText(
                        text = text,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        fontSize = bodyFontSize,
                        color = MaterialTheme.colorScheme.onSurface,
                        codeBackground = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                        // 用户输入的换行视为其排版：空行需可见（发送时已压缩为一个）
                        keepBlankLines = true,
                        foldAt = foldAt,
                        foldedHeight = foldedHeight,
                        expanded = expanded,
                        foldColor = bubbleColor,
                        foldToggle = {
                            FoldToggle(expanded = expanded, onClick = { expanded = !expanded })
                        }
                    )
                }
            }
            // 尾部动作行：右对齐并贴附自身气泡，时间位于最右
            MessageTailRow(
                at = clockText(message.createdAt),
                alignEnd = true,
                icons = listOf(TailIcon.COPY, TailIcon.SELECT_TEXT, TailIcon.ROLLBACK),
                onAction = { kind ->
                    when (kind) {
                        TailIcon.COPY -> onCopy(text)
                        TailIcon.SELECT_TEXT -> onSelectText(text)
                        TailIcon.ROLLBACK -> onRollback()
                        else -> Unit
                    }
                },
                usageAnchor = {}
            )
        }
    }
}

/**
 * user 气泡文字：移除「附件 / 图片已上传」两段说明（标记 + 路径行 + 尾巴提示）。这两段仅供模型通过 read_file 读取，界面以卡片与缩略图表达。
 * 用户正文位于两段说明之前，因此需按标记分别切分：从第一个标记一次性切至末尾会连同中间正文一并移除，导致 agent 已收到该句而界面无文字。
 */
internal fun userBubbleText(message: ChatMessage): String {
    var text = message.content
    // 图片段总在附件段之后，先切它不会打乱附件段的起点
    val imageCut = text.indexOf(IMAGE_PATHS_MARKER)
    if (imageCut >= 0) text = text.substring(0, imageCut)
    val fileCut = text.indexOf(ATTACHMENT_PATHS_MARKER)
    if (fileCut >= 0) text = text.substring(0, fileCut)
    // 批准执行时拼进去的计划正文：只给模型看，气泡里留一句「同意执行了哪一份」就够
    val planCut = text.indexOf(PLAN_DETAIL_MARKER)
    if (planCut >= 0) text = text.substring(0, planCut)
    return text.trimEnd()
}


/**
 * 这条消息带上的普通附件（工作区相对路径）。
 *
 * 正文里只留了「标记 + 一连串 - 路径」这段说明，界面要按它画文件卡，所以反向解析回来；
 * 解析口径与 ChatViewModel.attachmentPathsIn 一致（同一个标记、同一种行格式）。
 */
internal fun attachmentPaths(message: ChatMessage): List<String> {
    val start = message.content.indexOf(ATTACHMENT_PATHS_MARKER)
    if (start < 0) return emptyList()
    return message.content.substring(start + ATTACHMENT_PATHS_MARKER.length)
        .lines()
        .dropWhile { it.isBlank() }
        .takeWhile { it.startsWith("- ") }
        .map { it.removePrefix("- ").trim() }
        .filter { it.isNotEmpty() }
}

/**
 * 已发送的文件卡：固定宽度，图标 + 文件名单行省略 + 类型/大小副行。
 *
 * 大小取盘上的真实字节数（文件已经在工作区里），读不到就只写类型，不显示「0 B」：
 * 用户清理过附件之后，那张卡还在老会话里，写 0 B 会像「文件坏了」。
 */
@Composable
internal fun SentFileCard(relPath: String, root: File, onClick: (() -> Unit)? = null) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val name = relPath.substringAfterLast('/')
    val sizeText = remember(relPath, root) {
        val bytes = runCatching { File(root, relPath).length() }.getOrDefault(0L)
        when {
            bytes <= 0L -> ""
            bytes >= 1024L * 1024L -> "%.1f".format(Locale.US, bytes / 1024.0 / 1024.0) + " MB"
            else -> ((bytes + 1023L) / 1024L).toString() + " KB"
        }
    }
    val kind = name.substringAfterLast('.', "").uppercase(Locale.US).ifEmpty { "文件" }
    val subText = if (sizeText.isEmpty()) kind else kind + " · " + sizeText
    Column(
        modifier = Modifier
            .width(SentFileCardWidth)
            .clip(SentCardShape)
            .background(onSurface.copy(alpha = 0.07f))
            // 与图片缩略图同一入口：点卡片进入预览页，文件类型由预览层按扩展名分发
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 11.dp)
    ) {
        FileGlyph(tint = onSurface.copy(alpha = 0.55f))
        Spacer(Modifier.height(10.dp))
        Text(
            text = name,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = onSurface
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = subText,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = onSurface.copy(alpha = 0.5f)
        )
    }
}

/** 文件图标：一张纸 + 三行正文。工程里没有 material-icons 依赖，所以手画（同小窗那套做法）。 */
@Composable
internal fun FileGlyph(tint: Color) {
    Canvas(modifier = Modifier.size(width = 20.dp, height = 24.dp)) {
        val paperCorner = CornerRadius(4.dp.toPx(), 4.dp.toPx())
        drawRoundRect(color = tint.copy(alpha = 0.18f), cornerRadius = paperCorner)
        val lineHeight = 1.6.dp.toPx()
        val left = size.width * 0.24f
        val right = size.width * 0.76f
        listOf(0.32f, 0.52f, 0.72f).forEachIndexed { index, ratio ->
            drawRoundRect(
                color = tint,
                topLeft = Offset(left, size.height * ratio),
                // 最后一行略短，纸片才有「一页写完」的样子
                size = Size(if (index == 2) (right - left) * 0.62f else right - left, lineHeight),
                cornerRadius = CornerRadius(lineHeight / 2, lineHeight / 2)
            )
        }
    }
}

/**
 * 已发送的图片缩略图：边长恒定（[SentThumbSide]）、crop 填充，点开详情、长按弹菜单。
 *
 * 尺寸恒定是关键：按原图比例铺开时，一条消息中竖图与横图的高度可相差半屏，外观差异明显。
 * 手势走同一个 pointerInput（见 [pressOrTap]）：拆分为 clickable + 长按两个修饰符时，
 * 长按弹出菜单后手指一松，clickable 还会照常点一次，直接跳进详情页。
 */
@Composable
internal fun SentImageThumb(
    relPath: String,
    root: File,
    /** 回调带上缩略图在根坐标系中的矩形，供查看器做开关动画。 */
    onTap: (Rect) -> Unit,
    onLongPress: (Offset) -> Unit
) {
    val bitmap = rememberThumbnail(File(root, relPath), THUMB_EDGE_PX)
    val onSurface = MaterialTheme.colorScheme.onSurface
    // pointerInput(relPath) 不会因为重组而重启，回调必须走 rememberUpdatedState 才是最新的那一个
    val currentTap by rememberUpdatedState(onTap)
    val currentLongPress by rememberUpdatedState(onLongPress)
    var origin by remember { mutableStateOf(Offset.Zero) }
    val sidePx = with(LocalDensity.current) { SentThumbSide.toPx() }
    Box(
        modifier = Modifier
            .size(SentThumbSide)
            .onGloballyPositioned { origin = it.positionInRoot() }
            .clip(SentCardShape)
            .then(if (bitmap == null) Modifier.background(onSurface.copy(alpha = 0.12f)) else Modifier)
            .pointerInput(relPath) {
                // 锚点算成屏幕坐标（origin + 本节点内的落点），菜单才会弹在被按住的那一张旁边
                pressOrTap(
                    onTap = { currentTap(Rect(origin, Size(sidePx, sidePx))) },
                    onLongPress = { local -> currentLongPress(origin + local) }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(text = "图片", fontSize = 12.sp, color = onSurface.copy(alpha = 0.5f))
        }
    }
}

/**
 * 一个节点的「点击 / 长按」手势，两者只在同一个 pointerInput 里判。
 *
 * 长按成立后消费本次手势的剩余部分（直至抬手），因此松手不会再次触发点击；
 * 手指滑出阈值则两边都不触发，把滚动让给列表和横向卡片行。
 */
internal suspend fun PointerInputScope.pressOrTap(
    onTap: () -> Unit,
    onLongPress: (Offset) -> Unit
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val start = down.position
        val slop = viewConfiguration.touchSlop
        var dragged = false
        // 长按超时内盯着这次手势：抬手、滑走、第二根手指落下都判成「不是长按」
        val expired = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val change = event.changes.firstOrNull { it.id == down.id }
                    ?: return@withTimeoutOrNull false
                if (!change.pressed) return@withTimeoutOrNull false
                if (event.changes.count { it.pressed } > 1) return@withTimeoutOrNull false
                if (abs(change.position.x - start.x) > slop ||
                    abs(change.position.y - start.y) > slop
                ) {
                    dragged = true
                    return@withTimeoutOrNull false
                }
            }
            false
        }
        when {
            // 超时且未抬手 = 长按：消费后续事件，抬手不会再次触发点击
            expired == null -> {
                onLongPress(start)
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) break
                }
            }
            // 没滑走就抬手 = 点击
            !dragged -> onTap()
        }
    }
}

/**
 * 一个助手回合：思考窗口、正文气泡、工具卡按「真实到达顺序」混排，轮末折成一行计数。
 *
 * 这一层只负责三件事：把回合摊平（[buildTurnSegments]）、挂长按菜单、处理折叠状态；
 * 具体怎么画全部交给 [TurnStream]。摊平与折叠的口径见 TurnStream.kt 顶部那段说明。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AssistantRow(
    all: List<ChatMessage>,
    indices: List<Int>,
    streaming: Boolean,
    toolOutcomes: Map<String, Boolean>,
    /** 工作区根：产物路径按它解析成绝对路径。 */
    root: File,
    /** 点击产物卡片：由上层打开预览页。 */
    onOpenFile: (String) -> Unit,
    /**
     * 点击工具卡里的图片附件：由上层打开同一个图片查看器。null 表示不可点。
     *
     * 工具结果里的图片画在工具卡内（与 DSH 的 `tool.call.images` 同构），
     * 点击入口与用户上传的图片共用主页那一个查看器，不另起一套。
     */
    onOpenImage: ((List<String>, Int) -> Unit)? = null,
    /** 非空表示这一轮由后台任务结算通知触发：在回合上方留一行说明，不画用户气泡。 */
    trigger: String? = null,
    /** 语音朗读总开关：关闭时本行不出现喇叭入口，其余动作照旧。 */
    speakEnabled: Boolean = true,
    /** 会话 id：与首条消息下标拼成朗读的消息键，双击跳段据此判定「是否正在朗读本条」。 */
    sessionId: String = "",
    /** 复制本轮全部正文（用户在气泡里能看全的那些文字）。 */
    onCopy: (String) -> Unit,
    /** 朗读本轮全部正文：脚本按段落单元构建，同一时间只读一条，切换与停止由朗读运行时负责。 */
    onSpeak: (TtsScript) -> Unit,
    /** 选择文本：正文与思考一起交出去，选择页里再分两段。 */
    onSelectText: (String, String) -> Unit,
    /** 以这一轮为终点开一个新会话（分支）。 */
    onFork: (Int) -> Unit,
    /** 打开「本轮用量」伴随面板，第二个参数为该按钮在窗口中的位置。 */
    onUsage: (TurnUsageInfo, Offset) -> Unit
) {
    // 一轮按「到达顺序」摊平：每条消息里的思考 → 正文 → 它的工具调用，接着下一条。
    // 旧实现将所有思考拼接为一整段置于顶部、将工具卡全部放入同一气泡，界面顺序与真实
    // 发生顺序对不上；摊平之后界面顺序＝发生顺序：思考 → 工具 → 思考 → 工具 → 正文。
    val segments = buildTurnSegments(all, indices)
    // 长按菜单要的是「这一轮用户能挑走的文字」，所以正文与思考仍各自整轮拼接；
    // 但拼接只在复制 / 选择文本 / 动作行判空时真正取值，流式逐 token 重组不再付这份代价。
    // 惰性取值时读的是同一份消息列表，点击那一刻取到的仍是最新内容，菜单不会拿到旧文本。
    val wholeText by lazy {
        indices.mapNotNull { all.getOrNull(it)?.content?.takeIf { c -> c.isNotBlank() } }
            .joinToString("\n\n")
    }
    val reasoning by lazy {
        indices.joinToString("") { all.getOrNull(it)?.reasoningContent.orEmpty() }
    }
    // 朗读脚本只在点喇叭的那一刻构建：构建要解析各条消息的 Markdown，挂到组合期
    // 会让每次重组都白付这份代价；双击跳段用的映射由运行时持有，这里不重复构建。
    val speakScript by lazy {
        buildTtsScript(
            indices.mapNotNull { index ->
                all.getOrNull(index)?.content?.takeIf { content -> content.isNotBlank() }
                    ?.let { TtsSource(index, it) }
            }
        )
    }
    // 消息键 = 会话 id + 首条「有正文」的消息下标：脚本（TtsScript.firstMessageIndex）
    // 也取首个非空正文条目，两边必须同源，否则键对不上、双击回调永远挂不上。
    // 不能用 indices.first()：本轮首条 assistant 消息可能只有思考没有正文。
    val messageKey = sessionId + "#" + (indices.firstOrNull { index ->
        all.getOrNull(index)?.content?.isNotBlank() == true
    } ?: indices.firstOrNull() ?: -1)
    // 双击回调只在「正在朗读的就是本条、且本条不在流式途中」时挂载：
    // 流式中正文逐 token 变化，脚本还没定型，挂上去只会给出过期的单元映射。
    val ttsStatus by TtsRuntime.status.collectAsState()
    val onBodyDoubleTap: ((Int, Int) -> Unit)? = if (
        !streaming && ttsStatus.active && ttsStatus.messageKey == messageKey
    ) {
        { messageIndex: Int, blockIndex: Int ->
            TtsRuntime.onBlockDoubleTap(messageKey, messageIndex, blockIndex)
        }
    } else {
        null
    }
    val lastIndex = indices.lastOrNull()
    // 被用户中止的回合：最后一条 assistant 带 interrupted（随落盘保留），尾部据此标「已停止」。
    // 即使本轮没产出任何正文，也要给出这一句，否则用户只看到一片空白，读不出「是停了，不是还在跑」。
    val interrupted = indices.any { all.getOrNull(it)?.interrupted == true }
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val bubbleColor = if (isDark) Palette.BubbleAiDark else Palette.BubbleAiLight
    val thinkColor = if (isDark) Palette.BubbleThinkDark else Palette.BubbleThinkLight
    val cardColor = if (isDark) Palette.DarkSurfaceHigh else Palette.LightSurfaceHigh
    val menuIndex = indices.firstOrNull() ?: 0
    // 本轮用量：仅最后一条 assistant 携带数字（ChatViewModel.writeTurnUsage 只写该条），
    // 因此遍历取非零值；流式输出期间尚未写入，此处为 null，用量按钮不会短暂显示。
    var turnUsage: TurnUsageInfo? = null
    // 时间默认取本轮最后一条消息的时间。此前从 0 起算：定时任务产出的答复没有用量数字，
    // 0 经「HH:mm」格式化正好是东八区的 08:00（纪元零点），看起来像时间停在早上八点。
    var tokensAt = all.getOrNull(indices.lastOrNull() ?: -1)?.createdAt ?: 0L
    for (index in indices) {
        val message = all.getOrNull(index) ?: continue
        if (message.promptTokens > 0 || message.completionTokens > 0) {
            turnUsage = turnUsageOf(message)
            tokensAt = message.createdAt
        }
    }

    // 「最终回答」与「过程」的分界：
    // 最终回答 = 本轮的**最后一条** assistant 消息，且必须同时满足
    //   ① 有回复内容（正文或思考非空）② 不含任何工具调用 ③ 是最后一步。
    // 任一不满足 ⇒ 这一轮**没有最终回答**：整轮都算过程，折叠后只剩那行计数
    // （此时过程起点直接取本轮起点）。
    // 注意这条口径的后果：过程里有没有文字，完全取决于模型自己说不说，
    // 不靠提示词逼它「每步先说一句」。
    val answerIndex = indices.lastOrNull()?.takeIf { index ->
        val message = all.getOrNull(index)
        message != null &&
            message.role == "assistant" &&
            message.toolCalls.isEmpty() &&
            (message.content.isNotBlank() || !message.reasoningContent.isNullOrBlank())
    }
    val finalSegment = if (answerIndex == null) {
        null
    } else {
        all.getOrNull(answerIndex)?.content?.takeIf { it.isNotBlank() }?.let {
            TurnSegment.Body(answerIndex, it)
        }
    }
    // 过程 = 除「最终回答正文」以外的全部片段；最终回答消息的**思考**保留在过程内
    // （折叠收起时藏、展开时看得到），这样展开后仍能看到收口时想了什么。
    val processSegments = if (answerIndex == null) {
        segments
    } else {
        segments.filterNot { it is TurnSegment.Body && it.messageIndex == answerIndex }
    }
    val thinkCount = processSegments.count { it is TurnSegment.Think }
    val callCount = processSegments.count { it is TurnSegment.Call }
    val hasProcess = thinkCount > 0 || callCount > 0
    // 折叠态只在「这一轮真的跑完」之后才成立：底下的 expanded 是整轮汇总行的状态。
    // 运行期间走 TurnLiveStream，过程组在那一层同样是收起态，实时进展由组头承担（对齐 DSH）。
    //
    // 判据是上游算好的 [streaming]（= 这一轮还在流式，或这一轮结束后紧接着还要续跑）。
    // 为什么不能只看「是否正在流式」：一轮结束到下一段开始之间有一个真实的空档——
    // 续跑（目标模式）是在 finally 里落盘、刷新状态、发通知之后才起的，中间几百毫秒。
    // 若那一瞬就折起来，下一段内容一到又展开，用户看到的就是「思考/工具中偶发折叠又被打开」。
    // 那个空档由 SendController 的 chainPending 如实报出来，不靠猜时间。
    var expanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(streaming) { if (!streaming) expanded = false }
    val collapsed = hasProcess && !streaming && !expanded
    // 折叠时只留最终回答；本轮没有最终回答（模型以工具调用收尾 / 一句话没说）时什么都不留，
    // 只剩上面那行计数。运行中的过程由 TurnLiveStream 以「收起的过程组」呈现。
    val shown = if (collapsed) listOfNotNull(finalSegment) else segments
    // 展开态：过程装进底板，最终回复留在底板外面
    val showPanel = expanded && hasProcess && !streaming

    // 动作按钮位于气泡尾部（见下方），本轮不挂载长按手势：
    // 长按不消费事件，工具卡照常点击这一点本来就只是为了给弹窗让路
    Column(modifier = Modifier.fillMaxWidth()) {
        if (trigger != null) TurnTriggerLine(trigger)
        if (hasProcess && !streaming) {
            TurnProcessSummary(
                thinkCount = thinkCount,
                callCount = callCount,
                expanded = expanded,
                onToggle = { expanded = !expanded }
            )
        }
        // 提问调用不再单独画一张回看卡：它就是过程组里的普通工具条目（见 TurnStream 的 Call 分支），
        // 整组收起时一并收起，展开后按同一套折叠交互看题面与答复。
        if (showPanel) {
            // 过程区：浅灰底板 + 内缩，读作一组展开的底层日志
            if (processSegments.isNotEmpty()) {
                TurnProcessPanel {
                    TurnStream(
                        segments = processSegments,
                        all = all,
                        streaming = false,
                        lastMessageIndex = lastIndex,
                        toolOutcomes = toolOutcomes,
                        thinkColor = thinkColor,
                        bubbleColor = bubbleColor,
                        cardColor = cardColor,
                        inPanel = true,
                        onBodyDoubleTap = onBodyDoubleTap,
                        imageRoot = root,
                        onImageClick = onOpenImage
                    )
                }
            }
            // 最终区：底板之外、之下，正常聊天气泡，视觉权重最高
            if (finalSegment != null) {
                if (processSegments.isNotEmpty()) Spacer(Modifier.height(10.dp))
                TurnStream(
                    segments = listOf(finalSegment),
                    all = all,
                    streaming = false,
                    lastMessageIndex = lastIndex,
                    toolOutcomes = toolOutcomes,
                    thinkColor = thinkColor,
                    bubbleColor = bubbleColor,
                    cardColor = cardColor,
                    onBodyDoubleTap = onBodyDoubleTap,
                    imageRoot = root,
                    onImageClick = onOpenImage
                )
            }
        } else if (streaming) {
            // 运行中：过程组收起，组头上给出「正在做什么 · 最新一句」与流光，组外正文照常显示。
            // 本轮一结束走上面两条分支：整轮收成一行汇总，只留最终回复。
            TurnLiveStream(
                blocks = buildTurnBlocks(segments),
                all = all,
                lastMessageIndex = lastIndex,
                toolOutcomes = toolOutcomes,
                thinkColor = thinkColor,
                bubbleColor = bubbleColor,
                cardColor = cardColor,
                imageRoot = root,
                onImageClick = onOpenImage
            )
        } else {
            TurnStream(
                segments = shown,
                all = all,
                streaming = false,
                lastMessageIndex = lastIndex,
                toolOutcomes = toolOutcomes,
                thinkColor = thinkColor,
                bubbleColor = bubbleColor,
                cardColor = cardColor,
                onBodyDoubleTap = onBodyDoubleTap,
                imageRoot = root,
                onImageClick = onOpenImage
            )
        }
        // 回合终态失败节点：失败的那一轮往往没有任何正文，因此与上面的内容分支并列，
        // 只看「本轮最后一条消息是否带错误」，不依赖正文/工具是否存在
        val failedMessage = all.getOrNull(lastIndex ?: -1)?.takeIf { it.errorText != null }
        if (!streaming && failedMessage != null) {
            if (wholeText.isNotEmpty() || hasProcess) Spacer(Modifier.height(8.dp))
            TurnErrorRow(text = failedMessage.errorText.orEmpty(), code = failedMessage.errorCode)
        }
        // 产物卡片：位于收尾正文与动作行之间，与 DSH 的 turnTail 同一位置。
        // 流式途中不显示：这时还不知道这一轮最终会留下哪些文件。
        // 只认本回合 present 声明过的产物；没有 present 的回合不显示卡片。
        val turnFiles = ProducedFiles.ofTurn(
            turn = indices.mapNotNull { all.getOrNull(it) },
            root = root
        )
        if (!streaming && turnFiles.isNotEmpty()) {
            DeliverableCards(files = turnFiles, onOpen = onOpenFile)
        }
        // 尾部动作行：朗读 / 复制 / 选择文本 / 分支 / 用量 + 时间，跟着这条回复走。
        // 朗读排在最前：它是本轮唯一的「听」入口，其余动作都是取用文字。
        // 用量的明细仍然点开才看：数字本身不该占着一行。
        // 被中止的回合即使没有正文也没有用量，仍要出这一行：时间之后那句「已停止」是唯一的状态说明。
        if (!streaming && (turnUsage != null || wholeText.isNotEmpty() || interrupted)) {
            MessageTailRow(
                at = clockText(tokensAt),
                alignEnd = false,
                note = if (interrupted) "已停止" else null,
                icons = buildList {
                    // 总开关关闭时整枚喇叭不出现：这个功能此刻不存在，不做灰化占位
                    if (speakEnabled) add(TailIcon.SPEAK)
                    add(TailIcon.COPY)
                    add(TailIcon.SELECT_TEXT)
                    add(TailIcon.FORK)
                    if (turnUsage != null) add(TailIcon.USAGE)
                },
                onAction = { kind ->
                    when (kind) {
                        TailIcon.SPEAK -> onSpeak(speakScript)
                        TailIcon.COPY -> onCopy(wholeText)
                        TailIcon.SELECT_TEXT -> onSelectText(wholeText, reasoning)
                        // 分支保留**这一轮整轮**及其以上：边界取本轮最后一条消息的下标 +1。
                        // 此前传入本轮第一条的索引 +1，恰好将本轮其余消息（工具调用等）
                        // 切掉，看起来就是「分支之后内容不全」（用户 10:06 报的回归）
                        TailIcon.FORK -> onFork((lastIndex ?: menuIndex) + 1)
                        else -> Unit
                    }
                },
                usageAnchor = { anchor ->
                    turnUsage?.let { usage -> onUsage(usage, anchor) }
                }
            )
        }
    }
}

/**
 * 回合终态失败节点（对齐 DSH 的 `turn-error`）：红点 +「本轮运行失败」+ 说明 + 灰色错误码。
 *
 * 位置在消息流内、本轮内容之后；由一条正文为空的 assistant 消息承载并随会话落盘，
 * 重进会话仍可见。输入框上方只留输入与临时提示，失败属于这一轮的结果，不应挤占该区域。
 */
@Composable
internal fun TurnErrorRow(text: String, code: String?) {
    val error = MaterialTheme.colorScheme.error
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .padding(top = 6.dp)
                .size(6.dp)
                .background(error, CircleShape)
        )
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "本轮运行失败",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = error
                )
                if (!code.isNullOrBlank()) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = code,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                        modifier = Modifier
                            .background(
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                                RoundedCornerShape(4.dp)
                            )
                            .padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = text,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
            )
        }
    }
}

/**
 * 从 Compose 拿到的 Context 往上剥 ContextWrapper，找到真正的 Activity。
 *
 * LocalContext 通常是被包装过的 Context，不能直接 as Activity；拿不到就返回 null，
 * 调用方退回「发 HOME Intent 回桌面」的兜底方案。
 */
internal fun findActivity(context: Context): Activity? {
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/**
 * 长按图片里的「保存图片」：写盘放 IO，写完回主线程弹一句「已保存」。
 *
 * 保存的是被长按的那一张（[relPath] 由手势回调带上来），不是整条消息里的全部图片。
 */
internal fun saveImageFromChat(context: Context, scope: CoroutineScope, root: File, relPath: String) {
    scope.launch {
        val ok = withContext(Dispatchers.IO) { saveImageToDownload(context, root, relPath) }
        if (ok) NoticeCenter.success("已保存到「下载」") else NoticeCenter.error("保存失败，下载目录不可写")
    }
}

/**
 * 把工作区里的一张图存进系统「下载」目录，文件名沿用工作区里那一份（也就是用户手机里的原名）。
 *
 * API 29 起走 MediaStore + RELATIVE_PATH：不需要任何存储权限，也不会在相册里多挂一份；
 * 26–28 没有 Downloads 这个集合，只能直接写公共目录（依赖清单里已声明的 WRITE_EXTERNAL_STORAGE），
 * 没有授权 / 目录不可写就返回 false，由调用方提示「保存失败」。
 */
internal fun saveImageToDownload(context: Context, root: File, relPath: String): Boolean {
    val source = File(root, relPath)
    if (!source.isFile) return false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        // 29+ 首选 MediaStore（无需存储权限）；本机 targetSdk 仍为 28，部分机型在旧存储模式下会拦截，此时退回直接写入公共 Download 目录。
        if (saveImageViaMediaStore(context, source)) return true
    }
    return saveImageToPublicDownload(source)
}

/** 29+：先插入一条 Downloads 记录再写入；IS_PENDING 保证其他 App 不会读取写入一半的文件。 */
internal fun saveImageViaMediaStore(context: Context, source: File): Boolean {
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, source.name)
        put(MediaStore.MediaColumns.MIME_TYPE, imageMimeOf(source.name))
        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }
        .getOrNull() ?: return false
    return try {
        // 无法打开输出流时不保留空记录于 Download 中
        val out = resolver.openOutputStream(uri) ?: run {
            runCatching { resolver.delete(uri, null, null) }
            return false
        }
        out.use { sink -> source.inputStream().use { it.copyTo(sink) } }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        runCatching { resolver.update(uri, values, null, null) }
        true
    } catch (e: Exception) {
        FileLog.log("save", "保存图片失败：" + (e.message ?: e.javaClass.simpleName))
        runCatching { resolver.delete(uri, null, null) }
        false
    }
}

/** 26–28：直接写公共 Download 目录，重名就加「 (n)」，不覆盖用户已有的文件。 */
@Suppress("DEPRECATION")
internal fun saveImageToPublicDownload(source: File): Boolean {
    return runCatching {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        val target = uniqueDownloadFile(dir, source.name)
        source.inputStream().use { input -> target.outputStream().use { out -> input.copyTo(out) } }
        true
    }.getOrElse { e ->
        FileLog.log("save", "保存图片失败：" + (e.message ?: e.javaClass.simpleName))
        false
    }
}

/** Download 里已经有同名文件就依次试 name (1).ext、name (2).ext…… */
internal fun uniqueDownloadFile(dir: File, name: String): File {
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var target = File(dir, name)
    var index = 1
    while (target.exists()) {
        target = File(dir, base + " (" + index + ")" + ext)
        index++
    }
    return target
}

/** 存进 Download 时要给 MediaStore 一个类型；认不出来一律按压缩图（工作区里的图都是 JPEG）。 */
internal fun imageMimeOf(name: String): String =
    when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "heic", "heif" -> "image/heic"
        else -> "image/jpeg"
    }

/** 复制到剪贴板。Android 13 起系统会自行提示「已复制」，不叠加 Toast。 */
internal fun copyToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    manager?.setPrimaryClip(ClipData.newPlainText("消息", text))
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        NoticeCenter.info("已复制")
    }
}

/**
 * 复制消息正文：同一剪贴板项同时携带 HTML 与纯文本。
 *
 * 富文本接收端（Word、飞书文档、Google Docs）取 HTML 分支，保留标题、列表与表格；
 * 只认纯文本的输入框按系统规则取纯文本兜底。HTML 生成失败时退回纯文本，不阻断复制。
 */
internal fun copyMarkdownToClipboard(context: Context, markdown: String) {
    val plain = MarkdownPlainText.toPlainTextOrOriginal(markdown)
    val html = runCatching { MarkdownPlainText.toHtml(markdown) }.getOrNull()
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = if (html.isNullOrBlank()) {
        ClipData.newPlainText("消息", plain)
    } else {
        ClipData.newHtmlText("消息", plain, wrapClipboardHtml(html))
    }
    manager.setPrimaryClip(clip)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        NoticeCenter.info("已复制")
    }
}

/** HTML 分支自带字符集声明：部分接收端缺省按本地编码解释，中文会乱码。 */
private fun wrapClipboardHtml(fragment: String): String =
    "<html><head><meta charset=\"utf-8\"></head><body>" + fragment + "</body></html>"

/** 文件选择器「上次目录」的有效期：超过后即停止使用，避免一次选择使后续每次打开都停留在同一层。 */
private const val PICKER_DIR_TTL_MS = 30L * 60 * 1000L

/** 路径记忆存在 app_prefs 里（跟其它 Store 同一个文件），不单开一份 prefs。 */
private const val PICKER_DIR_PREFS = "app_prefs"
private const val KEY_PICKER_DIR = "picker_last_dir"
private const val KEY_PICKER_DIR_AT = "picker_last_dir_at"
private const val KEY_PICKER_DIR_SESSION = "picker_last_dir_session"

internal fun pickerDirPrefs(context: Context) =
    context.applicationContext.getSharedPreferences(PICKER_DIR_PREFS, Context.MODE_PRIVATE)

/**
 * 这次文稿页该从哪一层打开；null = 不指定，系统自己回到顶层。
 *
 * 三条都要成立才回上次的目录：同一个会话、记过目录、距上次选择不到 30 分钟。
 * 缺少任一条件均从顶层开始，否则「十天前在其他会话中进入的深层目录」会持续保留。
 */
internal fun pickerInitialDir(context: Context, sessionId: String): Uri? {
    val prefs = pickerDirPrefs(context)
    val saved = prefs.getString(KEY_PICKER_DIR, null) ?: return null
    if (prefs.getString(KEY_PICKER_DIR_SESSION, null) != sessionId) return null
    val at = prefs.getLong(KEY_PICKER_DIR_AT, 0L)
    if (System.currentTimeMillis() - at > PICKER_DIR_TTL_MS) return null
    return runCatching { Uri.parse(saved) }.getOrNull()
}

/** 记下这次选的文件所在的目录；推不出目录（非标准 provider）就什么都不记，宁可不记忆也不记一个错的。 */
internal fun rememberPickerDir(context: Context, uri: Uri, sessionId: String) {
    val dir = parentDirUri(uri) ?: return
    pickerDirPrefs(context).edit()
        .putString(KEY_PICKER_DIR, dir.toString())
        .putLong(KEY_PICKER_DIR_AT, System.currentTimeMillis())
        .putString(KEY_PICKER_DIR_SESSION, sessionId)
        .apply()
}

/**
 * 文件的父目录 URI。
 *
 * 选择器返回的是**文件** URI，而 EXTRA_INITIAL_URI 要的是**目录**，所以按 documentId
 * （形如 "primary:Download/微信/图.jpg"）去掉最后一段反推父目录；不在标准 provider
 * 口径里的（没有「卷:路径」形状）返回 null，调用方据此退化成「不记忆」。
 */
internal fun parentDirUri(uri: Uri): Uri? {
    val authority = uri.authority ?: return null
    val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
    val colon = docId.indexOf(':')
    if (colon < 0) return null
    val path = docId.substring(colon + 1)
    // 已经在卷根上：没有「上一层目录」可记
    if (!path.contains('/')) return null
    val parentId = docId.substring(0, colon + 1) + path.substringBeforeLast('/')
    return runCatching { DocumentsContract.buildDocumentUri(authority, parentId) }.getOrNull()
}

/** 视口是否已经贴在列表底部（底部 200dp 容差由调用方给）：决定键盘弹出时要不要跟着抬高。 */
internal fun LazyListState.isNearBottom(tolerancePx: Int): Boolean {
    val info = layoutInfo
    if (info.totalItemsCount == 0) return true
    val last = info.visibleItemsInfo.lastOrNull() ?: return true
    if (last.index < info.totalItemsCount - 1) return false
    return last.offset + last.size - info.viewportEndOffset <= tolerancePx
}

/**
 * 自动贴底：最后一条消息变高时，把它底部对齐到真正的列表末尾。
 *
 * [bottomInsetPx] 为列表底部内容内距（`contentPadding` 的下内距）。LazyList 的
 * `viewportEndOffset` 是「可见下沿」，滚到最后一条时其下沿还需再让出该内距；
 * 直接按 `viewportEndOffset` 对齐会固定少滚动一段，底部留下可上滑的空区。
 */
internal suspend fun followBottom(state: LazyListState, lastIndex: Int, bottomInsetPx: Int) {
    if (lastIndex < 0) return
    val info = state.layoutInfo.visibleItemsInfo.lastOrNull { it.index == lastIndex }
    if (info == null) {
        state.scrollToItem(lastIndex)
        // scrollToItem 只把这一项的「顶部」对齐视口顶部。历史最后一条往往是一整轮助手回复
        // （思考 + 工具卡 + 正文，比屏幕高得多），所以进 App 会停在「思考了 N 秒」那一行。
        // 这里再补一次：把它底部对齐到末尾。
        val landed = state.layoutInfo.visibleItemsInfo.lastOrNull { it.index == lastIndex }
        if (landed != null) scrollToBottomEdge(state, landed.offset + landed.size, bottomInsetPx)
        return
    }
    scrollToBottomEdge(state, info.offset + info.size, bottomInsetPx)
}

/**
 * 把 [itemBottom]（最后一条的下沿，与 `visibleItemsInfo.offset` 同一坐标系）推到列表末尾。
 *
 * 对齐后若仍可继续前滚，说明仍有剩余（内容内距与二次测量都会造成这种偏差），
 * 再补一次直接抵到末尾，底部不留可上滑的空白。
 */
private suspend fun scrollToBottomEdge(state: LazyListState, itemBottom: Int, bottomInsetPx: Int) {
    val overflow = itemBottom - (state.layoutInfo.viewportEndOffset - bottomInsetPx)
    if (overflow <= 0) return
    state.scroll { scrollBy(overflow.toFloat()) }
    if (state.canScrollForward) {
        state.scroll { scrollBy(state.layoutInfo.viewportSize.height.toFloat()) }
    }
}

/**
 * 键盘把视口顶矮之后，把最后一条消息的底部对齐视口底部（跟 [followBottom] 同一口径，只是走动画）。
 *
 * 全程只有一段动画：先量出「底部还差多少」，再一次性滚过去。
 * 此前的 animateScrollToItem(顶部对齐) + animateScrollBy(补差) 为两段，
 * 中间那一帧会停在最近一轮回复气泡的头部（「思考了 N 秒」那一行），
 * 用户看到的就是「先翻到思考、再翻回底部」。
 *
 * 返回值只服务于诊断日志（走的哪条分支、补差多少像素），不参与业务判定。
 */
internal suspend fun settleToBottom(state: LazyListState, lastIndex: Int, bottomInsetPx: Int): String {
    if (lastIndex < 0) return "跳过（无跟随下标）"
    val info = state.layoutInfo.visibleItemsInfo.lastOrNull { it.index == lastIndex }
    if (info == null) {
        // 最后一条完全移出视口，视口高度减少超过半屏：只能先将其带入视口；
        // 该情形下不存在「气泡头部短暂显示」的画面。
        state.animateScrollToItem(lastIndex)
        return "animateScrollToItem(末条在视口外)"
    }
    val overflow = info.offset + info.size - (state.layoutInfo.viewportEndOffset - bottomInsetPx)
    if (overflow <= 0) return "不动（overflow=" + overflow + "）"
    state.animateScrollBy(overflow.toFloat(), Motion.spring())
    // 动画只走完「可量出」的那一段；仍有余量时补至末尾，避免底部残留空区。
    if (state.canScrollForward) {
        state.scroll { scrollBy(state.layoutInfo.viewportSize.height.toFloat()) }
    }
    return "animateScrollBy(overflow=" + overflow + ")"
}

/**
 * 气泡右下角的时间文案，口径对齐 DSH 的 formatMessageClock（24 小时制、分钟补零）：
 * 当天只写「时:分」，同年更早写「M月D日 时:分」，跨年再加年份。
 *
 * @param now 参照时刻，用来判断「今天 / 今年」，由 [clockText] 取当前本地日传入。
 */
internal fun clockTextAt(at: Long, now: Long): String {
    val zone = ZoneId.systemDefault()
    val moment = Instant.ofEpochMilli(at).atZone(zone)
    val reference = Instant.ofEpochMilli(now).atZone(zone)
    val clock = String.format(Locale.US, "%02d:%02d", moment.hour, moment.minute)
    return when {
        moment.toLocalDate() == reference.toLocalDate() -> clock
        moment.year == reference.year -> "${moment.monthValue}月${moment.dayOfMonth}日 $clock"
        else -> "${moment.year}年${moment.monthValue}月${moment.dayOfMonth}日 $clock"
    }
}

/**
 * 当前本地日（当天 00:00 的毫秒），跨过本地零点自动前进一天。
 *
 * 与 DSH 的 useCalendarDay 同构：页面常驻跨零点时，昨天那些只剩「时:分」的标签要就地补上日期。
 */
@Composable
internal fun rememberCalendarDay(): Long {
    var day by remember { mutableStateOf(startOfLocalDay(System.currentTimeMillis())) }
    LaunchedEffect(Unit) {
        while (true) {
            val now = System.currentTimeMillis()
            day = startOfLocalDay(now)
            delay(msUntilNextLocalMidnight(now))
        }
    }
    return day
}

/** 气泡时间：跨零点时随 [rememberCalendarDay] 重算，其余时刻每条消息只格式化一次。 */
@Composable
internal fun clockText(at: Long): String {
    val day = rememberCalendarDay()
    return remember(at, day) { clockTextAt(at, now = day) }
}

/** 该时刻所在本地日的零点（毫秒）。 */
internal fun startOfLocalDay(ms: Long): Long {
    val zone = ZoneId.systemDefault()
    return Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
}

/** 距下一个本地零点还有多少毫秒（最少 1ms，避免恰好落在零点上时立即重入）。 */
internal fun msUntilNextLocalMidnight(ms: Long): Long {
    val zone = ZoneId.systemDefault()
    val next = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().plusDays(1)
        .atStartOfDay(zone).toInstant().toEpochMilli()
    return (next - ms).coerceAtLeast(1L)
}

/**
 * 一条消息的用量 → 「本轮用量」面板要的形状。
 *
 * 兼容三种落盘：①本次改造之后（未缓存 / 缓存写入 / 推理都已经存下）；②只有「输入 / 输出 / 缓存命中」
 * 的旧版本；③无任何缓存的更早会话。后两种按「未上报缓存 = 整段输入均视为未缓存」补充，
 * 面板不至于给出一行「未缓存输入 0 tok」这种明显错的数。
 */
internal fun turnUsageOf(message: ChatMessage): TurnUsageInfo {
    val reported = message.usageCacheReported
    val uncached = when {
        message.uncachedInputTokens > 0 -> message.uncachedInputTokens
        reported -> (message.promptTokens - message.cachedTokens).coerceAtLeast(0)
        else -> message.promptTokens
    }
    return TurnUsageInfo(
        uncachedInputTokens = uncached,
        cacheReadTokens = if (reported) message.cachedTokens else 0,
        cacheReadReported = reported,
        // 服务商没有「缓存写入」这一项（含所有 v0.9.5 之前的会话）时写 0，与参考图一致
        cacheWriteTokens = message.cacheWriteTokens ?: 0,
        completionTokens = message.completionTokens,
        reasoningTokens = message.reasoningTokens,
        model = message.usageModel
    )
}

/** 列表缩略图最长边：容器最大约 88dp，取 256px 已足够，再大只会多占内存。 */
private const val THUMB_EDGE_PX = 256

/** 图示内嵌预览的采样最长边：360dp 高、约 3 倍密度下的上限，再大只会多占内存。 */
private const val FIGURE_PREVIEW_EDGE_PX = 1024

/** 图示预览的解码状态：[bitmap] 为 null 且 [failed] 为 false 表示加载中。 */
private data class FigurePreview(val bitmap: Bitmap?, val failed: Boolean)

/**
 * 气泡内图示：直接嵌在助手正文气泡里，排在正文之后。
 *
 * 宽度随气泡可用宽，预览限高并保持宽高比；点击进入现有图片查看器，
 * 传入本气泡图示的图片路径与当前下标，返回后回到会话。
 */
@Composable
internal fun FigureCards(
    figures: List<FigureRef>,
    root: File,
    onOpenImage: ((List<String>, Int) -> Unit)?
) {
    if (figures.isEmpty()) return
    val openCallback = onOpenImage
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for ((index, figure) in figures.withIndex()) {
            FigureCard(
                figure = figure,
                root = root,
                onOpen = if (openCallback == null) {
                    null
                } else {
                    { openCallback(figures.map { it.image }, index) }
                }
            )
        }
    }
}

/**
 * 单张图示：图面沿用圆角与描边，采样解码在 IO 线程执行，先占位后替换。
 *
 * 文件缺失或解码失败时只显示一行降级文字与源路径，不崩溃，也不进入空查看器。
 */
@Composable
private fun FigureCard(
    figure: FigureRef,
    root: File,
    onOpen: (() -> Unit)?
) {
    val file = remember(figure.image, root) { File(root, figure.image) }
    val preview by produceState(FigurePreview(null, false), file.absolutePath) {
        value = withContext(Dispatchers.IO) {
            val bitmap = if (!file.isFile) {
                null
            } else {
                runCatching {
                    decodeSampledBitmap(file.absolutePath, FIGURE_PREVIEW_EDGE_PX)
                }.getOrNull()
            }
            FigurePreview(bitmap, bitmap == null)
        }
    }
    val bitmap = preview.bitmap
    val click = onOpen
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (bitmap != null && click != null) {
                    Modifier.clickable { click() }
                } else {
                    Modifier
                }
            )
    ) {
        if (bitmap == null) {
            if (preview.failed) {
                Text(
                    text = "图示无法显示，文件缺失或无法解码：" + figure.image +
                        "（源文件：" + figure.source + "）",
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                    fontSize = 12.sp,
                    color = UiColors.subText
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxWidth().height(120.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = "正在加载图示…", fontSize = 12.sp, color = UiColors.subText)
                }
            }
        } else {
            Box(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                contentAlignment = Alignment.Center
            ) {
                val imageShape = RoundedCornerShape(6.dp)
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = figure.title ?: "图示",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(imageShape)
                        .border(1.dp, UiColors.stroke, imageShape)
                )
            }
            val caption = figure.title?.takeIf { it.isNotBlank() }
            if (caption != null) {
                Text(
                    text = caption,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    fontSize = 11.sp,
                    color = UiColors.subText
                )
            }
        }
    }
}

/**
 * 缩略图：解码放到 IO 线程，主线程只接结果。
 *
 * 消息行与工具卡行都在列表首次进入视口时组合，若在组合里直接解码，
 * 连续滚动多张图片会逐帧阻塞主线程；这里首帧先返回 null（绘制占位底色），解码完成后自动换图。
 */
@Composable
internal fun rememberThumbnail(file: File, edgePx: Int): Bitmap? {
    val bitmap by produceState<Bitmap?>(null, file.absolutePath, edgePx) {
        value = withContext(Dispatchers.IO) { decodeSampledBitmap(file.absolutePath, edgePx) }
    }
    return bitmap
}

/**
 * 前插 [added] 条之后，原本位于 [index] 的那一条的新下标。
 *
 * 为什么要单独一个函数：滚动锚定错一位，用户看到的就是「点了加载更早，视线被甩走」。
 * 把它做成纯函数，单测能钉住，界面代码里只做一次加法。
 */
internal fun anchorIndexAfterPrepend(index: Int, added: Int): Int = index + added

/** 一条会话上次离开时的阅读位置：**绝对序号** + 项内像素偏移。 */
internal data class ScrollAnchor(val ordinal: Int, val offset: Int)

/**
 * 进程内的会话阅读位置表（不落盘）。
 *
 * 为什么用绝对序号而不是窗口内下标：往前加载一页后所有下标都会平移，
 * 存下标的话「切回来」就会停在错误的位置。绝对序号与窗口无关，天然稳。
 *
 * 为什么冷启动不恢复：与 DSH 同口径——重启后应当回到最新一条，而不是上次翻到一半的旧位置。
 */
internal object SessionScrollMemory {

    private val anchors = HashMap<String, ScrollAnchor>()

    fun save(sessionId: String, ordinal: Int, offset: Int) {
        if (sessionId.isEmpty()) return
        anchors[sessionId] = ScrollAnchor(ordinal, offset)
    }

    /** 只读查看，不消费；应用成功后再 [forget]。 */
    fun peek(sessionId: String): ScrollAnchor? = anchors[sessionId]

    fun forget(sessionId: String) {
        anchors.remove(sessionId)
    }
}

/** 恢复目标：列表位置 + 是否被夹取（供调用方记日志）。 */
internal data class RestoreTarget(val index: Int, val clamped: Boolean)

/**
 * 把「绝对序号」换算成列表位置。
 *
 * @param targetOrdinal 要恢复到的消息绝对序号
 * @param windowStart 当前窗口第一条的绝对序号
 * @param itemStarts 每个列表项第一条消息的**窗口内**下标（不含折叠行，升序）
 * @return 命中的项位置；目标早于窗口首条时夹到 0 并标记 clamped（正常不该发生）
 */
internal fun restoreItemIndex(targetOrdinal: Int, windowStart: Int, itemStarts: List<Int>): RestoreTarget {
    if (itemStarts.isEmpty()) return RestoreTarget(-1, false)
    val local = targetOrdinal - windowStart
    if (local <= itemStarts.first()) return RestoreTarget(0, local < itemStarts.first())
    var best = 0
    for (i in itemStarts.indices) if (itemStarts[i] <= local) best = i
    return RestoreTarget(best, false)
}

/**
 * 消息区为空时显示的提示文案。
 *
 * 会话正文仍在从盘上载入时显示与 DSH 一致的「载入历史…」，不呈现空会话占位；
 * 载入完成且确实是空会话（新建或尚未发过消息）时才显示「输入消息开始对话」。
 *
 * @param loading 当前会话正文是否正在载入（启动读盘或切换会话懒加载）
 * @param startupReady 启动读盘是否已完成
 * @return 应显示的提示；null 表示暂不显示
 */
internal fun chatEmptyHint(loading: Boolean, startupReady: Boolean): String? = when {
    loading -> "载入历史…"
    !startupReady -> null
    else -> "输入消息开始对话"
}
