package com.zmf.agent.uikit.components.salt

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import com.zmf.agent.uikit.gesture.LocalSwipeArbiter
import com.zmf.agent.uikit.gesture.SwipeBinder
import com.zmf.agent.uikit.gesture.SwipeSpec
import com.zmf.agent.uikit.gesture.SwipeTuning
import com.zmf.agent.uikit.gesture.XOwner
import com.zmf.agent.uikit.gesture.swipeArbiter
import kotlin.math.abs

/*
 * 全窗口页（如轨迹页）使用的「连体平移」容器：交互手感、松手判据，以及「手指、状态、弹簧
 * 三个写入方依靠时序相互让位」的规则均沿用 SaltDrawer（见该处文件头，此处不再重复）。
 * 区别在于不展开抽屉，改为整窗换页：内容层左移一个屏宽，面板从右侧等宽补入，接缝同样位于
 * width * progress；无遮罩、无圆角、无阴影、无外边距，两块属于同一平面。
 *
 * 横纵判定同样不在本文件：全应用唯一一台仲裁器挂在抽屉根节点（SaltDrawer），本页把落点
 * 经 [com.zmf.agent.uikit.gesture.LocalSwipeArbiter] 上交、由同一台状态机判定（D4 合并仲裁）。
 * 因此「纵向滚动 / 越界期间左滑返回」与抽屉右滑走的是同一段代码、同一张阈值表；
 * 「按下不在本页子树内则本页不参与」由 downInside 命中标记保持。
 *
 * 本文件独有的两项约束：
 * - 状态仅「请求目标」、不直接写位移。若由状态直接写入，状态、手指与弹簧三方会同时修改同一值，
 *   导致跟手过程中被状态打断；
 * - 手指按下时先调用 cancel（SettleController）将 progress 交还手指；抬手时若本次按下并未拖拽，则按当前状态
 *   让弹簧补回：既避免「弹簧与手指同时写入」，也不会因点击空白而使正在切换的页面停在中间。
 *
 * 仅在「方向被允许」时跟随的原因：
 * - 关闭态仅接受向左：向右的位移原地不动，交由外层抽屉拉开；
 * - 打开态仅接受向右：向左已无更多内容可推，跟随无收益，且会阻碍面板内部的横向操作。
 *
 * 这两条由 `SwipeSpec.canTake` 在**认领之前**判定，而不只在 `pull` 里返回 false：
 * 方向不归本层的位移若不认领，外层抽屉才收得到；只让 pull 返回 false 的实现仍会 engaged 并扣住 x。
 */

/**
 * 占满整窗、与正文连体平移的一页。
 *
 * - 关闭：内容层不动，面板整块在屏幕右侧之外；
 * - 打开：内容层整体左移一个屏宽（translationX = -width * progress），面板从右往左补进来
 *   （translationX = width * (1 - progress)），两者拼缝同为 x = width * progress；
 * - 关闭态只有向左拖能拉开，打开态只有向右拖能收起，松手按速度 / 位置吸附到 0 或 1；
 * - 无遮罩、无圆角、无阴影、无外边距：与抽屉一致为连体结构，不作为浮在页面上的卡片。
 *
 * gestureEnabled = false 时本页不参与横滑：落点不上交、命中标记也不挂（宿主仲裁器看不到
 * 本页）；面板内部存在横向滑动操作（横向列表、图片浏览）或本页不在最前时，由父会话关闭
 * 该选项，开关改由状态驱动，手感仍使用同一弹簧。
 */
