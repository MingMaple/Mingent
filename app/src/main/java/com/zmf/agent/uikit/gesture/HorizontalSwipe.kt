package com.zmf.agent.uikit.gesture

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.Velocity
import com.zmf.agent.uikit.scroll.RubberBandOverscrollFactory
import java.lang.ref.WeakReference
import kotlin.math.abs

/*
 * 横向手势仲裁：全应用唯一一处判定「这一帧的横向位移归谁」。
 *
 * 为什么必须收在一处，且不能按「先到先得」或「固定角度」写
 * ----------------------------------------------------------
 * 旧实现在抽屉与轨迹页各挂一条 Main 阶段 pointerInput，逐帧读 `change.isConsumed`：
 * 子节点（纵向列表、越界效果）一旦消费过一帧即 `break`，整段手势作废。而纵向滚动与
 * 越界回弹**每一帧都在消费**（Compose 的 `PointerInputChange.consume()` 不区分轴），
 * 于是「纵向一动，横向整段失效」——这正是用户所述「想左右滑却不响应」的根因。
 * 同处还把「累计位移 45°」当作一次性的归属裁决，先横后竖会先拉开抽屉，先竖后横则整段死掉。
 *
 * 本实现的七条结构性决定（改任一条都等于换路线，须重新取证）：
 * 1. **消费不是判据**。判决只读原始位移，读法必须是 `positionChangeIgnoreConsumed()`：
 *    foundation/ui 1.13 的 `positionChange()` 在 `isConsumed` 为真时返回 `Offset.Zero`
 *    （见 `PointerEventKt.positionChangeInternal` 字节码），用它等于又把纵向消费当成判决。
 * 2. **按轴认领，不按事件认领**。横向只取 `Offset(x, 0)`，纵向一行都不动；认领走
 *    `NestedScrollConnection.onPreScroll`（子节点应用该帧之前向外派发），不走 Main 阶段
 *    `consume()`——Main 自叶向根派发，父层在那里消费只影响更外层，拦不住子节点。
 * 3. **方向证据窗口化**。方向比只统计最近 `WINDOW_MS` 的位移：若用「本段累计」，
 *    纵向滚过一屏后 Σy 永久压住 Σx，纵向之后再横滑永远不会被承认，等于没修。
 * 4. **纵向不是归属**。没有「VERTICAL 态」：纵向只是「横向证据还不足」的默认情形，
 *    下一秒横向证据够硬就立刻改判，且因为纵向从未被本层消费，改判不损伤任何已发生的行为。
 *    状态只有 待定 → 横向 ⇄ 冻结。
 * 5. **认领横向不撤回已发生的纵向位移**（用户 2026-12-12 取样判决，推翻同日「就地停住」口径）。惯性中
 *    foundation 对新 DOWN 的天然处理已让页面停住（第三十九批 M2 实测 `moves_after_open=0`），
 *    本层无须再吃 y；越界回弹中参照物椒盐的内容继续回弹归零（M3 120/120），本层若持有反而
 *    违反同构。因此仲裁器只认领 x，y 全程放行：滚动、吸底、加载更早、越界与回弹全部归子节点。
 *    认领点的唯一动作是通知滚动层「从当前位移续跑回弹」（[SwipeBinder.onHorizontalClaimed]）：
 *    按下时被冻结在半途的越界位移由滚动层继续回弹到 0，抽屉照开、内容照常归零。
 *    时间差：认领判定在 Main 阶段（子节点已先行派发本帧），通知从下一帧生效——最多一帧
 *    ≈16ms 的延续，非跳变。
 *
 *    补充（第四十批 SaltUI 对照）：**不撤回已发生的纵向位移** 与 **不许第二个检测器起手** 是两件事。
 *    横向态下本层 consume 该 PointerInputChange（见 [swipeLoop]），纵向列表因此在同一段手势里
 *    不会因为那点 y 越过自己的 touchSlop 而另起拖拽；冻结/退回待定后不再 consume，用户改判
 *    纵向即由列表接手。判据取自 foundation `Modifier.draggable`（SaltUI `anchoredDraggable` 的底座）
 *    在锁定方向后 `change.consume()` 的做法。
 * 6. **只认手指拖动，且只在手指按住的这段时间内认领**。认领点在 `onPreScroll`，而
 *    foundation 的 `ScrollingLogic.performScroll` 对**任何来源**的滚动都先派发 preScroll
 *    （字节码：`dispatchPreScroll` 在方法最前，见 `Scrollable.kt` 反编译）。抬手后的
 *    fling 与 pager 的吸附动画走 `NestedScrollScope.scrollBy(delta, SideEffect)`，
 *    与手指拖动（`scrollByWithOverscroll(delta, UserInput)`）同一条派发路。因此：
 *    - `onPreScroll` 只吃 `UserInput`，程序化滚动（`SideEffect` / `Relocate`）一律放行；
 *    - `engaged` 在每段手势结束时（含被取消）清零，仲裁器只对「手指按住的这一段」负责。
 *    第四十批根因即此：`engaged` 跨手势存活 + 不看来源，pager 松手后的吸附位移被整段吞掉，
 *    画面停在抬手时的偏移，只有下一次按下（点标签）才恢复。
 * 7. **方向许可与位移写入分开**。`canTake` 回答「本层物理上是否可能用这个方向」，
 *    `pull` 只回答「怎么写位移」。方向不归本层的位移一步都不许跟、不许认领（例如抽屉关闭态
 *    继续向左、首页左滑翻页），否则 x 会被本层扣住，内容区既收不到也动不了。
 * 8. **一段手势只有一个落点，且全应用只有一台仲裁器（D4 合并仲裁，2026-12-13）**。
 *    抽屉根节点是唯一挂 [swipeArbiter] 的地方；整窗页（SaltFullPane）等内层容器把自己的
 *    落点经 [LocalSwipeArbiter] 上交（[SwipeArbiterRegistry]），不再自挂仲裁器——同一棵
 *    运行中的树上只有一个状态机、一份「本帧横向位移归谁」的判决。内层优先由候选枚举
 *    顺序表达（内层在前），且按下必须落在内层子树内（[SwipeBinder.downInside]，由内层
 *    一条只观察按下的轻量指针循环置位、[SwipeBinder.open] 统一清零）才可作为候选——
 *    与旧「内层 Main 先派发、先登记先得」的行为一致，但两台仲裁器靠全局登记抢注互斥
 *    的路径不复存在（旧实现里抽屉与整窗页各挂一台仲裁器、各自跑状态机，抢注只解决
 *    「谁能写位移」，解决不了「另一台已 engaged 并继续吞 x」）。
 * 9. **速度旁路不适用于 [XOwner.AUTO]**（第四十批 B7 根因，仪表实测落到帧）。
 *    foundation 的拖拽检测越过 slop 后，滚动体的**首个** UserInput 派发要到下一帧才出现；
 *    速度旁路恰好提前这一帧抢注，AUTO 页面上能横向滚的内容（贴边行、计划条）整段被抽屉
 *    抢走——与「行是否在惯性中」无关，只取决于「按下时行的拖拽是否 startDragImmediately」
 *    与「初速度是否够快」。结构修复在行侧：`blockHorizontalAtEdge` 对「还能向拖动方向滚」
 *    的行在越过 slop 的那一帧**预登记**（不消费，位移照常归行，见 HorizontalEdgeBlock.kt）；
 *    本条（AUTO 不走旁路）作为同类竞速的兜底保留——2 帧证据的第二帧是内容区首派发帧，
 *    Main 阶段子先派发，childX 先置真，同帧竞速内容区必胜。FREE/CHILD 不受影响
 *    （详见 [SwipeMachine.frame] 的 fastBypass 注释）。
 */

