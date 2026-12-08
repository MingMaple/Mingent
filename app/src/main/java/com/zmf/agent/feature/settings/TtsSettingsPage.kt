package com.zmf.agent.feature.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.capability.tts.TtsRuntime
import com.zmf.agent.core.prefs.TtsPrefs
import com.zmf.agent.infra.tts.TtsEngineKind
import com.zmf.agent.infra.tts.TtsVoice
import com.zmf.agent.infra.tts.displayName
import com.zmf.agent.infra.tts.systemVoiceName
import com.zmf.agent.uikit.common.Chevron
import com.zmf.agent.uikit.common.ChevronKind
import com.zmf.agent.uikit.common.ChevronSize
import com.zmf.agent.uikit.common.blockTapsOnly
import com.zmf.agent.uikit.common.saltCardRow
import com.zmf.agent.uikit.common.saltRowClickable
import com.zmf.agent.uikit.common.stableStatusBarPadding
import com.zmf.agent.uikit.components.salt.SaltSwitch
import com.zmf.agent.uikit.theme.Motion
import com.zmf.agent.uikit.theme.Palette
import kotlin.math.roundToInt

/** 音色折叠条的固定高度：条上显示当前音色，点开才铺开列表。 */
private val VoiceBarHeight = 52.dp

/** 音色行的固定高度：单行选择行的行高不随字号变化。 */
private val VoiceRowHeight = 44.dp

/** 不提供的方言音色：辽宁、陕西两项只差口音，却各占一个女声名额。 */
private val DialectVoiceIds = setOf(
    "zh-CN-liaoning-XiaobeiNeural",
    "zh-CN-shaanxi-XiaoniNeural"
)

/** 在线引擎除大陆普通话外补列的两项：台湾腔同属普通话，用于补齐女声。 */
private val ExtraChineseVoiceIds = setOf(
    "zh-TW-HsiaoChenNeural",
    "zh-TW-HsiaoYuNeural"
)

/**
 * 「语音朗读」页（设置首页 → 语音朗读）：引擎、朗读与说明三张卡。
 *
 * 引擎与音色、语速、自动朗读都写 [TtsPrefs]，页面不持有副本：离开页面再进入即读到最新值。
 * 音色列表从 [TtsRuntime] 取快照与补齐，页面不直接调用在线端点；试听与正式朗读的互斥
 * 由运行时负责，本页只在试听期间显示运行时的状态文案。音色清单固定，页面不提供刷新。
 *
 * 三张卡的分工：第一张决定「谁来读」与「要不要按朗读改写回复」，第二张决定「怎么读」，
 * 第三张只交代各开关的实际效果与联网事实，不参与设置——把说明混进设置项会让人以为它是可改的。
 */
