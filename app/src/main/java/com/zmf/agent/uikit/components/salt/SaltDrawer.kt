package com.zmf.agent.uikit.components.salt

import androidx.compose.animation.core.animate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.zmf.agent.uikit.gesture.LocalSwipeBack
import com.zmf.agent.uikit.gesture.SwipeBackTrack
import com.zmf.agent.uikit.gesture.SwipeBinder
import com.zmf.agent.uikit.gesture.SwipeSpec
import com.zmf.agent.uikit.gesture.SwipeTuning
import com.zmf.agent.uikit.gesture.XOwner
import com.zmf.agent.uikit.gesture.swipeArbiter
import com.zmf.agent.uikit.theme.Motion
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/*
 * progress 只有三个写入方，依靠「谁在何时可写」互斥，不得新增第四个：
 *
 * 1. 手指：横向仲裁器判定本段横滑归本层后，逐帧交来的位移（见 uikit/gesture/HorizontalSwipe.kt）；
 * 2. 手指在关闭态进入左滑返回通道：向左不修改 progress（面板不得被推出画面），只写左滑返回
 *    的位移通道；通道内（本段 travel<0）的向右回拖同样写该通道（把行程与位移往回减），
 *    松手越过行程阈值时回调一次 onSwipeLeft；
 * 3. 弹簧：SettleSlot 中唯一的 animate 协程，只能由 requestSettle 启动；启动前先取消上一个，
 *    并通过 epoch 丢弃被取消协程可能已排入下一帧的写入。
 *
 * 规则：任何事件都不得自行 scope.launch 一段 animate。要么直接写 progress（跟手），
 * 要么调用 requestSettle（松手或 open 变化）。多条路径各自启动弹簧会导致同一 progress 被并发写入。
 * 手指按下时先 cancelSettle 将 progress 交还手指；抬手时若本次按下并未拖拽，则恢复弹簧，
 * 既避免「弹簧与手指同时写入」，也不会因点击空白而使正在开关的抽屉停在中间。
 *
 * 左滑返回是**另一条正交的位移通道**（[SwipeBackTrack]，经 [LocalSwipeBack] 交给页面层）：
 * 它只在 progress 恒为 0 的页面上可达，不与上面三个写入方并存，故不违反「progress 只有一个
 * 手指 + 一个弹簧」的约束。它的写入方同样只有两个：手指（关闭态向左的位移）与
 * 一个归位弹簧（未越过行程阈值而松手时）。越过阈值则提交，页面由自身的退场动画接着走完，
 * 本通道不再写；累计值不归零，新挂载的跟手层以挂载时的值为零点（见 SaltSwipeBack.kt）。
 *
 * 横纵判定**不在本文件**：判定、阈值与「纵向滚动/越界期间横滑照常响应」的机制全部收在
 * uikit/gesture 的单一仲裁器里。本文件只提供落点（谁写 progress、方向许可、左滑回调、
 * 内容区横向占有声明）。新增页面只需给同一个 Modifier 换参数，不得另写一套 pointerInput。
 */

/** 吸附协程的唯一槽位；细节见文件顶部的互斥说明。 */
private class SettleSlot {
    var job: Job? = null
    var target = 0f

    // 旧协程被取消时可能已排入下一帧的写入，通过代次予以拦截
    var epoch = 0

    // 按下瞬间的进度与弹簧状态：用于「本次只是点击」时把让位的弹簧恢复原位
    var pressStart = 0f
    var pressWasSettling = false
}

/** 关闭态左滑的累计位移与「本次手势已触发」标记；使用普通类而非 State，避免每帧触发重组。 */
private class LeftSwipeState {
    var travel = 0f
    var fired = false

    fun reset() {
        travel = 0f
        fired = false
    }
}

/**
 * 左滑返回位移的归位弹簧槽位，与 [SettleSlot] 同理独占一个协程：
 * 目标恒为本次手势按下时的位移绝对值（不是 0，见 [SwipeBackTrack] 的零点说明）。
 */
private class BackSlot {
    var job: Job? = null
    var epoch = 0
    var pressStart = 0f
}