/**
 * 内容区对横向位移的占有情况，由宿主在按下瞬间声明（每段手势只取一次）。
 *
 * - [AUTO]：交给仲裁器观察。内容区只要**真的用掉了**带 x 的嵌套滚动（横向列表、pager、可能的
 *   未加边界的横向滚动），本段即让位；派发过却没消费（贴边、被越界退回）不算占有。
 *   没有横向子节点的页面（聊天、设置各页）照常响应。
 * - [CHILD]：内容区自带横向手势且**确实要用**（pager 不在首页、网页自身可横滚），
 *   本段完全不参与，既不写 progress 也不认领。
 * - [FREE]：内容区不可能用掉横向位移（pager 停在首页），本段横滑从第一个像素起归本层。
 *   仍受 [SwipeSpec.canTake] 的方向许可约束：本层用不到的方向（首页左滑翻页）依旧留给内容区。
 */
enum class XOwner { AUTO, CHILD, FREE }

/**
 * 一次横滑的落点：仲裁器只做判定，不知道 progress 代表抽屉还是整屏换页。
 *
 * 所有回调都在手势所在线程（主线程）逐帧调用；判定之外的语义（吸附端点、左滑返回、
 * 弹簧让位）由持有 progress 的一方实现，仲裁器不重复实现。
 *
 * @param pull 跟手写入的唯一入口，参数是手指的横向位移（屏幕方向，px，正为向右）；
 *             返回本帧是否真的推动了内容（已贴边、方向不允许、已贴到端点时为 false）。
 *             返回值只描述位移结果；是否接管本段横滑先由 [canTake] 判方向、再在进入横向时
 *             由仲裁器登记（见文件头第 7、8 条）。
 * @param canTake 方向许可：本层物理上是否可能使用这个方向的位移（屏幕方向，px，正为向右）。
 *             返回 false 时本层既不跟随也不认领，x 原样留给内容区。默认全许可。
 * @param xOwner 按下瞬间的内容区占有情况
 * @param onDown 按下：把 progress 从弹簧交还手指；参数为按下的 x（屏幕像素），
 *   供需要「从屏幕边缘起手才认」的落点自行判定
 * @param onRelease 抬手且本段确实跟随过：按横向速度收口（参数 px/s，正为向右）
 * @param onIdle 抬手但本段未跟随（点击、纵向、或被内容区拿走）：恢复按下时让位的弹簧
 */
class SwipeSpec(
    val pull: (dxPx: Float) -> Boolean,
    val canTake: (dxPx: Float) -> Boolean = { true },
    val xOwner: () -> XOwner = { XOwner.AUTO },
    val onDown: (downX: Float) -> Unit = {},
    val onRelease: (velocityX: Float) -> Unit = {},
    val onIdle: () -> Unit = {}
)