@Composable
fun TtsSettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current

    var engine by remember { mutableStateOf(TtsPrefs.loadEngine(context)) }
    var rate by remember { mutableStateOf(TtsPrefs.loadRate(context)) }
    // 总开关是语速与自动朗读的上层：关闭后两者不再有机会起作用，因此先读它
    var speakEnabled by remember { mutableStateOf(TtsPrefs.loadEnabled(context)) }
    // 「按朗读改写回复」只决定提示词是否注入，与总开关、语速、自动朗读互不影响，故单独一份状态
    var writeForSpeech by remember { mutableStateOf(TtsPrefs.loadWriteForSpeech(context)) }
    var autoSpeak by remember { mutableStateOf(TtsPrefs.loadAutoSpeak(context)) }
    var edgeVoice by remember { mutableStateOf(TtsPrefs.loadEdgeVoice(context)) }
    var systemVoice by remember { mutableStateOf(TtsPrefs.loadSystemVoice(context)) }

    // 音色快照按引擎分开取：切到手机内置时列表整体换成系统引擎的 voices
    var voices by remember(engine) { mutableStateOf(TtsRuntime.cachedVoices(engine)) }
    // 音色折叠窗口默认收起；换引擎即复位，避免切到内置后仍停在上一引擎的展开态
    var pickerOpen by remember(engine) { mutableStateOf(false) }
    val status by TtsRuntime.status.collectAsState()

    val selectedVoice = if (engine == TtsPrefs.ENGINE_SYSTEM) systemVoice else edgeVoice
    val isSystem = engine == TtsPrefs.ENGINE_SYSTEM
    // 系统引擎是否装了可用服务：只在切到手机内置时查询一次，避免每次重组都问包管理器
    val systemReady = remember(isSystem) {
        !isSystem || TtsRuntime.systemAvailable(context)
    }

    // 进入页面与切换引擎时补齐列表：缓存 24 小时内直接返回，不产生额外请求
    LaunchedEffect(engine) {
        voices = TtsRuntime.loadVoices(context, engine, refresh = false)
    }

    // 总开关与两个子开关联动：关闭时把子开关当前值记进记忆并置 false，开启时按记忆恢复
    val onMasterChange: (Boolean) -> Unit = { on ->
        val children = TtsPrefs.setEnabled(context, on)
        speakEnabled = on
        writeForSpeech = children.writeForSpeech
        autoSpeak = children.autoSpeak
        // 关闭即刻静音：只收起入口而让声音继续，会被读成开关没生效
        if (!on) TtsRuntime.stop()
    }

    Surface(
        // 铺满且不透明；最外层拦截点击，避免事件穿透到设置首页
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
                    text = "语音朗读",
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
                // 卡一：总开关、语速与自动朗读（朗读功能的统筹项，置顶）
                TtsCard {
                    // 总开关置于本卡最上方：它决定朗读这一功能是否存在，
                    // 语速与自动朗读都是它的下级选项，顺序与依赖关系保持一致。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .saltCardRow { onMasterChange(!speakEnabled) }
                            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "启用语音朗读",
                            modifier = Modifier.weight(1f),
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        SaltSwitch(
                            checked = speakEnabled,
                            onCheckedChange = onMasterChange
                        )
                    }
                    TtsDivider()
                    // 「按朗读改写回复」紧接总开关：它改变的是助手怎么写，不是怎么读，
                    // 因此不放在语速与自动朗读那一组朗读参数里。
                    // 总开关关闭时一并禁用（灰显、不可点）：两个子开关的取值只随总开关走，
                    // 手动点亮一个「总开关关着」的子开关，会让模型收到「回复会被朗读」而实际没有朗读。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .saltCardRow(enabled = speakEnabled) {
                                val next = !writeForSpeech
                                writeForSpeech = next
                                TtsPrefs.saveWriteForSpeech(context, next)
                            }
                            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "按朗读改写回复",
                            modifier = Modifier.weight(1f),
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (speakEnabled) 1f else 0.45f)
                        )
                        SaltSwitch(
                            checked = writeForSpeech,
                            onCheckedChange = { on ->
                                writeForSpeech = on
                                TtsPrefs.saveWriteForSpeech(context, on)
                            },
                            enabled = speakEnabled
                        )
                    }
                    TtsDivider()
                    RateRow(
                        rate = rate,
                        onChange = { value ->
                            // 0.1 为一档：先吸附再落盘，避免滑杆连续值写进偏好
                            val snapped = (value * 10f).roundToInt() / 10f
                            rate = snapped
                            TtsPrefs.saveRate(context, snapped)
                        }
                    )
                    TtsDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .saltCardRow(enabled = speakEnabled) {
                                val next = !autoSpeak
                                autoSpeak = next
                                TtsPrefs.saveAutoSpeak(context, next)
                            }
                            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "自动朗读新回复",
                            modifier = Modifier.weight(1f),
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (speakEnabled) 1f else 0.45f)
                        )
                        SaltSwitch(
                            checked = autoSpeak,
                            onCheckedChange = { on ->
                                autoSpeak = on
                                TtsPrefs.saveAutoSpeak(context, on)
                            },
                            enabled = speakEnabled
                        )
                    }
                }

                // 卡二：引擎、音色与试听
                TtsCard {
                    EngineSwitchRow(
                        engine = engine,
                        onSelect = { picked ->
                            if (picked != engine) {
                                engine = picked
                                TtsPrefs.saveEngine(context, picked)
                            }
                        }
                    )
                    TtsDivider()
                    // 音色清单固定：在线取端点清单、内置取本机语音数据，刷新没有意义。
                    // 手机内置引擎在本机只提供一把嗓子（多语言条目听到的音色相同），
                    // 因此不提供选择，只保留试听。
                    val options = chineseVoices(voices, isSystem)
                    if (isSystem && !systemReady) {
                        Text(
                            text = "手机未安装可用的语音引擎；请在系统的文字转语音设置中启用一个引擎。",
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                        )
                    } else if (!isSystem && options.isEmpty()) {
                        Text(
                            text = "音色列表暂不可用；朗读仍按默认音色进行。",
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                        )
                    } else {
                        // 音色行随引擎收展：切到手机内置向上收起、切回在线向下展开，行高连续变化，
                        // 不做瞬间增删；首帧已在目标状态时不播动画，与全页动效口径一致
                        AnimatedVisibility(
                            visible = !isSystem,
                            enter = expandVertically(Motion.spring()) + fadeIn(Motion.fadeIn()),
                            exit = shrinkVertically(Motion.spring()) + fadeOut(Motion.fadeOut())
                        ) {
                            VoicePicker(
                                // 回落与展开区共用同一份可见清单：系统引擎只列中文，折叠条不能落到外语项上
                                currentLabel = currentVoiceLabel(options, selectedVoice, isSystem),
                                // 当前音色已在折叠条上，展开区不再重复列它
                                options = options.filter { it.id != selectedVoice },
                                expanded = pickerOpen,
                                onToggle = { pickerOpen = !pickerOpen },
                                onPick = { picked ->
                                    // 选中即保存并收起：折叠窗口只用来换一项，不必再手动收
                                    if (isSystem) {
                                        systemVoice = picked.id
                                        TtsPrefs.saveSystemVoice(context, picked.id)
                                    } else {
                                        edgeVoice = picked.id
                                        TtsPrefs.saveEdgeVoice(context, picked.id)
                                    }
                                    pickerOpen = false
                                }
                            )
                        }
                    }
                    TtsDivider()
                    // 试听排在音色列表之后：先选定音色再试听，试听对象与选中项一致
                    TtsActionRow(
                        title = "试听",
                        detail = if (status.previewing) "试听中…" else null,
                        enabled = true,
                        onClick = {
                            // 内置引擎不提供音色选择：试听与正式朗读统一用引擎默认音色
                            TtsRuntime.preview(
                                context,
                                engine,
                                if (isSystem) "" else selectedVoice,
                                rate
                            )
                        }
                    )
                    status.notice?.let { notice ->
                        Text(
                            text = notice,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp),
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                // 卡三：说明，仅陈述事实，不承载设置项（第一段交代卡一「按朗读改写回复」的效果）
                TtsCard {
                    Text(
                        text = "开启「按朗读改写回复」后，助手会改用适合朗读的口语短句书写回复：" +
                            "代码、表格与链接先说明用途再放到末尾，分点用口语顺序词连成段落。" +
                            "关闭后立即恢复普通写法：列表、表格、代码块都可以正常使用；" +
                            "关掉之后再发消息就不会再收到任何朗读相关的书写要求。",
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                    )
                    Text(
                        text = "正在朗读时，双击正文中的某一段，朗读将跳转到该段播放。",
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                    )
                    Text(
                        text = "在线朗读使用微软 Edge 的非官方端点，可能随时失效；" +
                            "失败时自动改用手机内置引擎。语音内容会发送到该端点。",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

/** 分组卡片：16dp 圆角，底色 surface，不描边；Column 不带内距，行自己带左右 16dp。 */
@Composable
private fun TtsCard(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
    ) {
        Column(modifier = Modifier) {
            content()
        }
    }
}

/** 卡片内通栏分割线。 */
@Composable
private fun TtsDivider() {
    HorizontalDivider(
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
    )
}

/**
 * 引擎分段控件：两段等宽，选中段墨底反白。
 *
 * 取向与模型页的页签行一致（4% 轨道、10dp 外圆角、8dp 内段圆角、13sp）；
 * 这是卡片里的独立控件，圆角跟自身走，不用通栏波纹。
 */
@Composable
private fun EngineSwitchRow(engine: String, onSelect: (String) -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val options = listOf(TtsPrefs.ENGINE_EDGE, TtsPrefs.ENGINE_SYSTEM)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .background(onSurface.copy(alpha = 0.04f), RoundedCornerShape(10.dp))
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        options.forEach { option ->
            val active = option == engine
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (active) onSurface else Color.Transparent)
                    .saltRowClickable(RoundedCornerShape(8.dp)) { onSelect(option) }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = TtsPrefs.engineLabel(option),
                    fontSize = 13.sp,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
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
 * 音色折叠窗口：折叠条显示当前音色，展开区列出其余可选音色。
 *
 * 当前音色不在展开区重复出现：它已经在折叠条上。
 * 再列一项只会让人以为要重新选一次。
 * 展开与收起沿用全站统一的弹簧手感；条目行与卡片内其他行同级，不再套一层卡片。
 *
 * 折叠条与展开区必须由同一个 Column 自上而下排布：AnimatedVisibility 的测量策略把
 * 同级子节点都放在原点，两者平铺时会互相重叠。放进 Column 后展开区在折叠条下方推挤，
 * 高度连续变化，不覆盖折叠条。
 */
@Composable
private fun VoicePicker(
    currentLabel: String,
    options: List<TtsVoice>,
    expanded: Boolean,
    onToggle: () -> Unit,
    onPick: (TtsVoice) -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    // 只剩一项可选时窗口没有可展开的内容：照常显示当前音色，但不给箭头与点击
    val foldable = options.isNotEmpty()
    Column(modifier = Modifier.fillMaxWidth()) {
        // 当前音色与展开列表共用同一条竖直中轴：列表行按整行居中，
        // 折叠条若把标签放在「音色」与箭头之间，中轴会整体左移，两者看齐时错位。
        // 因此标签单独占一层、按整行居中，左右留对称内距避开两侧文字与箭头。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (foldable) Modifier.saltCardRow { onToggle() } else Modifier)
                .height(VoiceBarHeight)
                .padding(horizontal = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "音色", fontSize = 15.sp, color = onSurface)
                Spacer(Modifier.weight(1f))
                if (foldable) {
                    // 折叠时朝右、展开时朝下：与工具卡、抽屉的折叠入口同属一种箭头
                    Chevron(
                        expanded = expanded,
                        size = ChevronSize.SMALL,
                        kind = ChevronKind.RIGHT_DOWN,
                        tint = onSurface.copy(alpha = 0.35f)
                    )
                }
            }
            Text(
                text = currentLabel,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 56.dp),
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // 当前音色居中：它是这一行的主角，靠右会被读成「副值」
                textAlign = TextAlign.Center,
                color = onSurface.copy(alpha = 0.55f)
            )
        }
        AnimatedVisibility(
            visible = foldable && expanded,
            enter = expandVertically(Motion.spring()) + fadeIn(Motion.fadeIn()),
            exit = shrinkVertically(Motion.spring()) + fadeOut(Motion.fadeOut())
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                TtsDivider()
                options.forEach { voice ->
                    VoiceRow(label = voiceLabel(voice)) { onPick(voice) }
                }
            }
        }
    }
}

