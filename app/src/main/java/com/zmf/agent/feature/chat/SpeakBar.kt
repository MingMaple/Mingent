package com.zmf.agent.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.capability.tts.TtsStatus

/**
 * 输入条上方的朗读条：左「第 n/m 段」、中「暂停／继续」、右「停止」。
 *
 * 与提示条同级悬挂在输入容器之外：朗读状态属于「输入框以外的状态」，
 * 画进输入容器底色里会被读成输入框的一部分。
 *
 * 不在朗读中时只承载一句提示（降级、失败）；点一下即收起，避免占着位置。
 * 进度用「第 n/m 段」而不是百分比：段是朗读的真实单位，用户据此判断还有多久。
 */
@Composable
internal fun SpeakBar(
    status: TtsStatus,
    onTogglePause: () -> Unit,
    onStop: () -> Unit,
    onDismissNotice: () -> Unit
) {
    val secondary = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
    if (!status.active) {
        val notice = status.notice ?: return
        Text(
            text = notice,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .clickable(onClick = onDismissNotice),
            fontSize = 12.sp,
            textAlign = TextAlign.End,
            color = secondary
        )
        return
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(30.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 降级提示优先占用左侧：这条说明比第几段更值得先看到，点按收起后回到进度
        val notice = status.notice
        Text(
            text = notice ?: "第 ${status.segmentIndex}/${status.segmentCount} 段",
            modifier = Modifier
                .weight(1f)
                .then(if (notice != null) Modifier.clickable(onClick = onDismissNotice) else Modifier),
            fontSize = 12.sp,
            maxLines = 1,
            color = secondary
        )
        SpeakBarAction(text = if (status.paused) "继续" else "暂停", color = secondary, onClick = onTogglePause)
        Spacer(Modifier.width(4.dp))
        SpeakBarAction(text = "停止", color = secondary, onClick = onStop)
    }
}

/** 朗读条上的行内按钮：30dp 高、9dp 圆角，与气泡尾部图标按钮同一档触控区。 */
@Composable
private fun SpeakBarAction(text: String, color: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text = text, fontSize = 12.sp, color = color)
    }
}