/**
 * Salt 风格侧边栏：并非「浮在页面上的卡片」，而是页面整体右移、抽屉从左侧同步滑入，两块连体平移。
 *
 * - 关闭时向右拖可拉开，打开时向左拖可收起；横纵仲裁与阈值见 uikit/gesture 的仲裁器；
 * - 松手后按位置或速度吸附，使用统一弹簧，而非线性补间；
 * - 页面层 translationX = panelWidth * progress，抽屉 translationX = -panelWidth * (1 - progress)，
 *   两者拼缝位置同为 panelWidth * progress，无外边距、圆角、阴影与遮罩。
 *
 * [openEnabled] 只表达「本页允许通过横滑把抽屉拉开」，不兼职「有没有横滑」：
 * 计划、预览、浏览三页不允许拉开抽屉，但它们的左滑返回仍走同一个仲裁器。
 *
 * [xOwner] 由宿主按当前页面声明内容区的横向占有情况（见 [XOwner]）。抽屉已展开时一律按
 * [XOwner.FREE] 处理：此时横滑的唯一语义是关闭，内容区的 pager 不应再翻页。
 *
 * [onSwipeLeft] 服务于「左滑返回」：抽屉关闭状态下向左拖动，页面跟随手指同向位移，松手时越过
 * 行程阈值（或快速甩向左）才回调一次，未越过则弹回原位——拖动期间不回调，页面不会在手指还按着
 * 时消失。回调的同时把「本次退场由手势完成」记在 [SwipeBackTrack.exitedByGesture] 上，页面层
 * 据此选退场方向（按钮 / 返回键的退场不经过这里，保持原方向）。内容区自行消费的横滑（代码块、
 * 计划条、图片横向滚动、pager 翻页）由横向行登记占位，仲裁器看到登记即不跟进，不会误触返回。
 */