/**
 * 音色行：只显示名称，不带勾选标记。
 *
 * 展开区里不会出现当前音色，也就没有选中态；选中即收起，勾选标记没有出现的机会。
 */
@Composable
private fun VoiceRow(label: String, onClick: () -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .saltCardRow { onClick() }
            .height(VoiceRowHeight)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            modifier = Modifier.fillMaxWidth(),
            fontSize = 15.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // 与折叠条同一取中口径：展开后的音色也居中，换选时视线不左右跳
            textAlign = TextAlign.Center,
            color = onSurface.copy(alpha = 0.75f)
        )
    }
}

/** 语速行：左标题、右倍率，下方一条滑杆；拖动即保存，取值范围与步长取自 [TtsPrefs]。 */
@Composable
private fun RateRow(rate: Float, onChange: (Float) -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "语速",
                modifier = Modifier.weight(1f),
                fontSize = 15.sp,
                color = onSurface
            )
            Text(
                text = rateText(rate),
                fontSize = 12.sp,
                color = onSurface.copy(alpha = 0.45f)
            )
        }
        // 深浅各一套透明度，取自上下文配置页的滑杆；浅色下整体压暗一档
        val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        Slider(
            value = rate,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().height(28.dp),
            valueRange = TtsPrefs.RATE_MIN..TtsPrefs.RATE_MAX,
            // 0.5–3.0 每 0.1 一档共 26 个落点，中间的档位数为 24
            steps = 14,
            colors = SliderDefaults.colors(
                thumbColor = onSurface.copy(alpha = if (isDark) 0.90f else 0.68f),
                activeTrackColor = onSurface.copy(alpha = if (isDark) 0.45f else 0.40f),
                inactiveTrackColor = onSurface.copy(alpha = 0.14f)
            )
        )
    }
}