/**
 * 同一段手势内「横向归谁」的共用登记处：**先登记先得，且只登记一次**。
 *
 * 为什么需要它：Compose 的 `PointerInputChange.consume()` 不区分轴，纵向列表拖动时每帧都在
 * 消费，因此「子节点消费过」不能作为「横向已有人处理」的证据。真正的证据只有一种，
 * 在本登记处汇合：
 * - 横向子节点（经 [blockHorizontalAtEdge] 处理的代码块、计划条、待发附件行、标签条）
 *   在 Main 阶段先于外层看到事件，吃掉贴边位移的同时登记一次（[SwipeBinder.open] 开新段
 *   即清空登记）。
 *
 * 唯一仲裁器看到「已被别的节点登记」即不再跟进，并放弃 `engaged`；登记按手势代次比较，
 * 新的一段手势开新代次，旧登记自然失效。
 *
 * D4 之前仲裁器自己也在这里抢注（内层整窗页与外层抽屉各挂一台、先登记先得）；合并为
 * 单台仲裁器后，仲裁侧的登记已删除——内层优先改由候选枚举顺序表达（见文件头第 8 条），
 * 本登记处现在只服务横向行。
 *
 * D9 两条结构性收口：
 * - **开段不依赖 downTime**。全应用只有一台仲裁器（D4），每段手势的按下只会触发一次
 *   [open]，因此开段改为无条件开新代次，不再用「downTime 变化」判段——旧判法在
 *   同一毫秒内先后两次按下会并成一段（串段）。
 * - **登记处不强持有外部对象**。token 以 [java.lang.ref.WeakReference] 保存：现行唯一的
 *   登记方是横向行（[rowToken] 是本单例自有的常量，由单例自身强持有、永不回收），
 *   弱引用只是兜底——即使未来某调用方传入随组合生灭的对象，登记处也不会在导航或
 *   重组后把它钉在堆上。token 在手势期内必然强可达（登记方由在场的组合与指针循环
 *   引用），因此段内不会出现「弱引用被提前回收导致登记失效」；段外回收即视同无登记，
 *   泄漏路径不存在。
 */
internal object GestureScope {
    private var sequence = 0
    private var claimedSeq = -1
    private var claimedRef: WeakReference<Any>? = null

    /** 横向行共用的登记身份。 */
    val rowToken: Any = Any()

    /** 按下时开启本段手势（无条件开新代次，见 D9 说明）。返回段号。 */
    fun open(): Int {
        sequence++
        claimedSeq = -1
        claimedRef = null
        return sequence
    }

    /** 当前段号：仅供没有仲裁器在场的横向行登记。 */
    fun current(): Int = sequence

    /** 登记「本段横滑归本节点」，只认第一次。token 以弱引用保存（见 D9 说明）。 */
    fun claim(seq: Int, token: Any) {
        if (claimedSeq != seq) {
            claimedSeq = seq
            claimedRef = WeakReference(token)
        }
    }

    /** 本段是否已被**别的**节点登记（自己的登记不算）。token 已不可达时视同无登记。 */
    fun isClaimedByOther(seq: Int, token: Any): Boolean {
        if (claimedSeq != seq) return false
        val held = claimedRef?.get()
        if (held == null) {
            claimedSeq = -1
            claimedRef = null
            return false
        }
        return held !== token
    }
}

/**
 * 内层容器把自己的落点登记给唯一仲裁器的登记处（D4：仲裁只在一处）。
 *
 * 整窗页等内层容器不再自挂 [swipeArbiter]，而是把自己的 [SwipeBinder] 交到这里，由最外层
 * （抽屉根节点）的唯一仲裁器统一判定。同一棵运行中的树上因此只有一台仲裁器、一个状态机。
 *
 * 只由宿主（SaltDrawer）创建并经 [LocalSwipeArbiter] 下发；内层在组合期 [attach]、
 * 离开组合时 [detach]（DisposableEffect）。列表只在主线程读写：登记发生在组合期，
 * 手势循环读它也在主线程（指针派发与组合同线程），无并发问题。
 */
internal class SwipeArbiterRegistry {
    /** 内层落点；登记顺序即候选优先级（内层在前，见文件头第 8 条）。 */
    val binders = mutableListOf<SwipeBinder>()

    fun attach(binder: SwipeBinder) {
        binders.remove(binder)
        binders.add(binder)
    }

    fun detach(binder: SwipeBinder) {
        binders.remove(binder)
    }
}

/**
 * 供内层容器上交落点。无宿主（独立使用 SaltFullPane、外层没有仲裁器）时为 null，
 * 内层回退为自挂仲裁器——挂载点在运行期每棵树仍然恰好一个。
 */
internal val LocalSwipeArbiter = staticCompositionLocalOf<SwipeArbiterRegistry?> { null }

/**
 * 仲裁器的运行期载体：连接与指针循环共用同一份状态。
 *
 * 调用方 `remember` 一份，每次组合把最新的 [SwipeSpec] 交进来（[bind]）；指针循环与
 * nestedScroll 连接都只读 `binder.spec`，因此重建 lambda 不会重建手势检测。
 */
class SwipeBinder {
    internal var spec: SwipeSpec? = null
    internal var seq = -1
    internal var owner = XOwner.AUTO

    /**
     * 本层**正在消费** x（本段手势已由本层接管）。只在手指按住期间可能为真：
     * 抬手（含手势被取消）即清零（见 [swipeLoop]），松手后的惯性、吸附、翻页全部归内容区。
     * 为真的那一帧起，[NestedScrollConnection.onPreScroll] 把手指拖动的 x 拿走，
     * 内容区因此不会先做一次越界位移，横向列表也不会与外层同时移动。
     */
    internal var engaged = false
    internal var childX = false