@Composable
fun SaltDrawer(
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
    panelWidth: Dp = 304.dp,
    openEnabled: Boolean = true,
    onSwipeLeft: (() -> Unit)? = null,
    xOwner: () -> XOwner = { XOwner.AUTO },
    panel: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    val panelPx = with(LocalDensity.current) { panelWidth.toPx() }
    var progress by remember { mutableFloatStateOf(if (open) 1f else 0f) }
    // 关闭状态下的点按层仅在越过阈值时增删；经 derivedStateOf 收敛，避免跟手拖动期间逐帧重组
    val scrimVisible by remember { derivedStateOf { progress > 0.02f } }

    val settleSlot = remember { SettleSlot() }
    val swipe = remember { LeftSwipeState() }
    val back = remember { SwipeBackTrack() }
    val backSlot = remember { BackSlot() }
    val binder = remember { SwipeBinder() }

    // 上层每次重组都会提供新的 lambda；经 rememberUpdatedState 保存后，长生命周期对象
    // 始终获取当前实例，无需因 lambda 身份变化重建
    val currentOnOpenChange by rememberUpdatedState(onOpenChange)
    val currentOnSwipeLeft by rememberUpdatedState(onSwipeLeft)
    val currentOpen by rememberUpdatedState(open)
    val currentOpenEnabled by rememberUpdatedState(openEnabled)
    val currentXOwner by rememberUpdatedState(xOwner)

    // 将 progress 交还手指：手指按下或请求新目标时调用
    fun cancelSettle() {
        settleSlot.job?.cancel()
        settleSlot.job = null
        settleSlot.epoch++
    }

    // 弹簧的唯一入口。同一目标正在吸附时直接复用：松手路径与 LaunchedEffect(open) 会先后
    // 各请求一次相同 target；若每次均取消后重启，弹簧速度会被清零、轨迹重新起步，
    // 产生可见顿挫。
    fun requestSettle(target: Float) {
        val running = settleSlot.job?.isActive == true
        if (running) {
            if (settleSlot.target == target) return
            settleSlot.job?.cancel()
        } else if (abs(progress - target) < 0.001f) {
            // 已贴边时无需执行弹簧动画（每次翻页额外播放一帧并无意义）
            progress = target
            return
        }
        settleSlot.target = target
        val epoch = ++settleSlot.epoch
        settleSlot.job = scope.launch {
            animate(progress, target, animationSpec = Motion.spring()) { value, _ ->
                if (epoch == settleSlot.epoch) {
                    progress = value
                }
            }
            if (epoch == settleSlot.epoch) {
                progress = target
                settleSlot.job = null
            }
        }
    }

    // 松手与翻页结束的唯一出口：状态交由 onOpenChange 驱动 LaunchedEffect(open) 收口，
    // 同时请求一次吸附，覆盖「状态未变化、LaunchedEffect 不会重跑」的情况（关闭状态下拉到一半又松回，
    // open 始终为 false）。相同目标的重复请求由 requestSettle 去重，不会二次驱动。
    fun releaseTo(target: Float) {
        currentOnOpenChange(target == 1f)
        requestSettle(target)
    }

    // 松手吸附的唯一判据：速度越过 FLING_VELOCITY 直达端点，否则按位置吸附
    fun settleTarget(velocity: Float): Float = when {
        velocity > SwipeTuning.FLING_VELOCITY -> 1f
        velocity < -SwipeTuning.FLING_VELOCITY -> 0f
        progress > SwipeTuning.SETTLE_THRESHOLD -> 1f
        else -> 0f
    }

    // 关闭态向左即「左滑返回」：页面跟着手指同向移动，松手时越过行程阈值才提交。
    // 标记保证同一段手势只回调一次——提交路径与松手路径只隔几帧，重复回调会返回两次页面。
    // 提交的同时记下触发源（手势）：页面层的退场方向据此选同向（见 SaltSwipeBack.kt 与
    // ChatPageLayers.PageSlide）。没有返回落点时不置位——不给一个正在退场的页面中途改方向。
    fun fireLeftSwipe() {
        if (swipe.fired) return
        val exit = currentOnSwipeLeft ?: return
        swipe.fired = true
        back.exitedByGesture = true
        exit()
    }

    // 归位弹簧让位：手指按下时调用，位移交还手指（与 cancelSettle 同理，只是另一条通道）
    fun cancelBackSettle() {
        backSlot.job?.cancel()
        backSlot.job = null
        backSlot.epoch++
    }

    // 未越过行程阈值松手：页面按同一根弹簧回到按下时的位置。目标不是 0——累计位移从不归零，
    // 归零会把上一页离场时手指走过的那段位移一并抹掉（见 SaltSwipeBack.kt 的零点说明）。
    fun requestBackReset() {
        val target = backSlot.pressStart
        if (abs(back.offset.floatValue - target) < 0.5f) {
            back.offset.floatValue = target
            return
        }
        val epoch = ++backSlot.epoch
        backSlot.job = scope.launch {
            animate(back.offset.floatValue, target, animationSpec = Motion.spring()) { value, _ ->
                if (epoch == backSlot.epoch) back.offset.floatValue = value
            }
            if (epoch == backSlot.epoch) {
                back.offset.floatValue = target
                backSlot.job = null
            }
        }
    }

    // 关闭态向左的唯一写法：页面与手指 1:1 同向移动，并累计向左行程供松手判定。
    // 没有返回落点的页面（onSwipeLeft 为 null）原地不动并返回 false，本层不认领这段横滑。
    fun pullBack(deltaPx: Float): Boolean {
        if (currentOnSwipeLeft == null) return false
        val next = swipe.travel + deltaPx
        if (deltaPx > 0f && next >= 0f) {
            // 回拖越过本段手势的起点：贴在起点不再往右写（与 progress 贴 0 的语义一致）。
            // 只补回剩余行程，保持「offset − travel 不变」的本段不变量，多余位移直接丢弃，
            // 不会把回拖的尾巴又解释成「拉开抽屉」。
            back.offset.floatValue += -swipe.travel
            swipe.travel = 0f
            return true
        }
        swipe.travel = next
        back.offset.floatValue += deltaPx
        return true
    }

    // 跟手阶段写入 progress 的唯一入口，返回该位移是否实际推动了抽屉：已贴至 0 仍继续向左时
    // 转由左滑返回的位移通道承接，progress 不变。
    //
    // 通道在 progress==0 时**双向**开放（B6 修复）：向左进入左滑返回；已在通道里（本段
    // travel<0）时向右的回拖同样走该通道，把行程与页面位移往回减——否则回拖会落到 else
    // 分支被按「开抽屉」解释（openEnabled=false 的页面则被原地拒绝），行程只增不减，
    // 松手按累计行程判必然提交，左滑返回因此不可取消。向右且 travel==0（本段没进过通道）
    // 时仍走 else 分支：开抽屉的语义不变。
    fun pullBy(deltaPx: Float): Boolean {
        if (progress <= 0f && (deltaPx < 0f || swipe.travel < 0f)) return pullBack(deltaPx)
        val next = (progress + deltaPx / panelPx).coerceIn(0f, 1f)
        if (next == progress) return false
        progress = next
        return true
    }

    LaunchedEffect(open) {
        // 手指路径仅修改 open，实际吸附统一在此处收口
        requestSettle(if (open) 1f else 0f)
        // 合上后左滑需可再次使用
        if (!open) swipe.reset()
    }

    // 每次组合把最新落点交给仲裁器；仲裁器只读 binder.spec，不会因 lambda 重建而重建手势检测
    binder.bind(
        SwipeSpec(
            // 方向许可（物理上能不能用这段位移），与「怎么写位移」分开：
            // - 向右：只有允许开抽屉的页面才归本层；不允许开抽屉时向右位移原样留在内容区
            //   （网页横滚、pager 在自己能滚的方向上翻页都由内容区收）；
            // - 向左：只有「已拉开过（要收回）」或「本页有左滑返回」才归本层；其余（例如包管理
            //   首页左滑翻页）不归本层——否则这段横滑会被扣住，pager 既不跟手也不吸附。
            canTake = { dx ->
                if (dx > 0f) {
                    // 「已越过阈值后的回拖」（本段已进入左滑返回通道，travel<0）也归本层：
                    // 否则方向翻向右的瞬间 canTake 变假，仲裁器退回待定，回拖的抵消就断了。
                    currentOpenEnabled || swipe.travel < 0f
                } else {
                    progress > 0f || currentOnSwipeLeft != null
                }
            },
            // 落点：方向许可已由 canTake 判过，这里按当前进度写入；已贴边原地不动。
            // 双保险只挡「不在左滑返回通道里」的向右位移（travel>=0）：通道内的回拖必须
            // 放行进 pullBy，否则 openEnabled=false 的页面行程只增不减，回拖不可取消。
            pull = { dx ->
                if (dx > 0f && !currentOpenEnabled && swipe.travel >= 0f) {
                    // 本页只能左滑返回，不能拉开抽屉
                    false
                } else {
                    pullBy(dx)
                }
            },
            // 抽屉已展开时横滑的唯一语义是关闭：内容区（pager）不得继续翻页
            xOwner = { if (progress > 0f) XOwner.FREE else currentXOwner() },
            onDown = {
                settleSlot.pressStart = progress
                settleSlot.pressWasSettling = settleSlot.job?.isActive == true
                if (settleSlot.pressWasSettling) cancelSettle()
                // 左滑返回的归位弹簧同样让位；让位时不重记零点，否则半路归位再抬手会停在中间
                if (backSlot.job?.isActive != true) backSlot.pressStart = back.offset.floatValue
                cancelBackSettle()
                swipe.reset()
                // 新手势开始即回到默认口径：按钮 / 返回键的退场保持原方向，只有本段真的
                // 左滑提交才在 fireLeftSwipe 里改成「手势完成」（见 SaltSwipeBack.kt 的触发源说明）
                back.exitedByGesture = false
            },
            onRelease = { velocity ->
                // 关闭态向左的收口只看**最终**行程与速度（B6 修复后回拖会把行程往回减）：
                // 越过行程阈值或快速甩向左才提交返回，否则页面弹回原位。
                // 提交后由页面自身的退场动画接着走完，本通道不再写（累计值留给下一页做零点）
                if (swipe.travel < 0f) {
                    val commit = -swipe.travel >= SwipeTuning.LEFT_SWIPE_TRAVEL_RATIO * panelPx ||
                        velocity < -SwipeTuning.FLING_VELOCITY
                    if (commit) fireLeftSwipe() else requestBackReset()
                } else {
                    // 上一次归位被按下打断后没有走完：补一次，页面不能停在中间
                    if (abs(back.offset.floatValue - backSlot.pressStart) > 0.5f) requestBackReset()
                    // 本页不允许开抽屉时，向右的甩动不得把抽屉打开：progress 恒为 0，不吸附即可
                    if (currentOpenEnabled || velocity <= 0f) releaseTo(settleTarget(velocity))
                }
            },
            onIdle = {
                if (settleSlot.pressWasSettling &&
                    abs(progress - settleSlot.pressStart) < SwipeTuning.TAP_PROGRESS_SLOP
                ) {
                    requestSettle(if (currentOpen) 1f else 0f)
                }
                // 只点击、未拖动：被打断的归位弹簧接着走完
                if (abs(back.offset.floatValue - backSlot.pressStart) > 0.5f) requestBackReset()
            }
        )
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .swipeArbiter(binder)
    ) {
        // 页面层整体右移，抽屉同步从左侧补入等宽区域，两者拼缝均位于 panelPx * progress
        CompositionLocalProvider(LocalSwipeBack provides back) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { translationX = panelPx * progress }
            ) {
                content()
            }
        }

        // 面板：跟手位移，铺设至画面左侧之外；位移仅修改图层，不参与重排
        Box(
            modifier = Modifier
                .graphicsLayer { translationX = -panelPx * (1f - progress) }
                .width(panelWidth)
                .fillMaxHeight()
        ) {
            Surface(
                color = MaterialTheme.colorScheme.background,
                modifier = Modifier.fillMaxSize()
            ) {
                panel()
            }
        }

        // 打开时点击右侧空白区域收起（不做压黑，仅设置点击区域）
        if (scrimVisible) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = panelWidth)
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) { currentOnOpenChange(false) }
            )
        }
    }
}
