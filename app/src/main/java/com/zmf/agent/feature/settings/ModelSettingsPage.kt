package com.zmf.agent.feature.settings
import com.zmf.agent.core.model.PermissionLevel

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.zmf.agent.capability.config.ApiConfig
import com.zmf.agent.infra.llm.ModelOverride
import com.zmf.agent.infra.llm.ProviderConfig
import com.zmf.agent.infra.llm.ProviderFactory
import com.zmf.agent.infra.llm.ProviderStore
import com.zmf.agent.infra.api.BalanceResult
import com.zmf.agent.uikit.common.saltCardRow
import com.zmf.agent.uikit.common.blockTapsOnly
import com.zmf.agent.uikit.common.saltRowClickable
import com.zmf.agent.uikit.common.stableStatusBarPadding
import com.zmf.agent.uikit.components.salt.SaltSwitch
import com.zmf.agent.uikit.theme.Motion
import com.zmf.agent.uikit.theme.Palette
import com.zmf.agent.uikit.common.saltFieldColors
import com.zmf.agent.uikit.theme.isDarkSurface
import com.zmf.agent.uikit.theme.UiColors
import com.zmf.agent.infra.llm.ProviderCatalog

/**
 * 「模型」页（二级）：多提供商目录 + 单个提供商的编辑表单 + 思考强度 + 执行权限 + 余额。
 *
 * 添加提供商改为列表末尾展开的单张卡片：卡片顶部一行两个页签，左「模型提供商」、
 * 右「自定义模型 API」，默认停在内置页并选中列表第一项（DeepSeek）；两页输入各自保留，
 * 切换页签不丢已填内容。表单做成页内展开卡而非新页面，展开使用 animateContentSize 与 Motion 弹簧，
 * 与抽屉、工具卡一致。
 */