/**
 * 卡片内的一行动作行：标题在左，可选状态文案在右。
 *
 * 不用强调色：本页的动作都只影响试听与列表，不是主流程按钮，染色会与「选中」抢注意。
 */
@Composable
private fun TtsActionRow(
    title: String,
    detail: String?,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .saltCardRow(enabled = enabled) { onClick() }
            .height(48.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            fontSize = 15.sp,
            maxLines = 1,
            color = onSurface.copy(alpha = if (enabled) 1f else 0.4f)
        )
        if (detail != null) {
            Text(
                text = detail,
                modifier = Modifier.widthIn(max = 180.dp),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = Palette.Neutral
            )
        }
    }
}

/**
 * 界面可选的音色。
 *
 * 在线引擎只列普通话：方言两项不列，港台粤语与其余外语一并排除。
 * 另补两项台湾普通话音色。系统引擎由本机语音数据决定，凡中文语种一律列出。
 */
private fun chineseVoices(voices: List<TtsVoice>, isSystem: Boolean): List<TtsVoice> =
    if (isSystem) {
        voices.filter { it.locale.startsWith("zh", ignoreCase = true) }
    } else {
        voices.filter { voice ->
            voice.id !in DialectVoiceIds &&
                (voice.locale.startsWith("zh-CN", ignoreCase = true) ||
                    voice.id in ExtraChineseVoiceIds)
        }
    }