    /**
     * 横向认领期间「纵向饥饿」：把子滚动链派发的 y 位移一并领走（含 fling 走的
     * `SideEffect` 派发），内容因此冻结在原位。
     *
     * 为什么需要（用户口径与椒盐同构）：**上一段手势的 fling 还在跑时另起横滑**——
     * 那条 fling 协程不是指针拖拽，`change.consume()`（D7）拦不住它；foundation 的
     * `startDragImmediately` 只在新 DOWN 处接管拖拽，横滑认领后列表拖拽并不起手，
     * fling 的动画位移每帧照常经 `dispatchPreScroll` 派发并推动内容。593 实测
     * （h42_P1_*）：认领后内容继续漂移 219px/23 帧对。认领即置位（[SwipeMachine.engage]），
     * 让位/改判纵向/抬手即清除——改判纵向后列表自己的拖拽以更高优先级中断旧 fling，
     * 纵向位移立即恢复给内容区。
     *
     * 对「越界回弹」（P2）无影响：回弹走本效果自己的 settle 动画，不派发滚动位移；
     * 抬手后的 pager 吸附 x 也不受影响（x 仍只认 `UserInput`，第四十批根因不回潮）。
     */
    internal var freezeY = false

    /**
     * 被饥饿过的「旧 fling」还活着：抬手之后仍要继续饿它的 `SideEffect` 派发，直到这条
     * fling 自己结束（清理点只有两处：`onPostFling` 与下一次 [open]）。
     *
     * 与 [freezeY] 的分工（§4.1 源码定位的根因）：
     * - [freezeY] 是**手势期**的饥饿，范围＝本段手势；抬手、让位、改判纵向就清。
     * - [holdFlingY] 是**那条 fling 的生命期**。饥饿只挡位移、不停止 `applyToFling` 里的
     *   衰减动画，如果抬手时随 [freezeY] 一起放行，这条还没跑完的 fling 会把剩余行程
     *   一次性补回内容区——现象就是「横滑当场停住、随后内容又自己上下滑走一段」。
     *   实测（h43_P1）：竖甩 7.6px/ms 时剩余行程可达 2.6k px。
     *
     * 只饿 `SideEffect`，不饿 `UserInput`，因此抬手后的下一次纵向跟手不受影响；旧 fling
     * 结束时 `onPostFling` 把它的余速按 `Velocity.Zero` 收口（本层不吃、也不外抛），
     * 不会再起第二段惯性。
     */
    internal var holdFlingY = false

    /**
     * 本段手势「已横向认领、且没有改判纵向」：抬手时把子节点的**纵向速度**收掉，不让它起
     * 第二段纵向惯性。
     *
     * 为什么单靠位移饥饿不够（§4.1 真机实测，`log_h43_P1_r1_tilt.txt` 时间线）：
     * 上一段 fling 还在跑时按下，foundation 会 `startDragImmediately`——子列表的拖拽**当场起手**，
     * 它的 `VelocityTracker` 照常吃每一帧位移。我们在 `onPreScroll` 里饿掉的是**位移**，
     * 饿不掉速度：抬手时子列表把这整段手势的 y 速度拿去起 fling。
     * 实测斜滑 dy=150 / 400ms → 抬手后立刻出现 `OB fling in v=(0.0, +374.9)`（正是 0.375px/ms），
     * 内容又向下走 10px 才停——现象即「停住之后把横滑的斜量读走、重新上下滑」。
     *
     * 拦法：`onPreFling` 里把 y 全吃掉、x 原样放过（抽屉/pager 吸附与翻页照常）。
     * 改判纵向时清掉本标志，纵向抬手仍按用户意图起惯性。
     */
    internal var holdReleaseY = false

    /**
     * 横向认领点的滚动层挂钩：认领横向（含从冻结回到横向）时调用一次，让滚动层把按下时
     * 冻结在半途的越界位移「从当前位移续跑回弹」到 0。认领横向即放回弹，对齐椒盐 M3
     * （内容继续回弹到归零）；抽屉照开、内容照常归零。
     *
     * 默认实现直调 [RubberBandOverscrollFactory.resumeFrozenSettles]（群发：遍历弱键登记的
     * 全部存活效果实例）。无冻结位移的效果自动无操作（回弹在跑 `settling==true`、位移为 0、
     * 指针不在本容器上都直接返回），跨容器群发安全，故本钩子允许被认领路径反复触发，
     * 对「非越界、纯滚动中认领」同样无害——惯性已由 foundation 在 DOWN 时取消，群发不会
     * 复活任何东西。按下不解冻（`freezeForTouch` 是对的，点击靠它保证命中不漂移）：
     * 只有横向真的认领了才放。
     */
    internal var onHorizontalClaimed: () -> Unit = {
        RubberBandOverscrollFactory.resumeFrozenSettles()
    }

    /**
     * 内层落点登记处（D4）。仅最外层仲裁器的 binder 持有（SaltDrawer 组合期赋值）；
     * 为 null 或空时本仲裁器只判自己的落点。内层 binder 只承载 `spec`（逐次重组经
     * [bind] 更新），其余运行态字段全部归唯一仲裁器。
     */
    internal var inner: List<SwipeBinder>? = null

    /**
     * 「本段手势的按下落在我的子树内」标记（D4）。内层容器用一条只观察按下的轻量
     * 指针循环在 Initial 阶段置位；仲裁器在 [open]（Initial 阶段、先于内层观察者）统一
     * 清零。按下不在内层子树内（抽屉面板、覆盖层、另一页）时该落点不参与本段仲裁——
     * 旧结构里内层仲裁器根本收不到不在其子树内的事件，行为据此保持一致。
     */
    internal var downInside = false

    /**
     * 本段手势的候选落点快照（按下瞬间取一次，逐帧读快照）：内层在前、宿主自有落点
     * 最后。`binder` 为 null 表示宿主自有落点（按下必然在其子树内，不做命中过滤）。
     * `owner` 是该落点在按下瞬间的占有声明——xOwner 只在此时评估一次（浏览器页的
     * `canScrollHorizontally` 等声明不得逐帧重调），与旧「按下时取一次」的口径一致。
     */
    internal class Candidate(val spec: SwipeSpec, val owner: XOwner, val binder: SwipeBinder?)

