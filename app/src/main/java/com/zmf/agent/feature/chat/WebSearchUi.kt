package com.zmf.agent.feature.chat

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.zmf.agent.uikit.common.SaltMenuPopover
import com.zmf.agent.uikit.common.SaltMenuRow
import com.zmf.agent.uikit.common.saltRowClickable
import com.zmf.agent.uikit.icons.DshIcons
import com.zmf.agent.uikit.theme.UiColors

/** 把搜索/网址输入交给浏览器：像网址走地址，否则用当前引擎搜索并开新标签。 */
internal fun openWebInput(context: Context, input: String, engine: WebSearchEngine): Boolean {
    val url = WebSearchEngines.resolve(input, engine) ?: return false
    BrowserHolder.open(context, url, activate = true)
    return true
}

/**
 * 新标签页搜索框（也是浏览器起始页的主入口）。
 *
 * 左侧是当前搜索引擎（点击弹引擎单选列表，内置与自定义一并列出），中间「搜索或输入网址」，
 * 右侧搜索键；输入按「像不像网址」判：http/https 或域名走地址，其余用所选引擎搜索。
 */
@Composable
internal fun WebSearchBar(
    engine: WebSearchEngine,
    engines: List<WebSearchEngine>,
    onPickEngine: (WebSearchEngine) -> Unit,
    onSearch: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "搜索或输入网址",
    autoFocus: Boolean = false
) {
    var query by remember { mutableStateOf("") }
    var menuOpen by remember { mutableStateOf(false) }
    var anchor by remember { mutableStateOf<Rect?>(null) }
    val focusRequester = remember { FocusRequester() }
    if (autoFocus) {
        LaunchedEffect(Unit) { focusRequester.requestFocus() }
    }
    val onSurface = MaterialTheme.colorScheme.onSurface

    fun submit() {
        val text = query.trim()
        if (text.isNotEmpty()) {
            onSearch(text)
            query = ""
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(start = 4.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 搜索引擎选择：起点是输入框左侧的小标签，点击弹单选列表
            Box(modifier = Modifier.onGloballyPositioned { anchor = it.boundsInRoot() }) {
                Row(
                    modifier = Modifier
                        .saltRowClickable(RoundedCornerShape(12.dp)) { menuOpen = true }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = engine.name,
                        fontSize = 12.sp,
                        color = UiColors.accentFg,
                        maxLines = 1
                    )
                    Text(
                        text = "▾",
                        modifier = Modifier.padding(start = 3.dp),
                        fontSize = 9.sp,
                        color = UiColors.subText
                    )
                }
            }
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester),
                singleLine = true,
                textStyle = TextStyle(fontSize = 14.sp, color = onSurface),
                cursorBrush = SolidColor(UiColors.accentFg),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                decorationBox = { inner ->
                    Box {
                        if (query.isEmpty()) {
                            Text(
                                text = placeholder,
                                fontSize = 14.sp,
                                color = onSurface.copy(alpha = 0.35f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        inner()
                    }
                }
            )
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .saltRowClickable(RoundedCornerShape(12.dp)) { submit() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = DshIcons.Search,
                    contentDescription = "搜索",
                    modifier = Modifier.size(18.dp),
                    tint = UiColors.accentFg
                )
            }
        }
    }

    val anchorRect = anchor
    if (menuOpen && anchorRect != null) {
        SaltMenuPopover(anchor = anchorRect, onDismiss = { menuOpen = false }) {
            engines.forEach { item ->
                SaltMenuRow(
                    text = item.name,
                    trailing = {
                        if (item.id == engine.id) {
                            Icon(
                                imageVector = DshIcons.Check,
                                contentDescription = "当前引擎",
                                modifier = Modifier.size(14.dp),
                                tint = UiColors.accentFg
                            )
                        }
                    }
                ) {
                    menuOpen = false
                    onPickEngine(item)
                }
            }
        }
    }
}

/**
 * 「搜索或输入网址」弹窗：从任意网页的「更多」菜单唤起，不常驻顶栏，保持标签条宽度。
 * 引擎可在这里临时切换（同时写入偏好），提交后打开新标签。
 */
