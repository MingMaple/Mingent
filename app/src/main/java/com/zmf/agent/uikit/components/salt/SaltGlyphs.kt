package com.zmf.agent.uikit.components.salt

import androidx.compose.ui.graphics.vector.ImageVector
import com.moriafly.salt.ui.icons.Back
import com.moriafly.salt.ui.icons.Check
import com.moriafly.salt.ui.icons.ChevronRight
import com.moriafly.salt.ui.icons.Close
import com.moriafly.salt.ui.icons.SaltIcons

/**
 * SaltUI 通用字形端口（批次 1 接入，2026-12-10）。
 *
 * D 调研任务四的结构约束：全工程的 `com.moriafly` 导入收口在 `components/salt` 端口层，
 * 页面与 feature 代码不直接 import `com.moriafly`。业务 glyph（DshIcons / Glyphs 自绘）
 * 不在此列，继续保留自研。
 */
val SaltBackIcon: ImageVector get() = SaltIcons.Back
val SaltCheckIcon: ImageVector get() = SaltIcons.Check
val SaltCloseIcon: ImageVector get() = SaltIcons.Close
val SaltChevronRightIcon: ImageVector get() = SaltIcons.ChevronRight