    internal var candidates: List<Candidate> = emptyList()

    /** 本段手势实际接管的候选；仲裁器用它区分 onRelease（接管方）与 onIdle（其余）。 */
    internal var engagedSpec: SwipeSpec? = null

    /** 每次组合交入最新落点，返回自身便于链式写在 Modifier 前。 */
    fun bind(spec: SwipeSpec): SwipeBinder {
        this.spec = spec
        return this
    }

    internal fun open() {
        seq = GestureScope.open()
        // D4：候选快照。内层在前（枚举顺序＝优先级），宿主自有落点最后；
        // downInside 一并清零（仲裁器的 Initial 观察先于内层观察者执行，清零后内层才会置位）
        val innerList = inner ?: emptyList()
        val list = ArrayList<Candidate>(innerList.size + 1)
        for (b in innerList) {
            b.downInside = false
            b.spec?.let { list.add(Candidate(it, it.xOwner(), b)) }
        }
        spec?.let { list.add(Candidate(it, it.xOwner(), null)) }
        candidates = list
        engagedSpec = null
        owner = XOwner.AUTO
        engaged = false
        childX = false
        freezeY = false
        holdFlingY = false
        holdReleaseY = false
    }

    internal val connection: NestedScrollConnection = object : NestedScrollConnection {
        /**
         * 认领：只在已进入横向时把 x 从子节点手里拿走。子节点本帧不会看到这段横向位移，
         * 因此 pager 停在首页时不会先做一次越界位移、横向列表也不会与外层同时移动。
         *
         * 两道门缺一不可：
         * - `source == UserInput`：只有手指拖动才认领。抬手后的 fling 与 pager 的吸附动画经
         *   `NestedScrollScope.scrollBy(delta, SideEffect)` 派发到同一处（字节码见文件头第 6 条），
         *   那不是本层的位移，吞掉会让 pager 停在抬手时的偏移；
         * - `engaged`：只在手指按住、且本层确实接管之后才为真。
         *
         * 未进入横向时这里只观察：子节点派发了带 x 的位移，说明本段手势的横向归内容区
         * （[XOwner.AUTO] 据此让位）。观测放在 pre 阶段而非 post，是为了在「还没进入横向」
         * 的那一帧就能让位，不必等子节点把余量抛出来。
         *
         * 纵向全程放行：滚动、吸底、加载更早、越界与回弹全部归子节点（取样判决，见文件头第 5 条）。
         */
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            var x = 0f
            var y = 0f
            if (available.x != 0f) {
                if (!engaged) {
                    childX = true
                } else if (owner != XOwner.CHILD && source == NestedScrollSource.UserInput) {
                    x = available.x
                }
            }
            // 纵向饥饿（freezeY / holdFlingY，见字段注释）。按来源分流：
            // - UserInput：只在认领期间饿住（冻结跟手纵向），抬手/让位/改判纵向即还给内容区；
            // - SideEffect：上一段手势的 fling。一旦被饿过就饿到这条 fling 结束（holdFlingY），
            //   否则抬手那一刻剩余行程会整段回流，「停住之后内容又自己滑走」。
            if (owner != XOwner.CHILD) {
                if (source == NestedScrollSource.UserInput) {
                    if (freezeY) y = available.y
                } else if (freezeY || holdFlingY) {
                    holdFlingY = true
                    y = available.y
                }
            }
            return if (x == 0f && y == 0f) Offset.Zero else Offset(x, y)
        }

        /**
         * 观察：内容区**真的用掉了**带 x 的位移，才算本段手势的横向归内容区。
         *
         * 判据从「派发过」（`available.x != 0`）改成「消费了」（`consumed.x != 0`），取自
         * SaltUI 3.1.0 的 `BottomSheetScaffoldKt$ConsumeSwipeWithinBottomSheetBoundsNestedScrollConnection`：
         * 它对 pre / post 两个阶段的返回值都是 `AnchoredDraggableState.dispatchRawDelta` 的结果
         * （= `newOffsetForDelta` 把 `offset + delta` 夹取到锚点区间后**实际写入**的量），
         * 贴边时该量为 0，于是「贴边就等于没占用」。此前我们只要子节点派发过就算它占有（D3），
         * 结果是「派发过但吃掉 0」的内容（横向行推到头、pager 在第 0 页被越界效果退回）
         * 也能让外层整段让位；反过来内层为了让外层别误让位，只好保留「方向不允许也认领」的旧行为。
         *
         * `onPreScroll` 里的置真保留为**本帧的临时登记**（让位必须发生在子节点应用之前），
         * 由本回调按实际消费结果在同帧内纠正。
         */
        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource
        ): Offset {
            if (!engaged && source == NestedScrollSource.UserInput) {
                childX = consumed.x != 0f
            }
            return Offset.Zero
        }

        /**
         * 本层正在接管本段手势时，子节点在 fling **结束之后**抛出的横向余量一并记在本层账上。
         *
         * 注意时序（`ScrollingLogic$onScrollStopped$performFling$1` 字节码）：
         * preFling → 子节点整段 fling（含 pager 吸附）→ 本回调。子节点的 fling 早已跑完，
         * 这里吃不掉它的速度；`engaged` 在抬手时已清零，因此这条分支只在「上一段 fling 收尾时
         * 新手势已按下」这类交错情形下生效，作用仅是避免外层再拿这段余速翻一页。
         */
        /**
         * 抬手前的纵向速度收口（见 [SwipeBinder.holdReleaseY]）。本层认领过横向、且这段手势
         * 没有改判纵向时，y 一律归本层吃掉：子列表若按 `startDragImmediately` 起手过它的拖拽，
         * 它的速度表里记着这段横滑的斜量，不吃掉就会在抬手瞬间变成一段纵向 fling。
         * x 不碰：抽屉/pager 的吸附与翻页仍走各自的既有路径。
         */
        override suspend fun onPreFling(available: Velocity): Velocity {
            if (!holdReleaseY || owner == XOwner.CHILD) return Velocity.Zero
            return Velocity(0f, available.y)
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            // 被饥饿的那条 fling 到此结束：解除饥饿闩，余速不外抛（Velocity.Zero 之下 y 全归本层）。
            holdFlingY = false
            val x = if (engaged && available.x != 0f) available.x else 0f
            return if (x == 0f) Velocity.Zero else Velocity(x, 0f)
        }
    }
}