@Composable
fun SaltFullPane(
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
    gestureEnabled: Boolean = true,
    panel: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    var progress by remember { mutableFloatStateOf(if (open) 1f else 0f) }

    // 弹簧写入器（D5：与抽屉共用 SettleController，槽位与时序规则全库一份）
    val settle = remember { SettleController(scope, { progress }, { progress = it }) }
    val binder = remember { SwipeBinder() }

    // 上层每次重组都会提供新的 lambda；经 rememberUpdatedState 保存后，长生命周期对象
    // 始终获取当前实例，无需因 lambda 身份变化重建
    val currentOnOpenChange by rememberUpdatedState(onOpenChange)
    val currentOpen by rememberUpdatedState(open)

    // 松手唯一出口（与 SaltDrawer 一致）：状态交由 onOpenChange，同时请求一次吸附，
    // 覆盖「状态未变化、LaunchedEffect 不会重跑」的情况（关闭状态下拉到一半又松回，open 始终为 false）
    fun releaseTo(target: Float) {
        currentOnOpenChange(target == 1f)
        settle.requestSettle(target)
    }

    LaunchedEffect(open) {
        // 只请求目标，位移一律由弹簧跑，避免状态和手指并发写 progress
        settle.requestSettle(if (open) 1f else 0f)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        // 屏宽即行程；无法获取宽度时以 1px 兜底，避免除零使 progress 变为 NaN
        val widthPx = with(LocalDensity.current) { maxWidth.toPx() }.coerceAtLeast(1f)

        binder.bind(
            SwipeSpec(
                // 向左拖 dx < 0 → progress 增大，内容层随之左移，拼缝在 width * progress；
                // 已贴到某一侧边界时继续向外的位移原地不动（关闭态向右属于外层抽屉）
                pull = { dx ->
                    val allowed = !(progress <= 0f && dx > 0f) && !(progress >= 1f && dx < 0f)
                    if (allowed) {
                        val next = (progress - dx / widthPx).coerceIn(0f, 1f)
                        if (next != progress) {
                            progress = next
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                },
                // 方向许可（与 SaltDrawer 同一条判据）：本层物理上用不到的位移一步都不许跟、不许认领。
                // 关闭态向右的那段横滑归外层抽屉，打开态向左的那段归面板内的横向操作；
                // 此前没有这一项，右侧的抽屉手势也会让本层 engaged 并扣住 x（第四十批 §3.1 的残留），
                // 于是「会话主页右滑开抽屉」偶尔把主页推成轨迹页（用户点名 bug 之三）。
                canTake = { dx -> if (dx > 0f) progress > 0f else progress < 1f },
                xOwner = { XOwner.AUTO },
                onDown = { _ ->
                    settle.slot.pressStart = progress
                    settle.slot.pressWasSettling = settle.slot.job?.isActive == true
                    if (settle.slot.pressWasSettling) settle.cancel()
                },
                onRelease = { velocity ->
                    // 速度符号为屏幕方向（VelocityTracker 原值，px/s）：正 = 手指向右，负 = 手指向左。
                    // 与 pull 同一坐标口径：关闭态只接受向左 → 负速度直达 1（开）；
                    // 打开态只接受向右 → 正速度直达 0（合）。旧实现误用抽屉的「正 = 开」口径
                    // （抽屉向右拉出，面板向左推入，两者方向相反），快甩的吸附端点整体反相：
                    // 左甩判成合、右甩判成开，跟手段结束后整段弹回 / 误开。
                    val target = when {
                        velocity < -SwipeTuning.FLING_VELOCITY -> 1f
                        velocity > SwipeTuning.FLING_VELOCITY -> 0f
                        progress > SwipeTuning.SETTLE_THRESHOLD -> 1f
                        else -> 0f
                    }
                    releaseTo(target)
                },
                onIdle = {
                    if (settle.slot.pressWasSettling &&
                        abs(progress - settle.slot.pressStart) < SwipeTuning.TAP_PROGRESS_SLOP
                    ) {
                        settle.requestSettle(if (currentOpen) 1f else 0f)
                    }
                }
            )
        )

        // D4：本页不再自挂仲裁器。落点经 LocalSwipeArbiter 上交最外层（抽屉）的唯一仲裁器，
        // 由同一台状态机判定；内层优先与「按下不在本页子树内则本页不参与」的行为由
        // 候选枚举顺序 + downInside 命中标记保持（见 HorizontalSwipe.kt 文件头第 8 条）。
        // 无宿主（独立使用、外层没有仲裁器）时回退为自挂，行为与旧实现一致——挂载点
        // 在运行期每棵树仍然恰好一个。
        val registry = LocalSwipeArbiter.current
        DisposableEffect(registry, gestureEnabled) {
            if (registry != null && gestureEnabled) registry.attach(binder)
            onDispose { if (registry != null) registry.detach(binder) }
        }
        val arbiterModifier = when {
            // 有宿主仲裁器：无论本页是否参与手势，本层都不再自挂（未参与时不上交落点）
            registry != null -> Modifier
            gestureEnabled -> Modifier.swipeArbiter(binder)
            else -> Modifier
        }
        // 按下命中标记：只观察按下、不做任何判定与消费。仲裁器的 open（Initial 阶段、
        // 先于本观察者）清零，本观察者随后置位，仲裁器在 Main 阶段的判定即能看到。
        val downObserver = if (registry != null && gestureEnabled) {
            Modifier.pointerInput(binder) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    binder.downInside = true
                }
            }
        } else {
            Modifier
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(downObserver)
                .then(arbiterModifier)
        ) {
            // 正文层整体左移一个屏宽：位移只改图层，不参与重排
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { translationX = -widthPx * progress }
            ) {
                content()
            }

            // 面板从右侧补入等宽区域，位移等于尚未进入的部分；两块拼缝同为 width * progress
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { translationX = widthPx * (1f - progress) }
            ) {
                panel()
            }
        }
    }
}
