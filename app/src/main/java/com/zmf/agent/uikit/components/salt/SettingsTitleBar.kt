package com.zmf.agent.uikit.components.salt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.uikit.common.saltRowClickable
import com.zmf.agent.uikit.common.stableStatusBarPadding

/**
 * 页面置顶标题行：返回箭头 + 标题（可带副标题），外加可选的右侧内容。
 *
 * 参数面与 SaltUI `BasicScreen` 的标题栏对齐（批次 3「借面不借骨」）：
 * [title] 对应 `title`、[subtitle] 对应 `subtitle`、[trailing] 对应 `toolButtons`；
 * 骨架仍由 `uikit/glass/GlassScaffold` 承担，不整页换 `BasicScreen`。
 *
 * 放在 uikit 共享层而不是某个 feature 里：设置页、定时任务页、聊天子页都要用同一套标题栏，
 * 跨 feature 直接引用会被架构检查拦下（共享件放 uikit）。
 *
 * 本组件自带状态栏留白，因此玻璃带（见 `uikit/glass/GlassScaffold`）的带高由它的实测高度决定：
 * 竖屏取「忽略可见性」的状态栏 inset（状态栏临时出现时不跳动），横屏取按可见性计算的 inset，
 * 不含任何写死的竖屏像素。
 *
 * [trailing] 里可放状态提示或动作（如回收站的「清空」）；需要靠右时由调用方自己放 `Spacer(weight(1f))`，
 * 这样「有动作 / 无动作」两行的高度与标题基线都不变。
 */
@Composable
internal fun SettingsTitleBar(
    title: String? = null,
    onBack: () -> Unit,
    subtitle: String? = null,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    Column(modifier = Modifier.stableStatusBarPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 返回箭头（批次 1）：文字「←」换 SaltUI Back 字形；热区（圆形按压 + 12/14 内距）不变
            Icon(
                imageVector = SaltBackIcon,
                contentDescription = "返回",
                modifier = Modifier
                    // 圆形按压：返回按钮为孤立字形，方形波纹会露出直角
                    .saltRowClickable(RoundedCornerShape(50)) { onBack() }
                    .padding(horizontal = 12.dp, vertical = 14.dp)
                    .size(20.dp),
                tint = MaterialTheme.colorScheme.onBackground
            )
            Column {
                title?.let {
                    Text(
                        text = it,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                }
                subtitle?.let {
                    Text(
                        text = it,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            trailing()
        }
    }
}