/**
 * 在本节点挂上横向手势仲裁。
 *
 * 必须置于内容子树之外（外层）：nestedScroll 只接收其内部滚动体的派发，指针循环要在
 * 叶到根的 Main 阶段之后拿到本帧状态。同一节点上只挂一次；页面各自不得再写一套判定。
 */
internal fun Modifier.swipeArbiter(binder: SwipeBinder): Modifier = this
    .nestedScroll(binder.connection)
    .pointerInput(binder) { swipeLoop(binder) }

/**
 * 逐段手势的指针循环：证据只读原始位移（`positionChangeIgnoreConsumed`）；位移的**归属**由
 * [SwipeBinder.connection] 在 `onPreScroll` 里表达；**持有**由这里在横向态 `consume()` 表达。
 * 两者分工：nested scroll 只看得见滚动体的派发，consume 才拦得住「另一个检测器起手」。
 */
private suspend fun PointerInputScope.swipeLoop(binder: SwipeBinder) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val spec = binder.spec ?: return@awaitEachGesture
        // D4：open 同时做候选快照（内层在前）并清零内层的 downInside；内层的按下观察者
        // 同在 Initial 阶段、且更靠内（父先子后），在本调用之后执行，置位对后续帧可见。
        // D9：open 无条件开新代次——全应用一台仲裁器（D4），每段手势只会触发一次。
        binder.open()
        for (candidate in binder.candidates) candidate.spec.onDown(down.position.x)

        val slop = viewConfiguration.touchSlop
        val tracker = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
        val window = DeltaWindow(SwipeTuning.WINDOW_MS)
        val machine = SwipeMachine()
        var velocityX = 0f
        var velocityY = 0f
        var lastMove = down.uptimeMillis
        var upTime = down.uptimeMillis

        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            upTime = change.uptimeMillis
            if (!change.pressed) break
            val delta = change.positionChangeIgnoreConsumed()
            tracker.addPosition(change.uptimeMillis, change.position)
            window.add(change.uptimeMillis, delta.x, delta.y)
            if (delta.x != 0f || delta.y != 0f) lastMove = change.uptimeMillis
            val velocity = tracker.calculateVelocity()
            velocityX = velocity.x
            velocityY = velocity.y
            val step = machine.frame(binder, window, delta.x, delta.y, velocityX, velocityY, slop)
            if (step != null) {
                // 是否接管已由 canTake 在进入那一步判过（见 SwipeMachine.engage）；
                // 认领已在 engage 时登记，这里只写位移。已贴到端点时 pull 返回 false
                // 而本层仍在接管：x 继续由本层扣住，不能让内容区在这段横滑的尾巴上
                // 再做一次越界位移。
                // D4：位移写给本段实际接管的落点（engagedSpec），不是宿主自有落点——
                // 整窗页接管时写它的 pull，抽屉接管时才写抽屉的。D4 调试期实测：
                // 写 binder.spec 会让「轨迹页右拖收页」的位移误写进抽屉（trace 不收、抽屉被推出）。
                binder.engagedSpec?.pull(step)
            }
            // 认领即消费：横向归本层的这段手势里，本事件不再交给别的检测器。
            // foundation 的 `Modifier.draggable`（SaltUI 的 `AnchoredDraggableKt.anchoredDraggable`
            // 就是它加一个 onDragStopped→settle）正是这么做的：`awaitHorizontalPointerSlopOrCancellation`
            // 在锁定方向后 `change.consume()`，于是同一帧上「纵向列表」的拖拽检测看到已消费即取消，
            // 一段手势只会有一个 owner。我们不消费时，横向拖动里的那点 y 仍会计入纵向列表的
            // touchSlop，列表在横滑途中自己开始拖拽——这就是「会话主页滑动过程中上下位移 /
            // 抽屉内工作区自滑」的成因（D7）。
            // 只在横向态消费：`ownsX` 在冻结/退回待定后为 false，纵向位移随即恢复给内容区，
            // 与「认领横向不截断纵向」的取样判决不冲突（那条讲的是已发生的纵向位移不撤回）。
            // 本层的位移证据读自 `positionChangeIgnoreConsumed`，消费不影响判定。
            if (machine.ownsX) change.consume()
        }

        val idle = upTime - lastMove > SwipeTuning.IDLE_GAP_MS
        try {
            // D4：接管方收口（onRelease），其余候选按未跟随收口（onIdle）——与旧双仲裁器
            // 结构里「谁 engaged 谁收口、另一台 onIdle」的行为一致。
            for (candidate in binder.candidates) {
                if (binder.engaged && binder.engagedSpec === candidate.spec) {
                    candidate.spec.onRelease(if (idle) 0f else velocityX)
                } else {
                    candidate.spec.onIdle()
                }
            }
        } finally {
            // 手势结束（含被取消）：本层立即停止认领。抬手后的惯性、吸附动画、翻页都是内容区
            // 自己的事，这里若还亮着 engaged，`onPreScroll` 会把它们的位移整段吞掉
            // （第四十批根因：pager 松手后停在抬手时的偏移，只有下一次按下才恢复）。
            binder.engaged = false
            binder.freezeY = false
        }
    }
}