@Composable
fun ModelSettingsPage(
    onBack: () -> Unit,
    providers: List<ProviderConfig>,
    currentProviderId: String,
    onSelectProvider: (String) -> Unit,
    onSaveProvider: (ProviderConfig) -> Unit,
    onDeleteProvider: (String) -> Unit,
    models: List<Pair<String, String>>,
    thinkingEnabled: Boolean,
    thinkingEffort: String,
    onThinkingToggle: (Boolean) -> Unit,
    onPickEffort: (String) -> Unit,
    permission: PermissionLevel,
    onPickPermission: (PermissionLevel) -> Unit,
    balance: BalanceResult?,
    balanceBusy: Boolean,
    onBalance: () -> Unit
) {
    // null = 表单收起；草稿直接就是 ProviderConfig，保存时原样回传，页面不必知道字段清单
    var draft by remember { mutableStateOf<ProviderConfig?>(null) }
    // 添加面板：一张卡片两个页签（0 内置提供商 / 1 自定义模型 API），默认停在内置页。
    // 两页的输入都提到这一层，切页只换可见内容，已填内容不丢。
    var addOpen by remember { mutableStateOf(false) }
    var addTab by remember { mutableStateOf(ADD_TAB_BUILTIN) }
    var addTemplate by remember { mutableStateOf<ProviderConfig?>(null) }
    var builtinKey by remember { mutableStateOf("") }
    var builtinKeyVisible by remember { mutableStateOf(false) }
    var customDraft by remember { mutableStateOf<ProviderConfig?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }
    // 内置模板目录固定，读取一次；「提供商」默认选中第一项（DeepSeek），不留空占位
    val catalog = remember { ProviderStore.catalog() }
    // 自定义表单的输入状态随面板保留：切到内置页再切回来，已填内容原样还在
    val customForm = remember(customDraft?.id) {
        customDraft?.let { ProviderFormState(it) }
    }
    // 思考强度、执行权限与余额均改为行内展开：状态提升至此，收起后再次展开不会丢失已查询到的结果
    var thinkingOpen by remember { mutableStateOf(false) }
    var permissionOpen by remember { mutableStateOf(false) }
    var balanceOpen by remember { mutableStateOf(false) }

    // 关掉的 provider 不显示（迁移时旧 OpenAI/Kimi 模板会被置 enabled=false）
    val visibleProviders = providers.filter { it.enabled }
    // 余额只登记了 DeepSeek 一条路径；其余模型点击后只给出不支持说明
    val currentProvider = providers.firstOrNull { it.id == currentProviderId }
    val balanceSupported = ProviderCatalog.balancePath(currentProvider?.id.orEmpty()) != null

    val resetAdd: () -> Unit = {
        addOpen = false
        addTab = ADD_TAB_BUILTIN
        addTemplate = null
        builtinKey = ""
        builtinKeyVisible = false
        customDraft = null
    }

    Surface(
        // 铺满且不透明；最外层拦截点击，避免事件穿透到下方的页面
        modifier = Modifier
            .fillMaxSize()
            .blockTapsOnly(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .stableStatusBarPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "←",
                    modifier = Modifier
                        .saltRowClickable(RoundedCornerShape(50)) { onBack() }
                        .padding(horizontal = 12.dp, vertical = 14.dp),
                    fontSize = 20.sp,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "模型",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
            Spacer(Modifier.height(6.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "填入各提供商的 API 密钥即可使用其模型。",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )

                // 提供商列表：点击整行即为选中，右侧胶囊为编辑。
                // 表单紧贴被编辑的行展开：若挂到列表末尾，编辑第一条时表单会在最下方展开，
                // 点击位置与内容出现位置不一致，易被误认为无响应。
                visibleProviders.forEach { cfg ->
                    // 每一行自带一个可动画的容器：表单在这行下面展开/收起时由它撑高度
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(animationSpec = Motion.spring()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        ProviderRow(
                            cfg = cfg,
                            selected = cfg.id == currentProviderId,
                            onSelect = { onSelectProvider(cfg.id) },
                            onEdit = { draft = cfg }
                        )
                        draft?.takeIf { it.id == cfg.id }?.let { editing ->
                            ProviderFormCard(
                                initial = editing,
                                canDelete = providers.size > 1,
                                onDelete = {
                                    draft = null
                                    onDeleteProvider(editing.id)
                                },
                                onCancel = { draft = null },
                                onSave = { saved ->
                                    draft = null
                                    onSaveProvider(saved)
                                }
                            )
                        }
                    }
                }

                // 添加：点虚线按钮在列表末尾展开一张卡片，标题行在卡片内，两个页签共用这张卡
                if (addOpen) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(animationSpec = Motion.spring())
                    ) {
                        SettingsCard {
                            Column {
                                AddModeSwitch(
                                    selected = addTab,
                                    onSelect = { index ->
                                        if (index == ADD_TAB_CUSTOM && customDraft == null) {
                                            customDraft = newCustomDraft()
                                        }
                                        addTab = index
                                    }
                                )
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
                                )
                                if (addTab == ADD_TAB_BUILTIN) {
                                    BuiltinProviderBody(
                                        template = addTemplate,
                                        apiKey = builtinKey,
                                        keyVisible = builtinKeyVisible,
                                        onKeyChange = { builtinKey = it },
                                        onToggleKey = { builtinKeyVisible = !builtinKeyVisible },
                                        onPickProvider = { pickerOpen = true },
                                        onCancel = resetAdd,
                                        onSave = {
                                            val picked = addTemplate
                                            if (picked != null) {
                                                val saved = draftFrom(picked, providers)
                                                    .copy(apiKey = builtinKey.trim())
                                                resetAdd()
                                                onSaveProvider(saved)
                                            }
                                        }
                                    )
                                } else {
                                    val draftConfig = customDraft
                                    val formState = customForm
                                    if (draftConfig != null && formState != null) {
                                        ProviderFormBody(
                                            initial = draftConfig,
                                            state = formState,
                                            canDelete = false,
                                            onDelete = {},
                                            onCancel = resetAdd,
                                            onSave = { saved ->
                                                resetAdd()
                                                onSaveProvider(saved)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // 虚线圈按钮：明确表示此处为「新增一条」而非跳转页面
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .dashedOutline(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f), 18.dp)
                            .saltRowClickable(RoundedCornerShape(18.dp)) {
                                // 默认选中列表第一项（DeepSeek），打开即可填 Key 保存
                                if (addTemplate == null) addTemplate = catalog.firstOrNull()
                                addOpen = true
                            }
                            .padding(vertical = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "＋ 添加模型提供商",
                            fontSize = 15.sp,
                            color = Palette.Neutral
                        )
                    }
                }

                // 思考强度：开关 + 三档共三行，宜就地展开，无需再增加一层页面
                SettingsCard {
                    Column {
                        ExpandRow(
                            title = "思考强度",
                            value = if (thinkingEnabled) {
                                ApiConfig.effortLabel(thinkingEffort)
                            } else {
                                "已关闭"
                            },
                            expanded = thinkingOpen,
                            onClick = { thinkingOpen = !thinkingOpen }
                        )
                        AnimatedVisibility(
                            visible = thinkingOpen,
                            enter = expandVertically(animationSpec = Motion.spring()) + fadeIn(Motion.fadeIn()),
                            exit = shrinkVertically(animationSpec = Motion.spring()) + fadeOut(Motion.fadeOut())
                        ) {
                            Column {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (thinkingEnabled) "已开启" else "已关闭",
                                        modifier = Modifier.weight(1f),
                                        fontSize = 15.sp,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    SaltSwitch(
                                        checked = thinkingEnabled,
                                        onCheckedChange = onThinkingToggle
                                    )
                                }
                                // 三档显示英文标签，接口取值只在数据层
                                ProviderCatalog.VALID_EFFORTS.forEach { value ->
                                    EffortRow(
                                        text = ApiConfig.effortLabel(value),
                                        selected = thinkingEnabled &&
                                            ApiConfig.effortLabel(value) == ApiConfig.effortLabel(thinkingEffort),
                                        enabled = thinkingEnabled,
                                        onClick = { onPickEffort(value) }
                                    )
                                }
                                SettingsNote(
                                    text = "此处控制当前会话的思考强度；在会话中修改只影响该会话。"
                                )
                            }
                        }
                    }
                }

                // 执行权限：与输入区浮层的权限胶囊是同一份设置，在一处改动，另一处立即跟着变
                SettingsCard {
                    Column {
                        ExpandRow(
                            title = "执行权限",
                            value = permissionTitle(permission),
                            expanded = permissionOpen,
                            onClick = { permissionOpen = !permissionOpen }
                        )
                        AnimatedVisibility(
                            visible = permissionOpen,
                            enter = expandVertically(animationSpec = Motion.spring()) + fadeIn(Motion.fadeIn()),
                            exit = shrinkVertically(animationSpec = Motion.spring()) + fadeOut(Motion.fadeOut())
                        ) {
                            Column {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
                                )
                                PermissionLevel.entries.forEach { level ->
                                    PermissionTierRow(
                                        title = permissionTitle(level),
                                        selected = level == permission,
                                        onClick = { onPickPermission(level) }
                                    )
                                }
                                SettingsNote(
                                    text = "此处仅为新建会话的默认档位；在会话中切换只影响该会话，" +
                                        "不会回写这里。"
                                )
                            }
                        }
                    }
                }

                SettingsCard {
                    Column {
                        ExpandRow(
                            title = "余额",
                            // 查询进行中时行尾显示进度，且整行不可点击：避免并发查询同一份数据
                            value = when {
                                balanceBusy -> "查询中…"
                                !balanceSupported -> "不支持"
                                else -> null
                            },
                            expanded = balanceOpen,
                            enabled = !balanceBusy,
                            onClick = {
                                // 收起不清除结果：查询后立即收起，再次展开仍可查看上一次的结果
                                balanceOpen = !balanceOpen
                                if (balanceOpen && balanceSupported) onBalance()
                            }
                        )
                        AnimatedVisibility(
                            visible = balanceOpen,
                            enter = expandVertically(animationSpec = Motion.spring()) + fadeIn(Motion.fadeIn()),
                            exit = shrinkVertically(animationSpec = Motion.spring()) + fadeOut(Motion.fadeOut())
                        ) {
                            Column {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
                                )
                                Column(modifier = Modifier.padding(top = 6.dp, bottom = 8.dp)) {
                                    if (!balanceSupported) {
                                        BalanceText(
                                            text = "暂不支持对正使用模型的余额查询",
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                        )
                                    } else if (balanceBusy || balance == null) {
                                        BalanceText(
                                            text = "查询中…",
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                        )
                                    } else {
                                        ProviderBalanceLines(balance)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (pickerOpen) {
        CatalogPickerDialog(
            onDismiss = { pickerOpen = false },
            onPick = { template ->
                pickerOpen = false
                addTemplate = template
                // 换模板等同于换一份配置：上一份已填的 Key 不再适用
                builtinKey = ""
                builtinKeyVisible = false
            }
        )
    }
}

/** 新自定义提供商的空白草稿；id 时间戳确保同一毫秒内连续创建也不重复。 */
private fun newCustomDraft(): ProviderConfig = ProviderConfig(
    id = ProviderStore.newCustomId(),
    name = "自定义 API",
    baseUrl = "",
    apiKey = "",
    models = emptyList(),
    builtIn = false,
    protocol = ProviderFactory.PROTOCOL_OPENAI_CHAT,
    catalogId = null,
    enabled = true
)

/** 添加卡片的两个页签：0 = 内置提供商，1 = 自定义模型 API。 */
private const val ADD_TAB_BUILTIN = 0
private const val ADD_TAB_CUSTOM = 1

/**
 * 添加卡片的页签行：整行两段等宽，左「模型提供商」、右「自定义模型 API」。
 *
 * 取向与 `SaltSegmented` 一致（4% 轨道、10dp 外圆角、选中墨底反白、13sp），
 * 差别只在两段等分整个卡片宽度，使用户一眼看出这是同一张卡的两个页面。
 */
@Composable
private fun AddModeSwitch(selected: Int, onSelect: (Int) -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .background(onSurface.copy(alpha = 0.04f), RoundedCornerShape(10.dp))
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        listOf("模型提供商", "自定义模型 API").forEachIndexed { index, label ->
            val active = index == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (active) onSurface else Color.Transparent)
                    .saltRowClickable(RoundedCornerShape(8.dp)) { onSelect(index) }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    fontSize = 13.sp,
                    maxLines = 1,
                    color = if (active) {
                        MaterialTheme.colorScheme.surface
                    } else {
                        onSurface.copy(alpha = 0.55f)
                    }
                )
            }
        }
    }
}

/**
 * 内置模板页：只让用户选提供商并填 API Key。
 *
 * 选中模板即回填默认名、端点、协议与模型列表；端点与模型只读展示，避免用户改坏模板。
 * 输入状态由调用方持有，两个页签之间切换时不会清空已填的 Key。
 */
@Composable
private fun BuiltinProviderBody(
    template: ProviderConfig?,
    apiKey: String,
    keyVisible: Boolean,
    onKeyChange: (String) -> Unit,
    onToggleKey: () -> Unit,
    onPickProvider: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val fieldColors = saltFieldColors()
    val catalogId = template?.let { it.catalogId ?: it.id }
    val googleHint = catalogId == ProviderCatalog.CATALOG_GOOGLE

    Column(
        modifier = Modifier.padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        FormLabel(text = "提供商")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(onSurface.copy(alpha = 0.05f), RoundedCornerShape(12.dp))
                .saltRowClickable(RoundedCornerShape(12.dp)) { onPickProvider() }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = template?.name ?: "选择内置提供商",
                modifier = Modifier.weight(1f),
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (template == null) onSurface.copy(alpha = 0.45f) else onSurface
            )
            Text(text = "▾", fontSize = 12.sp, color = onSurface.copy(alpha = 0.35f))
        }

        if (template != null) {
            Text(
                text = template.baseUrl,
                modifier = Modifier.padding(horizontal = 2.dp),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = onSurface.copy(alpha = 0.45f)
            )
            if (googleHint) {
                Text(
                    text = "Gemini 经兼容端点接入",
                    modifier = Modifier.padding(horizontal = 2.dp),
                    fontSize = 11.sp,
                    color = onSurface.copy(alpha = 0.45f)
                )
            }
            val modelNames = ProviderCatalog.modelsOf(catalogId.orEmpty())
                .joinToString("、") { it.displayName }
            if (modelNames.isNotEmpty()) {
                Text(
                    text = "默认模型：" + modelNames,
                    modifier = Modifier.padding(horizontal = 2.dp),
                    fontSize = 11.sp,
                    color = onSurface.copy(alpha = 0.45f)
                )
            }
        }

        FormLabel(text = "API 密钥")
        OutlinedTextField(
            value = apiKey,
            onValueChange = onKeyChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            colors = fieldColors,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
            placeholder = { Text("未填写", fontSize = 13.sp) },
            visualTransformation = if (keyVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                Text(
                    text = if (keyVisible) "隐藏" else "显示",
                    modifier = Modifier
                        .saltRowClickable(RoundedCornerShape(8.dp)) { onToggleKey() }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    fontSize = 12.sp,
                    color = Palette.Neutral
                )
            }
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Spacer(Modifier.weight(1f))
            Pill(text = "取消", onClick = onCancel)
            Spacer(Modifier.width(8.dp))
            Pill(
                text = "保存",
                primary = true,
                enabled = template != null && template.baseUrl.isNotBlank(),
                onClick = onSave
            )
        }
    }
}

/**
 * 目录模板映射为编辑草稿。
 *
 * 同一厂商允许多份配置并存（例如两把不同的密钥，或一个直连地址与一个中转地址），
 * 因此目标 id 已被占用时**新建一条**，而非回落到既有条目：否则「添加」会变成
 * 编辑现有配置，保存后覆盖原有内容。
 */
private fun draftFrom(template: ProviderConfig, providers: List<ProviderConfig>): ProviderConfig {
    if (providers.none { it.id == template.id }) return template
    // 克隆内置模板时同时解除 builtIn 标记：新的一份配置需要能与原配置区分命名
    // （例如「GLM-直连」与「GLM-中转」），否则名称字段会被锁定为模板名。
    return template.copy(
        id = ProviderStore.newCustomId(),
        name = uniqueProviderName(template.name, providers),
        builtIn = false
    )
}

/** 在既有配置中取一个不重复的显示名：GLM-4.6、GLM-4.6 2、GLM-4.6 3…… */
private fun uniqueProviderName(base: String, providers: List<ProviderConfig>): String {
    val used = providers.map { it.name }.toSet()
    if (base !in used) return base
    var index = 2
    while ("$base $index" in used) index++
    return "$base $index"
}

/** 单个提供商的一行：名字 + 状态点 + 编辑胶囊；选中时套一圈 Salt 绿描边。 */
@Composable
private fun ProviderRow(
    cfg: ProviderConfig,
    selected: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (selected) UiColors.rowSelected else MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp)),
        border = if (selected) {
            BorderStroke(1.5.dp, if (isDarkSurface()) Palette.DarkStroke else Palette.LightStroke)
        } else null
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .saltCardRow() { onSelect() }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = cfg.name,
                modifier = Modifier.widthIn(max = 170.dp),
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.width(6.dp))
            // 有 Key 时才显示绿点：该行是「能否直接使用」的唯一提示
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(
                        color = if (cfg.apiKey.isNotBlank()) {
                            UiColors.success
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
                        },
                        shape = CircleShape
                    )
            )
            // 历史配置里存着未实现的协议：明确标出，避免用户以为只是「还没填 Key」
            if (!ProviderFactory.isProtocolSupported(cfg.protocol)) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "协议不受支持",
                    fontSize = 11.sp,
                    maxLines = 1,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Spacer(Modifier.weight(1f))
            Pill(text = "编辑", onClick = onEdit)
        }
    }
}

