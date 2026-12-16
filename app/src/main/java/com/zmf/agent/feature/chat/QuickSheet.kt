package com.zmf.agent.feature.chat
import com.zmf.agent.core.llm.ApiDefaults

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.core.model.EffortLabels
import com.zmf.agent.core.model.SessionPreference
import com.zmf.agent.uikit.common.saltCardRow
import com.zmf.agent.uikit.theme.Palette
import com.zmf.agent.infra.llm.ProviderCatalog

/*
 * 模型 / 推理等级的二级窗：点击一级窗中的某一行，即在同张卡片内展开可选项。
 *
 * 为什么不做成「跳设置页」：修改模型需离开对话、进入设置、返回并再次确认，共四步。
 * 为什么不做成「再叠一张浮窗」：一级窗已贴在输入框上方，再叠一张会进一步压缩键盘与输入区，
 * 且两张卡片的圆角、阴影、停靠方式需各自对齐，任一处偏差均会破坏整体观感。
 * 就地替换内容最简单：卡片、宽度、阴影、动画均沿用同一套，仅内部替换一页。
 *
 * 二级窗中选择后即生效并收起；点击标题行的「‹」退回一级，不关闭面板。
 */

/** 二级窗里的一个服务商：只列用户已配置的模型，不再回退内置模板。 */
data class QuickProvider(val id: String, val name: String, val models: List<String>)

/**
 * 模型 / 推理等级二级窗的全部数据与回调。
 *
 * 打包为一个对象而不是七个参数：这两页所需数据相互关联（当前选中项及选中后的行为），
 * 拆分为七个参数会使 Composer 的签名过长，且每次新增一项需修改三层。
 */
data class QuickSheetState(
    val providers: List<QuickProvider> = emptyList(),
    val currentProviderId: String = "",
    val currentModelId: String = "",
    val effort: String = ProviderCatalog.DEFAULT_EFFORT,
    val thinkingEnabled: Boolean = true,
    /** 当前模型是否公布思考档位；false 时一级窗不显示「推理等级」行（对齐 DSH）。 */
    val hasThinkingLevels: Boolean = false,
    val onPickModel: (providerId: String, modelId: String) -> Unit = { _, _ -> },
    val onPickEffort: (effortKey: String) -> Unit = {}
)

/** 二级窗当前停在哪一层。 */
internal enum class QuickSheetPage { ROOT, MODEL, EFFORT }

/**
 * 「关」不是接口取值（不在 [ProviderCatalog.VALID_EFFORTS] 里），只作界面上的一个选项。
 *
 * 常量唯一权威定义在 [SessionPreference.EFFORT_OFF]，本包直接引用，不再另立别名。
 */

/** 模型显示名：内置两项使用模板中的中文别名，其余（自定义 provider）直接显示 id。 */
internal fun modelDisplayName(modelId: String): String =
    ApiDefaults.MODELS.firstOrNull { it.first == modelId }?.second ?: modelId

/** 强度显示名：统一用英文标签（Off / Low / High / Max），接口取值只在数据层出现。 */
internal fun effortDisplayName(effort: String): String = EffortLabels.label(effort)

/** 二级窗中的一行：左侧名称、右侧勾选。选中仅显示勾选，不绘制背景块，与设置页的选择行保持一致。 */
@Composable
internal fun QuickOptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // 固定 42dp：单行选择行的高度不随字号变化
            .height(42.dp)
            .saltCardRow { onClick() }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = onSurface
        )
        if (selected) {
            Text(text = "✓", fontSize = 14.sp, color = onSurface)
        }
    }
}

/**
 * 模型页：按服务商分组，每组下面列它的模型。
 *
 * 模型列表为空的服务商整组不显示：过去会回退到内置 DeepSeek 的模型 id，
 * 那些模型在别家 provider 的端点上不可用，选过去只会发出失败请求。
 * 搜索框只在全部模型行超过 4 条时出现，与 DSH 的阈值一致。
 */
@Composable
internal fun QuickModelPage(
    state: QuickSheetState,
    onPick: (providerId: String, modelId: String) -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    var query by remember { mutableStateOf("") }
    val searchable = state.providers.sumOf { it.models.size } > 4
    // 二级窗仅列功能行：顶部不含「‹ 模型」等层级标题与返回键（仅保留功能按钮）
    Column(modifier = Modifier.fillMaxWidth()) {
        if (searchable) {
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(onSurface.copy(alpha = 0.06f))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                textStyle = TextStyle(fontSize = 13.sp, color = onSurface),
                singleLine = true,
                decorationBox = { inner ->
                    if (query.isBlank()) {
                        Text(
                            text = "搜索模型",
                            fontSize = 13.sp,
                            color = onSurface.copy(alpha = 0.35f)
                        )
                    }
                    inner()
                }
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // 列表可能较长（十几个自定义服务商），限高后内部纵向滚动，避免将输入框推出屏幕
                .heightIn(max = 300.dp)
                .verticalScroll(rememberScrollState())
        ) {
            for (provider in state.providers) {
                val models = provider.models.filter { model ->
                    query.isBlank() || model.contains(query, ignoreCase = true) ||
                        modelDisplayName(model).contains(query, ignoreCase = true)
                }
                if (models.isEmpty()) continue
                Text(
                    text = provider.name,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 2.dp),
                    fontSize = 11.sp,
                    color = Palette.Neutral
                )
                for (model in models) {
                    QuickOptionRow(
                        label = modelDisplayName(model),
                        selected = provider.id == state.currentProviderId && model == state.currentModelId
                    ) { onPick(provider.id, model) }
                }
            }
        }
    }
}

/** 强度页：「关」排在最前，其后为接口支持的 low / high / max。 */
@Composable
internal fun QuickEffortPage(state: QuickSheetState, onPick: (String) -> Unit) {
    val current = if (state.thinkingEnabled) state.effort else SessionPreference.EFFORT_OFF
    Column(modifier = Modifier.fillMaxWidth()) {
        for (key in listOf(SessionPreference.EFFORT_OFF) + ProviderCatalog.VALID_EFFORTS) {
            QuickOptionRow(label = effortDisplayName(key), selected = key == current) { onPick(key) }
        }
    }
}