/**
 * 状态机的全部形状（不含数值）：待定 → 横向 ⇄ 冻结。
 *
 * - 待定：只攒证据，一次都不消费；纵向滚动、越界、点击、长按全归子节点。
 * - 横向：逐帧把 x 交给 [SwipeSpec.pull]，并在嵌套滚动上认领 x。
 * - 冻结：停止跟随、已走行程不撤回（撤回会让画面倒跳，比误判更糟）；横向证据再次够硬即回到横向。
 *
 * `frame` 返回本帧应跟手的横向位移（null 表示不跟手，0 表示已进入横向但本帧不再补入）。
 */
private class SwipeMachine {
    private var horizontal = false
    private var entered = false
    private var enterRun = 0
    private var leaveRun = 0
    private var leaveY = 0f

    /** 本段手势的横向总位移：只用于「是否越过触摸阈值」，不参与方向比（见下方说明）。 */
    private var totalX = 0f

    /** 本层当前是否持有横向（横向态才持有；待定与冻结都不持有，见 [frame]）。 */
    val ownsX: Boolean get() = horizontal

    fun frame(
        binder: SwipeBinder,
        window: DeltaWindow,
        dx: Float,
        dy: Float,
        velocityX: Float,
        velocityY: Float,
        slop: Float
    ): Float? {
        totalX += dx
        val sumX = window.sumX()
        val sumY = window.sumY()
        val absX = abs(sumX)
        val absY = abs(sumY)
        // 方向比取窗口：累计比会被纵向行程永久压住（纵向滚一屏后 Σy 再也不会被 Σx 追上），
        // 而窗口化之后「滚完再横滑」只需要最近这一小段是横向的，无需抬手重按。
        val ratio = if (absX + absY <= 0f) 0f else absX / (absX + absY)
        val fast = abs(velocityX) >= SwipeTuning.FAST_VELOCITY &&
            abs(velocityX) >= SwipeTuning.FAST_DOMINANCE * abs(velocityY)
        // 距离门取累计 x：慢拖时窗口内可能不足一个 touchSlop，取窗口会永远进不了横向。
        // 占有 contested（D4 前在此判本机 owner）现按候选逐个判（见 engageAny）：
        // 全部候选被占有时 engageAny 清零 enterRun，与旧「被占即不计数」的口径一致。
        val enterable = abs(totalX) >= slop && ratio >= SwipeTuning.ENTER_RATIO

        if (horizontal) {
            // 已被别的节点拿走（横向行贴边、内层整屏换页已接管）：本层让位，已走行程保留。
            // 让位必须同时放弃 engaged：否则抬手时仍会按本层的落点收口（同一段手势两个落点），
            // 也会继续在 onPreScroll 里扣住内容区的横向位移。放下之后本段不再参与。
            if (GestureScope.isClaimedByOther(binder.seq, binder)) {
                horizontal = false
                enterRun = 0
                binder.engaged = false
                binder.freezeY = false
                binder.holdReleaseY = false
                return null
            }
            // 冻结条件：方向比连续 N 帧跌破滞回下沿，且其后确实又走了纵向位移
            if (ratio <= SwipeTuning.LEAVE_RATIO) {
                leaveRun++
                leaveY += abs(dy)
            } else {
                leaveRun = 0
                leaveY = 0f
            }
            if (leaveRun >= SwipeTuning.LEAVE_FRAMES &&
                leaveY >= slop * SwipeTuning.LEAVE_EXTRA_SLOP
            ) {
                horizontal = false
                enterRun = 0
                // 改判为纵向：纵向派发从未被本层截断，从当前位置接着跟手滚动；
                // 被按下取消的旧惯性已不存在，本层不再做任何持有与复位（见文件头第 5 条）
                binder.freezeY = false
                binder.holdReleaseY = false   // 改判纵向：抬手按用户意图起纵向惯性
                return null
            }
            return dx
        }

        // 待定 / 冻结：只认横向证据，够了就（重新）进入横向
        if (enterable) {
            enterRun++
            // 速度旁路只对 FREE/CHILD 生效（B7 根因，579/仪表实测）：AUTO 页面内容区自己的
            // 拖拽检测越过 slop 后，**首个 UserInput 派发比旁路判定晚一帧**——按下时行的惯性
            // 已停（foundation 不再 startDragImmediately）时，行要到「越过 slop 的下一帧」才
            // 派发第一帧横向位移；旁路在这一帧之前抢注，行永远拿不到手势（日志页筛选条
            // 0.7s/1.6s 后快甩右拖，抽屉 4/4 抢走）。旁路延一帧对 FREE/CHILD 无意义上的差别
            // （它们要么恒让位、要么按下即声明），对 AUTO 则必须等内容区亮牌：2 帧证据的
            // 第二帧恰是内容区首派发的那一帧，Main 阶段子先派发，childX 先置真、contested
            // 先生效，同帧竞速内容区必胜。慢速路径本来就是 2 帧，不受影响；认领首帧的
            // catchUp（把窗口内位移一次性补入）让这 16ms 的判定差在画面上不可见。
            val fastBypass = fast && binder.candidates.any { it.owner != XOwner.AUTO }
            if (enterRun >= SwipeTuning.ENTER_FRAMES) {
                return engageAny(binder, sumX, allowAuto = true)
            }
            if (fastBypass) {
                return engageAny(binder, sumX, allowAuto = false)
            }
        } else {
            enterRun = 0
        }
        return null
    }

