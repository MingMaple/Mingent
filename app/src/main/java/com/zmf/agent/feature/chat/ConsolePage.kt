package com.zmf.agent.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.uikit.common.TopIconButton
import com.zmf.agent.uikit.common.saltCardRow
import com.zmf.agent.uikit.icons.DshIcons
import com.zmf.agent.uikit.theme.UiColors

/**
 * 控制台：加号面板「控制台」入口的中转页，等价 DSH 右侧边栏的入口集合。
 *
 * 页面只提供三个功能键——工作区文件 / 浏览器 / 新建终端；点任一键即进入目标页，
 * 单一页面状态被替换，本页随之销毁：返回键与左滑都落在目标页自己的返回语义上，
 * 不会回到控制台。
 */
@Composable
internal fun ConsolePage(
    onWorkspaceFiles: () -> Unit,
    onBrowser: () -> Unit,
    onTerminal: () -> Unit,
    onBack: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TopIconButton(glyph = "←", onClick = onBack)
            Spacer(Modifier.width(8.dp))
            Text(
                text = "控制台",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                softWrap = false
            )
        }
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    ConsoleRow(
                        icon = DshIcons.Folder,
                        title = "工作区文件",
                        summary = "浏览本会话工作区里的文件",
                        onClick = onWorkspaceFiles
                    )
                    ConsoleRow(
                        icon = DshIcons.Browser,
                        title = "浏览器",
                        summary = "打开内置浏览页",
                        onClick = onBrowser
                    )
                    ConsoleRow(
                        icon = DshIcons.Terminal,
                        title = "新建终端",
                        summary = "启动一个 Ubuntu 终端会话",
                        onClick = onTerminal
                    )
                }
            }
        }
    }
}

/** 控制台的一个功能键：图标 + 名称 + 一句说明；卡片中间行，波纹两端切平。 */
@Composable
private fun ConsoleRow(icon: ImageVector, title: String, summary: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .saltCardRow(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = UiColors.subText
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false
            )
            Text(
                text = summary,
                fontSize = 11.sp,
                color = UiColors.subText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