/** 音色行的展示名：在线用解析时定下的固定名，内置按语种改成读得懂的中文名。 */
private fun voiceLabel(voice: TtsVoice): String =
    if (voice.engine == TtsEngineKind.SYSTEM) {
        systemVoiceName(voice.locale, voice.label)
    } else {
        voice.label
    }

/**
 * 折叠条上的当前音色：优先取列表里的同一项，取不到时按 id 兜底。
 *
 * 兜底不能省：旧版本可能存过已下线的音色，列表也会因断网为空，
 * 此时仍要让人看到「现在用的是谁」。
 */
private fun currentVoiceLabel(
    voices: List<TtsVoice>,
    selectedId: String,
    isSystem: Boolean
): String {
    voices.firstOrNull { it.id == selectedId }?.let { return voiceLabel(it) }
    // 存档音色已不在清单里（旧版选过方言项、系统引擎换过 id 口径）：
    // 按实际会用的音色显示，避免折叠条上出现裸 id。
    if (isSystem) {
        voices.firstOrNull()?.let { return voiceLabel(it) }
    } else {
        voices.firstOrNull { it.id == TtsPrefs.DEFAULT_EDGE_VOICE }?.let { return voiceLabel(it) }
    }
    return when {
        selectedId.isBlank() && isSystem -> "系统默认"
        selectedId.isBlank() -> "默认音色"
        else -> displayName(selectedId, "")
    }
}

/** 语速的展示形式：固定一位小数，如「1.2×」。 */
private fun rateText(rate: Float): String {
    val tenths = (rate * 10f).roundToInt()
    return (tenths / 10).toString() + "." + (tenths % 10) + "×"
}