    /**
     * 逐候选落点尝试进入横向（D4：内层在前，枚举顺序＝优先级）。候选先过命中过滤
     * （[SwipeBinder.downInside]：按下不在其子树内不参与本段仲裁）与 contested（占有声明
     * ＋观测＋行登记），再在 [engage] 里判 canTake；被拒就试下一个——旧双仲裁器结构里
     * 「内层 canTake 拒绝 → 内层留在待定，外层同帧以同样的帧数证据自己进入」的行为，
     * 合并后由「继续试下一个候选」表达。全部被拒才退回待定并清零帧数。
     *
     * [allowAuto] = false 为速度旁路路径（B7）：只试非 AUTO 落点。
     */
    private fun engageAny(binder: SwipeBinder, sumX: Float, allowAuto: Boolean): Float? {
        for (candidate in binder.candidates) {
            if (!allowAuto && candidate.owner == XOwner.AUTO) continue
            if (candidate.binder != null && !candidate.binder.downInside) continue
            if (contested(binder, candidate.owner)) continue
            val result = engage(binder, candidate, sumX)
            if (result != null) return result
        }
        enterRun = 0
        return null
    }

    /**
     * 进入（或从冻结回到）横向。`null` 表示方向不归本层（[SwipeSpec.canTake] 为假），退回待定。
     *
     * 方向许可先于一切：本层物理上用不到这个方向时（抽屉关闭态继续向左、首页左滑翻页），
     * 一步都不跟、一个像素都不认领，x 原样留在内容区。此前实现在这里无条件进入横向，
     * pager 的拖动与松手吸附因此被整段扣住（第四十批根因）。
     * 这里只改状态、不写任何位移，退回待定不会让画面回跳。
     *
     * 首次进入时把窗口内的横向位移一次性补入，使跟手从当前指位开始、不落后一个阈值；
     * 但若本段手势里有内容区在派发横向位移（pager 停在首页这类），那一帧已被它先用掉，
     * 补入会双写，故从下一帧才开始跟随；冻结之后再次进入同样不再补入。
     *
     * 进入即触发认领挂钩（[SwipeBinder.onHorizontalClaimed]）：通知滚动层把按下时冻结在半途的
     * 越界位移从当前值续跑回弹到 0——抽屉照开、内容照常归零（椒盐同构，见文件头第 5 条）。
     * 默认实现群发放行回弹（见挂钩注释）；无冻结位移时为无操作。
     *
     * D4 之前进入横向的同时还向 [GestureScope] 登记本段手势（仲裁器抢注互斥）；合并为单台
     * 仲裁器后登记已删——内层优先由 [engageAny] 的枚举顺序表达，不再存在登记竞速。
     */
    private fun engage(binder: SwipeBinder, candidate: SwipeBinder.Candidate, sumX: Float): Float? {
        val spec = candidate.spec
        // 方向取本帧窗口位移；窗口恰好为 0 时用本段累计，保证「哪一边」总有答案
        val direction = if (sumX != 0f) sumX else totalX
        if (!spec.canTake(direction)) {
            return null
        }
        horizontal = true
        enterRun = 0
        leaveRun = 0
        leaveY = 0f
        binder.engaged = true
        binder.engagedSpec = spec
        binder.owner = candidate.owner
        binder.freezeY = true
        binder.holdReleaseY = true
        binder.onHorizontalClaimed()
        val catchUp = if (entered || binder.childX) 0f else sumX
        entered = true
        return catchUp
    }

    /** 本段横向是否已被别人拿走：该落点声明占有（CHILD）、或内容区观测占有（AUTO）、或横向行已登记。 */
    private fun contested(binder: SwipeBinder, owner: XOwner): Boolean = when (owner) {
        XOwner.CHILD -> true
        XOwner.FREE -> false
        XOwner.AUTO -> binder.childX
    } || GestureScope.isClaimedByOther(binder.seq, binder)
}

/** 最近 [spanMs] 内的位移累计；固定容量环形缓冲，逐帧不分配。 */
private class DeltaWindow(private val spanMs: Long) {
    private val times = LongArray(SwipeTuning.WINDOW_CAPACITY)
    private val dxs = FloatArray(SwipeTuning.WINDOW_CAPACITY)
    private val dys = FloatArray(SwipeTuning.WINDOW_CAPACITY)
    private var head = -1
    private var size = 0
    private var latest = 0L

    fun add(time: Long, dx: Float, dy: Float) {
        latest = time
        head = if (head + 1 >= SwipeTuning.WINDOW_CAPACITY) 0 else head + 1
        times[head] = time
        dxs[head] = dx
        dys[head] = dy
        if (size < SwipeTuning.WINDOW_CAPACITY) size++
    }

    fun sumX(): Float = sum(dxs)

    fun sumY(): Float = sum(dys)

    private fun sum(values: FloatArray): Float {
        var total = 0f
        for (i in 0 until size) {
            val index = (head - i + SwipeTuning.WINDOW_CAPACITY) % SwipeTuning.WINDOW_CAPACITY
            if (latest - times[index] > spanMs) break
            total += values[index]
        }
        return total
    }
}