@Composable
internal fun WebSearchDialog(onDismiss: () -> Unit, onSubmitted: () -> Unit) {
    val context = LocalContext.current
    var engine by remember { mutableStateOf(WebBrowserPrefs.searchEngine(context)) }
    var query by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val onSurface = MaterialTheme.colorScheme.onSurface
    val engines = WebSearchEngines.all(context)
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    fun submit() {
        val text = query.trim()
        if (text.isEmpty()) return
        WebBrowserPrefs.setSearchEngine(context, engine.id)
        if (openWebInput(context, text, engine)) onSubmitted()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.88f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 8.dp
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                Text(
                    text = "搜索或输入网址",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = onSurface
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    engines.forEach { item ->
                        val selected = item.id == engine.id
                        val shape = RoundedCornerShape(10.dp)
                        Text(
                            text = item.name,
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .background(
                                    if (selected) UiColors.accentFg.copy(alpha = 0.14f) else Color.Transparent,
                                    shape
                                )
                                .saltRowClickable(shape) {
                                    engine = item
                                    WebBrowserPrefs.setSearchEngine(context, item.id)
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) UiColors.accentFg else UiColors.subText,
                            maxLines = 1
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(onSurface.copy(alpha = 0.06f))
                        .padding(start = 12.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focusRequester),
                        singleLine = true,
                        textStyle = TextStyle(fontSize = 15.sp, color = onSurface),
                        cursorBrush = SolidColor(UiColors.accentFg),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { submit() }),
                        decorationBox = { inner ->
                            Box {
                                if (query.isEmpty()) {
                                    Text(
                                        text = "搜索或输入网址",
                                        fontSize = 15.sp,
                                        color = onSurface.copy(alpha = 0.35f)
                                    )
                                }
                                inner()
                            }
                        }
                    )
                    Text(
                        text = "✕",
                        modifier = Modifier
                            .saltRowClickable(RoundedCornerShape(8.dp)) { onDismiss() }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        fontSize = 15.sp,
                        color = onSurface.copy(alpha = 0.5f)
                    )
                    Text(
                        text = "✓",
                        modifier = Modifier
                            .saltRowClickable(RoundedCornerShape(8.dp)) { submit() }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        fontSize = 18.sp,
                        color = UiColors.accentFg
                    )
                }
            }
        }
    }
}

/**
 * 自定义搜索引擎的编辑弹窗：名称与搜索地址模板（含 `%s`）。
 *
 * 校验在弹窗内即时做：保存时若有不合法的项，就地显示说明，不关闭弹窗。
 */
@Composable
internal fun WebEngineEditDialog(
    onDismiss: () -> Unit,
    onSave: (name: String, template: String) -> Boolean
) {
    var name by remember { mutableStateOf("") }
    var template by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }
    val onSurface = MaterialTheme.colorScheme.onSurface
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    fun save() {
        val nameError = WebSearchEngines.validateCustomName(name)
        if (nameError != null) {
            error = nameError
            return
        }
        val templateError = WebSearchEngines.validateTemplate(template)
        if (templateError != null) {
            error = templateError
            return
        }
        if (onSave(name, template)) onDismiss() else error = "保存失败，请重试"
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.88f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 8.dp
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                Text(
                    text = "添加搜索引擎",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = onSurface
                )
                Spacer(Modifier.height(10.dp))
                WebEngineField(
                    value = name,
                    placeholder = "引擎名称，如 示例搜索",
                    modifier = Modifier.focusRequester(focusRequester),
                    onValueChange = {
                        name = it
                        error = null
                    }
                )
                Spacer(Modifier.height(8.dp))
                WebEngineField(
                    value = template,
                    placeholder = "https://example.com/search?q=%s",
                    onValueChange = {
                        template = it
                        error = null
                    }
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = error ?: "模板里的 %s 会替换为搜索词",
                    modifier = Modifier.padding(horizontal = 4.dp),
                    fontSize = 11.sp,
                    color = if (error != null) MaterialTheme.colorScheme.error else UiColors.subText,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End
                ) {
                    Text(
                        text = "取消",
                        modifier = Modifier
                            .saltRowClickable(RoundedCornerShape(8.dp)) { onDismiss() }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        fontSize = 13.sp,
                        color = UiColors.subText
                    )
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = "保存",
                        modifier = Modifier
                            .saltRowClickable(RoundedCornerShape(8.dp)) { save() }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = UiColors.accentFg
                    )
                }
            }
        }
    }
}

@Composable
private fun WebEngineField(
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(onSurface.copy(alpha = 0.06f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = modifier.fillMaxWidth(),
            singleLine = true,
            textStyle = TextStyle(fontSize = 14.sp, color = onSurface),
            cursorBrush = SolidColor(UiColors.accentFg),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            fontSize = 14.sp,
                            color = onSurface.copy(alpha = 0.35f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    inner()
                }
            }
        )
    }
}