/** 编辑表单的输入状态；由调用方持有，切到另一页签再切回来时内容不丢。 */
private class ProviderFormState(initial: ProviderConfig) {
    var name by mutableStateOf(initial.name)
    var apiKey by mutableStateOf(initial.apiKey)
    var baseUrl by mutableStateOf(initial.baseUrl)
    var protocol by mutableStateOf(initial.protocol)
    var rows by mutableStateOf(initial.modelRows())
    var keyVisible by mutableStateOf(false)
    var protocolMenu by mutableStateOf(false)
}

/**
 * 编辑表单本体：一个 provider 一份草稿，不含卡片外壳。
 *
 * [state] 由调用方持有——添加面板的「自定义模型 API」页与外层编辑行共用这份实现，
 * 前者需要跨页签保留输入，后者按 provider id 在 [ProviderFormCard] 里 remember。
 */
@Composable
private fun ProviderFormBody(
    initial: ProviderConfig,
    state: ProviderFormState,
    canDelete: Boolean,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
    onSave: (ProviderConfig) -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    // 输入框配色统一由全局管理：见 uikit/common/SaltField.kt，本页不单独维护一份。
    val fieldColors = saltFieldColors()
    val catalogId = initial.catalogId ?: initial.id
    val protocolSupported = ProviderFactory.isProtocolSupported(state.protocol)
    val modelsValid = state.rows.isNotEmpty() && state.rows.all { it.id.isNotBlank() }
    val canSave = state.baseUrl.isNotBlank() && protocolSupported && modelsValid

    Column(
        modifier = Modifier.padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        FormLabel(text = "提供商名")
        OutlinedTextField(
            value = state.name,
            onValueChange = { state.name = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            colors = fieldColors,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
            placeholder = { Text("例如：我的中转 API", fontSize = 13.sp) }
        )

        if (catalogId == ProviderCatalog.CATALOG_GOOGLE) {
            Text(
                text = "Gemini 经兼容端点接入",
                fontSize = 11.sp,
                color = onSurface.copy(alpha = 0.45f)
            )
        }

        FormLabel(text = "API 地址")
        OutlinedTextField(
            value = state.baseUrl,
            onValueChange = { state.baseUrl = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            colors = fieldColors,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
            placeholder = { Text("https://...", fontSize = 13.sp) }
        )

        FormLabel(text = "协议")
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(onSurface.copy(alpha = 0.05f), RoundedCornerShape(12.dp))
                    .saltRowClickable(RoundedCornerShape(12.dp)) { state.protocolMenu = true }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = protocolLabel(state.protocol),
                    modifier = Modifier.weight(1f),
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (protocolSupported) onSurface else MaterialTheme.colorScheme.error
                )
                Text(text = "▾", fontSize = 12.sp, color = onSurface.copy(alpha = 0.35f))
            }
            DropdownMenu(
                expanded = state.protocolMenu,
                onDismissRequest = { state.protocolMenu = false }
            ) {
                SUPPORTED_PROTOCOLS.forEach { (value, label) ->
                    DropdownMenuItem(
                        text = { Text(label, fontSize = 14.sp) },
                        onClick = {
                            state.protocol = value
                            state.protocolMenu = false
                        }
                    )
                }
            }
        }
        if (!protocolSupported) {
            Text(
                text = "协议不受支持，请改为上面两项之一。",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.error
            )
        }

        FormLabel(text = "API 密钥")
        OutlinedTextField(
            value = state.apiKey,
            onValueChange = { state.apiKey = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            colors = fieldColors,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
            placeholder = { Text("可留空", fontSize = 13.sp) },
            visualTransformation = if (state.keyVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                Text(
                    text = if (state.keyVisible) "隐藏" else "显示",
                    modifier = Modifier
                        .saltRowClickable(RoundedCornerShape(8.dp)) {
                            state.keyVisible = !state.keyVisible
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    fontSize = 12.sp,
                    color = Palette.Neutral
                )
            }
        )

        FormLabel(text = "模型目录")

        if (state.rows.isEmpty()) {
            Text(
                text = "还没有模型，至少添加一个。",
                fontSize = 12.sp,
                color = onSurface.copy(alpha = 0.45f)
            )
        } else {
            state.rows.forEachIndexed { index, row ->
                ModelRowEditor(
                    row = row,
                    onChange = { updated ->
                        state.rows = state.rows.toMutableList().also { it[index] = updated }
                    },
                    onRemove = { state.rows = state.rows.filterIndexed { i, _ -> i != index } }
                )
            }
        }

        Text(
            text = "＋ 添加模型",
            modifier = Modifier
                .saltRowClickable(RoundedCornerShape(8.dp)) {
                    state.rows = state.rows + ModelRow()
                }
                .padding(vertical = 6.dp),
            fontSize = 13.sp,
            color = Palette.Neutral
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (canDelete) {
                Text(
                    text = "删除",
                    modifier = Modifier
                        .saltRowClickable(RoundedCornerShape(8.dp), onClick = onDelete)
                        .padding(vertical = 8.dp),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Spacer(Modifier.weight(1f))
            Pill(text = "取消", onClick = onCancel)
            Spacer(Modifier.width(8.dp))
            Pill(
                text = "保存",
                primary = true,
                enabled = canSave,
                onClick = {
                    onSave(
                        initial.copy(
                            name = state.name.trim().ifBlank { "自定义 API" },
                            baseUrl = state.baseUrl.trim(),
                            apiKey = state.apiKey.trim(),
                            models = state.rows.map { it.id.trim() }
                                .filter { it.isNotEmpty() }
                                .distinct(),
                            modelCaps = state.rows.toModelOverrides(catalogId),
                            protocol = state.protocol
                        )
                    )
                }
            )
        }
    }
}

/** 编辑表单：一个 provider 一份草稿；表单状态按 provider id 持有，输入时不重排。 */
@Composable
private fun ProviderFormCard(
    initial: ProviderConfig,
    canDelete: Boolean,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
    onSave: (ProviderConfig) -> Unit
) {
    val state = remember(initial.id) { ProviderFormState(initial) }
    SettingsCard {
        ProviderFormBody(
            initial = initial,
            state = state,
            canDelete = canDelete,
            onDelete = onDelete,
            onCancel = onCancel,
            onSave = onSave
        )
    }
}

/** 一行模型：ID 必填，其余为可选覆盖；推理等级按统一档位多选。 */
@Composable
private fun ModelRowEditor(
    row: ModelRow,
    onChange: (ModelRow) -> Unit,
    onRemove: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val fieldColors = saltFieldColors()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(onSurface.copy(alpha = 0.05f), RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = row.id,
                onValueChange = { onChange(row.copy(id = it)) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                colors = fieldColors,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                placeholder = { Text("模型 ID（必填）", fontSize = 13.sp) }
            )
            Text(
                text = "×",
                modifier = Modifier
                    .saltRowClickable(RoundedCornerShape(50)) { onRemove() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                fontSize = 15.sp,
                color = onSurface.copy(alpha = 0.4f)
            )
        }
        OutlinedTextField(
            value = row.displayName,
            onValueChange = { onChange(row.copy(displayName = it)) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            colors = fieldColors,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
            placeholder = { Text("显示名（可选）", fontSize = 13.sp) }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = row.contextWindow,
                onValueChange = { onChange(row.copy(contextWindow = it.filter { c -> c.isDigit() })) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                colors = fieldColors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                placeholder = { Text("上下文窗口", fontSize = 13.sp) }
            )
            OutlinedTextField(
                value = row.maxOutput,
                onValueChange = { onChange(row.copy(maxOutput = it.filter { c -> c.isDigit() })) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                colors = fieldColors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                placeholder = { Text("最大输出", fontSize = 13.sp) }
            )
        }
        FormLabel(text = "推理等级")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ProviderCatalog.THINKING_LEVEL_ORDER.forEach { level ->
                LevelChip(
                    text = level,
                    selected = level in row.levels
                ) {
                    onChange(
                        row.copy(
                            levels = if (level in row.levels) {
                                row.levels - level
                            } else {
                                row.levels + level
                            }
                        )
                    )
                }
            }
        }
    }
}

/** 草稿行 → modelCaps：只保留与目录默认值不同的项，内置目录条目因此保持为空。 */
private fun List<ModelRow>.toModelOverrides(catalogId: String): Map<String, ModelOverride> {
    val out = LinkedHashMap<String, ModelOverride>()
    for (row in this) {
        val id = row.id.trim()
        if (id.isEmpty()) continue
        val base = ProviderCatalog.capabilityOf(catalogId, id)
        val displayName = row.displayName.trim().takeIf { it.isNotEmpty() && it != base.displayName }
        val contextWindow = row.contextWindow.trim().toIntOrNull()
            ?.takeIf { it > 0 && it != base.contextWindow }
        val maxOutput = row.maxOutput.trim().toIntOrNull()
            ?.takeIf { it > 0 && it != base.maxOutput }
        val levels = row.levels.takeIf {
            it.isNotEmpty() && it != ProviderCatalog.catalogThinkingLevels(base)
        }
        if (displayName != null || contextWindow != null || maxOutput != null || levels != null) {
            out[id] = ModelOverride(
                displayName = displayName,
                contextWindow = contextWindow,
                maxOutput = maxOutput,
                thinkingLevels = levels ?: emptyList()
            )
        }
    }
    return out
}

/** 记录里的模型 → 编辑行：用户覆盖优先，其次目录默认值。 */
private fun ProviderConfig.modelRows(): List<ModelRow> {
    val cid = catalogId ?: id
    return models.map { modelId ->
        val capability = ProviderCatalog.capabilityOf(cid, modelId)
        val capOverride = modelCaps[modelId]
        ModelRow(
            id = modelId,
            displayName = capOverride?.displayName
                ?: capability.displayName.takeIf { it != modelId }.orEmpty(),
            contextWindow = (capOverride?.contextWindow ?: capability.contextWindow)
                .takeIf { it > 0 }?.toString().orEmpty(),
            maxOutput = (capOverride?.maxOutput ?: capability.maxOutput)
                .takeIf { it > 0 }?.toString().orEmpty(),
            levels = capOverride?.thinkingLevels?.takeIf { it.isNotEmpty() }
                ?: ProviderCatalog.catalogThinkingLevels(capability)
        )
    }
}

private data class ModelRow(
    val id: String = "",
    val displayName: String = "",
    val contextWindow: String = "",
    val maxOutput: String = "",
    val levels: List<String> = emptyList()
)

/** 模型页只放出已实现的两个协议；未实现的协议不出现在下拉里。 */
private val SUPPORTED_PROTOCOLS: List<Pair<String, String>> = listOf(
    ProviderFactory.PROTOCOL_OPENAI_CHAT to "OpenAI Chat Completions",
    ProviderFactory.PROTOCOL_ANTHROPIC_MESSAGES to "Anthropic Messages"
)

private fun protocolLabel(value: String): String =
    SUPPORTED_PROTOCOLS.firstOrNull { it.first == value }?.second ?: value

/** 目录选择弹窗：一行一个内置模板（不含「自定义」），点哪行回填哪行。 */
@Composable
private fun CatalogPickerDialog(
    onDismiss: () -> Unit,
    onPick: (ProviderConfig) -> Unit
) {
    // 目录为固定模板，读取一次即可，无需在每次重组时重新读取
    val catalog = remember { ProviderStore.catalog() }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.86f)
                .clip(RoundedCornerShape(24.dp)),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 20.dp, vertical = 12.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "选择模型提供商",
                    modifier = Modifier.padding(vertical = 8.dp),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                catalog.forEach { template ->
                    Text(
                        text = template.name,
                        modifier = Modifier
                            .fillMaxWidth()
                            .saltCardRow() { onPick(template) }
                            .padding(vertical = 13.dp),
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

/**
 * 设置项下方的说明文字。
 *
 * 与行内说明的区别：行内说明描述「这一项是什么」，此处专门交代「改动的作用范围」，
 * 二者混排会让用户误判默认值与会话内取值的优先级。
 */
@Composable
private fun SettingsNote(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp),
        fontSize = 11.sp,
        lineHeight = 16.sp,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
    )
}

/** 分组卡片：Salt 的圆角 16dp，卡片底走 colorScheme.surface，不描边。 */
@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        // 卡片自身裁剪：行内的矩形波纹即使铺到边界，也只会出现在 16dp 圆弧内
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
    ) {
        content()
    }
}

/**
 * 展开行：右侧只放状态值 + 会翻转的「▾」。
 *
 * 使用「▾」而非「›」：点击后是在本行下方展开，而非跳转页面，使用箭头易被理解为需要进入下一层。
 * 翻转角度走弹簧，和展开区的高度动画同一条时间线。
 */
@Composable
private fun ExpandRow(
    title: String,
    value: String? = null,
    expanded: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val glyphAngle by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = Motion.spring(),
        label = "modelExpandGlyph"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .saltCardRow(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            fontSize = 15.sp,
            color = onSurface.copy(alpha = if (enabled) 1f else 0.4f)
        )
        if (value != null) {
            Text(
                text = value,
                modifier = Modifier.widthIn(max = 180.dp),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = onSurface.copy(alpha = 0.45f)
            )
        }
        Text(
            text = "▾",
            modifier = Modifier
                .padding(start = 6.dp)
                .rotate(glyphAngle),
            fontSize = 12.sp,
            color = onSurface.copy(alpha = 0.35f)
        )
    }
}

/** 一行强度：选中绿字 + 右侧绿点；思考关着时整行压暗且点不动，不给假按钮。 */
@Composable
private fun EffortRow(
    text: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .saltCardRow(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            fontSize = 15.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = when {
                !enabled -> onSurface.copy(alpha = 0.3f)
                selected -> UiColors.accentFg
                else -> onSurface
            }
        )
    }
}

/** 一行执行权限：只有档位名，选中靠加粗与右侧圆点表达。 */
@Composable
private fun PermissionTierRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .saltCardRow { onClick() }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            fontSize = 15.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = onSurface
        )
        // 选中点：卡片底色已经说明选中，这里只补一个 8dp 的实心点，颜色跟正文走
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(
                    color = if (selected) onSurface else Color.Transparent,
                    shape = CircleShape
                )
        )
    }
}

/** 三档的界面名：与输入区权限浮层同一套说法，两处看到的档位名必须一致。 */
private fun permissionTitle(level: PermissionLevel): String = when (level) {
    PermissionLevel.READ_ONLY -> "仅可查看"
    PermissionLevel.WORKSPACE -> "工作区内修改"
    PermissionLevel.FULL -> "完全权限"
}

/** 胶囊按钮：主按钮吃 Salt 绿，次要按钮吃 6% 淡影（和 SchedulePage 的 chip 同一套观感）。 */
@Composable
private fun Pill(
    text: String,
    primary: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val background = when {
        !enabled -> onSurface.copy(alpha = 0.06f)
        primary -> UiColors.accentFg
        else -> onSurface.copy(alpha = 0.08f)
    }
    // 绿底上使用深色文字：白字置于 #8BCF00 上对比度过低
    val content = when {
        !enabled -> onSurface.copy(alpha = 0.3f)
        primary -> Palette.DarkBackground
        else -> onSurface.copy(alpha = 0.8f)
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = background,
        modifier = Modifier.saltRowClickable(RoundedCornerShape(16.dp), enabled = enabled, onClick = onClick)
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
            fontSize = 14.sp,
            color = content
        )
    }
}

/** 推理等级多选小胶囊：选中用中性实底 + 正文色，未选中用 6% 淡底。 */
@Composable
private fun LevelChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) onSurface.copy(alpha = 0.12f) else onSurface.copy(alpha = 0.05f),
        modifier = Modifier.saltRowClickable(RoundedCornerShape(12.dp), onClick = onClick)
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            fontSize = 12.sp,
            maxLines = 1,
            color = if (selected) onSurface else onSurface.copy(alpha = 0.55f)
        )
    }
}

/** 表单里的小标题；不给解释性小字，只标字段名。 */
@Composable
private fun FormLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    )
}

/** 余额明细：失败一行红字，成功先报可用性再逐币种列总额/赠送/充值。 */
@Composable
private fun ProviderBalanceLines(result: BalanceResult) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    if (!result.ok) {
        BalanceText(
            text = result.error.ifBlank { "余额查询失败" },
            color = MaterialTheme.colorScheme.error
        )
    } else {
        BalanceText(
            text = if (result.isAvailable) "账户可用" else "账户不可用",
            color = if (result.isAvailable) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
        )
        if (result.infos.isEmpty()) {
            BalanceText(text = "无余额明细", color = onSurface.copy(alpha = 0.45f))
        }
        result.infos.forEach { info ->
            BalanceText(
                text = info.currency.ifBlank { "币种未知" } +
                    " 总额 " + info.totalBalance.ifBlank { "-" } +
                    "（赠送 " + info.grantedBalance.ifBlank { "-" } +
                    " / 充值 " + info.toppedUpBalance.ifBlank { "-" } + "）",
                color = onSurface.copy(alpha = 0.6f)
            )
        }
    }
}

/** 余额明细的一行；金额按字符串存，这里只排版不做数字格式化。 */
@Composable
private fun BalanceText(text: String, color: Color) {
    Text(
        text = text,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        fontSize = 12.sp,
        color = color
    )
}

/**
 * 虚线圆角描边：Compose 没有现成的虚线边框，这里自己画一层，
 * 避免为「添加」这一个按钮引入额外依赖。
 */
private fun Modifier.dashedOutline(color: Color, radius: Dp): Modifier = drawBehind {
    drawRoundRect(
        color = color,
        cornerRadius = CornerRadius(radius.toPx(), radius.toPx()),
        style = Stroke(
            width = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))
        )
    )
}
