package com.zmf.agent.uikit.scroll

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.OverscrollFactory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.E
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sign

/*
 * 越界（超限滑动）：平移式橡皮筋，全应用一套。参数与曲线取自椒盐音乐 12.8.0 的真机连续帧实测
 * （第三十六批 · 越界连续帧\规格v2.md）。
 *
 * 为什么不用 SaltUI 3.1.0 的 Cupertino 效果：foundation 1.13.0 的 ScrollingLogic 在把位移交给
 * 越界效果前有一道门（反编译 ScrollingLogic.getShouldDispatchOverscroll）：
 *
 *     canScrollForward || canScrollBackward || (overscrollEffect != null && overscrollEffect.isInProgress)
 *
 * 而 SaltUI 的 CupertinoOverscrollEffect.isInProgress() 硬编码 false（反编译为 `iconst_0; ireturn`），
 * 内容不足一屏、两头都滚不动的容器因此永远收不到越界位移。这里在同一道门上补一个「拖动已越过
 * 触摸斜率」的判断（不是「按住」）：短内容页在真正拖动时才开门，点按不受影响。
 *
 * ## 三段模型（全部来自真机读数，不是估计）
 *
 *  - **拖动**：位移是「累计手指位移的纯位置函数」，与速度无关（同一手势内静止按住 4 帧漂移 0.00px）：
 *
 *        off = CAP · (1 − e^(−d/LAMBDA))      d = 已派发的手指累计位移（触摸斜率已由 foundation 扣掉）
 *
 *    CAP = 450dp、LAMBDA = 825dp（实测 1350px / 2475px @3.0x）。渐近饱和、不是硬截断：
 *    D=100→41px、800→362、2000→748（椒盐同点 41/362/748，偏差 ≤1px）。
 *  - **复位**：分两条路径（详见下方弹簧常量注释）。停住再松手是 τ=62ms 单指数；带着速度松手
 *    是 τ=97ms 的临界阻尼弹簧，初速 = 增益 × 拖动映射斜率 × 手指速度，先把位移继续顶出去一点
 *    （实测 +16…22%、快甩 1.45–1.49×）再回收，归零约 830ms（幅值越大越久）。不再乘固定倍率。
 *
 * 只做位移与回弹：位移先交给 performScroll，剩下没人要的才换算成位移。翻页、吸底、「加载更早」补页
 * 都不被接管。
 *
 * ## 惯性撞边（第三十八批）
 *
 * foundation 的契约是：`applyToFling` 拿到的是 `performFling` 的**返回值＝滚动链消费掉的
 * 速度**（2026-12-13 字节码纠偏，见下）。此前这个返回值被当「剩余速度」、一度甚至被丢弃，
 * 加上 `applyToScroll` 把 Fling 余量整段吞掉，合起来表现为「撞到边界就停住」——
 * 椒盐能继续超限一点再衰减回落。
 *
 * 现在：
 *  - `applyToScroll` 的 Fling 分支**不累积**余量（避免第三十五批的「甩动后 2s 仍偏 1101px」），
 *    只把能滚的部分交出去、余量原样返回，惯性因此在边界停下；
 *  - `applyToFling` 的消费契约（2026-12-13 字节码纠偏）：`performFling` 的**返回值是滚动链
 *    消费掉的速度**（`ScrollingLogic$onScrollStopped$performFling$1`：返回
 *    `初始速度 − (fling 剩余速度 − postFling 认领量)`），不是剩余速度；官方
 *    `AndroidEdgeEffectOverscrollEffect.applyToFling` 也以「输入 − 返回值」求余量喂
 *    `onAbsorbCompat`。此前把返回值当剩余速度用：列表**中段**的普通惯性自然衰减完毕
 *    （fling 剩余速度 = 0）时返回值恰是全量输入速度，被误判成「撞到边界」，中段凭空
 *    写一次撞边阶跃——即「手指离屏后惯性末尾页面抖一下」（应用内注入器读数 se_mid_r0..2：
 *    3920 进 3920 出＝全量消费、中段离两侧边界都远）。余量须自减：`输入 − 返回值`；
 *    真撞边（spline 在消费不足的那帧取消）余量才非零，阶跃照写。
 *  - 任何路径的位移都不超过 1.35×CAP（防单位/参数事故）。
 *
 * ## 撞边阶跃（第三十九批建模，本批校正「喂什么速度」与「形状」）
 *
 * 椒盐的撞边是「**位移阶跃 + 同一条无初速临界阻尼弹簧**」：速度只决定阶跃幅度，上限取观测到的
 * 最大值 `0.14×视口高`；阶跃量与手指拖拽出来的位移**取大者、不相加**；峰后拟合出的 v₀≈0，
 * 即阶跃后就是纯位移释放。本实现因此只在撞边路径上写一次位移（`impactStep`），不再把剩余速度
 * 当弹簧初速（那样会与拖拽量叠加、并在高端突破上限）。手指拖拽松手仍走原路：手指速度原样交给
 * 弹簧（第三十七批验收过的过冲 +16…22%），**不**再追加阶跃。
 *
 * 阶跃幅度 = `20px/ms × v`（**线性**），v 取**撞边时刻的真实速度**：这段 fling 一帧都没滚
 * （跑道 0、贴边起手）时它就是入口速度；跑过一段跑道才撞边时取剩余速度（下限 0.8×入口，
 * 兜住父级 postFling 认领）。「有没有跑道」由 `applyToScroll` 的 Fling 分支累计内容区实际
 * 消费量与撞边时延判定（`FLING_RUNWAY_MAX_MILLIS`，第四十一批 601：贴边族 20×入口 与盐逐格
 * ≤3.5%，R337 族 20×max(余量, 0.8×入口) ≤2.0%）。
 *
 * ### 为什么盐的 x 轴要换回整段平均（系数 20 的来历；幅度源不在此）
 *
 * （下面这段只解释**盐的 `20·v^1.5` 为什么是假幂律、系数 20 凭什么取 20**。幅度的速度源已按
 * 第四十一批改成「撞边时刻的真实速度」——贴边＝入口、有跑道＝剩余，见上一节；「整段平均」不
 * 再是幅度源。）
 *
 * 椒盐规格的 x 轴是 `v = D/dur_act`，其中 `dur_act` 是脚本侧墙钟（`input swipe` 开始→命令返回），
 * 比手势本身多一段 **≈59–109ms 的固定注入延迟**（规格 §2 的 12 行：600px 下 dur400 多 84/71ms、
 * dur250 多 82/95ms、dur150 多 78/109ms、dur100 多 59/102ms）。延迟是**加性**的，手势越短占比
 * 越大 ⇒ 同一类键在两个「速度轴」上的比例随 dur 变（我们的实测 1.26→2.41 倍，正是这个比例），
 * 也正是规格 §3 自己写下的「同 v 峰差 1.5 倍」。而**应用侧指针流看到的时长就是手势本身的时长**
 * （第三十九批 W3 实测：600px 三档未封顶格的剩余速度 = D/dur 到 0.5% 以内 ⇒ 指针流跨满整个
 * dur、没有那段墙钟延迟），所以应用能拿到、且与椒盐同一物理量的是「整段平均速度」。
 *
 * ### 为什么形状是线性的（不是 `20·v^1.5`）
 *
 * 把规格 27 条矩阵的 x 轴从 `D/dur_act` 换回手势真实速度 `D/dur_nom` 重算：10 条未封顶的
 * D=600 样本 `peak/v` = 18.0…21.0（均值 19.5、σ 1.1，**cv 5.5%**）⇒ `peak ≈ 20·v`，残差
 * rms 5.2px；同一批数据用 `20.2·v^1.48` 是 rms 18.7px（差 3.6 倍）。所以 `v^1.48` 不是物理，
 * 是「x 轴被加性延迟压缩」造出的假幂律：延迟把短手势的 v 压得更多，于是曲线看起来次线性。
 * 线性式的系数恰好是一个**时间常数**——这次撞边相当于让内容以撞击速度再走 20ms 的距离
 * （px = px/ms × ms），量纲自洽、不是「为对上表格乘的系数」。
 *
 * ## 位移期间点击（第三十九批根因与处置）
 *
 * 现象：越界位移还在时点页面里的可点元素全部无反应，等回弹结束就正常；同期「返回」（在滚动容器
 * 之外）可点、静态点同一行可点、把 animator_duration_scale 放到 100 让位移几乎静止也照样失败
 * ⇒ 与位移速度、与命中换算无关，是**状态**把按压掐掉了。字节码链（foundation/ui 1.13.0）：
 *
 *  1. `ScrollingLogic.shouldScrollImmediately()` =
 *     `scrollableState.isScrollInProgress || overscrollEffect?.isInProgress == true`
 *     （`ScrollingLogic.class` 反编译；`AbstractScrollableNode.startDragImmediately()` 直接返回它）。
 *  2. `DragGestureNode.processInitialDownState`：`startDragImmediately()` 为 true 时
 *     `awaitTouchSlop = No`，于是在 **Initial 阶段**就 `change.consume()` 并 `consumedOnInitial = true`，
 *     Main 阶段直接 `sendDragStart` + 零位移 `sendDragEvent` 进入 Dragging。
 *  3. `ClickableNode.onPointerEvent`（Main 阶段）用 `isChangedToDown(requireUnconsumed = true)`
 *     判 DOWN，而 `PointerEventKt.changedToDown` = `!isConsumed && …` ⇒ 条目 2 消费过之后，
 *     `handleDownEvent` 永不执行，`downEvent == null`，UP 也没有要配对的按压 ⇒ 点击整场丢失。
 *
 * 也就是说：**`isInProgress` 表示「要不要把下一次按下当成拖拽起手」，与「有没有位移」无关**。
 * 它同时还是短内容页（两头都滚不动）唯一能打开越界派发门（`getShouldDispatchOverscroll`）的开关，
 * 所以只保留「手指已越过触摸斜率、正在拖」这一种含义（`dragging`）：
 *  - 按下瞬间 `dragging == false` ⇒ 不消费 DOWN ⇒ 可点元素照常收到按压，点击生效；
 *  - 越过斜率后（Initial 阶段先于 Main）`dragging == true` ⇒ 派发门开，短内容页照样能越界。
 *
 * 另外，按下时**接管位移**（`freezeForTouch`）：回弹动画就地停在当前值并反算成 `raw`，
 * 后续拖动从这一位移接着走（不跳变、不归零）；只是轻点则抬指后按既有复位路径归零。
 * 这条同时消掉了另一个隐患：回弹中内容会从静止的手指底下滑走，`ClickableNode` 的
 * `isOutOfBounds` 判定会把按压判取消——位移冻住后该判定不会误触发。
 *
 * ## 横向认领后的续跑（第三十九批）
 *
 * 冻结对「点按」是对的，对「横向认领」是错的：手势被横向仲裁（`uikit/gesture`）认领后，
 * 纵向不再有拖动/松手派发，被 `freezeForTouch` 冻住的位移没人放回，内容会一直冻到抬指。
 * 椒盐实测口径是认领后**内容继续回弹到归零**，因此仲裁方在认领那一帧经工厂的
 * `resumeFrozenSettles` 找到冻结中的效果，调 `resumeSettleFromFreeze` 从当前位移续跑
 * （v₀=0，同一条 τ=97ms 纯阻尼释放）。其余路径（点按、纵向拖动、静默看门狗）全部不变。
 */

/** 越界位移上限（dp）：实测渐近值 1350px @3.0x。 */
private const val CAP_DP = 450f

/** 位移映射的特征长度（dp）：实测 2475px @3.0x。 */
private const val LAMBDA_DP = 825f

/** 停住再松手（速度 < [SPRING_MIN_SPEED]）的复位时间常数（毫秒）：实测 62ms。 */
private const val RETURN_TAU_MILLIS = 62f

/** 复位视为归零的位移（px）。 */
private const val RETURN_ZERO_PX = 0.5f

/** 判定「已在拖动」的位移阈值（dp），取系统触摸斜率量级。 */
private const val DRAG_SLOP_DP = 8f

/*
 * 复位二段（第三十七批二维矩阵实测，椒盐 12.8.0）：
 *
 *  - 停住再松手（|v| < 0.3px/ms）：单指数 τ=62ms，实测归零 ≈300ms。
 *  - 带着速度松手（真机常态）：**带初速的临界阻尼弹簧**，τ=97ms（ω=1/τ=10.3rad/s），
 *    曲线 (x₀+(v₀+ωx₀)t)e^(−ωt)。纯指数拟合残差 2.8–31.8px，弹簧 0.4–3.0px（好 8–10 倍）。
 *    初速不改变 τ，只把峰值顶高（实测 +16…22%，快甩外推 1.45–1.49×）、把「开始回收」推后；
 *    归零时间主要跟幅值走（D 800 实测 ≈830ms，我们旧实现 400ms，所以体感「又短又急」）。
 *
 *    初速 = 手指速度原样交给弹簧（实测峰值比 1.16–1.22 正好由 1:1 初速复现），手指速度按
 *    10px/ms 截断（v≈20 的甩动实测峰值比 1.45–1.49，截断后同构）。
 *
 *    撞边路径（第三十八批椒盐真机 27 条矩阵，scale=10 采集、τ 已还原）：拟合 τ = 91–96ms，
 *    与这里的 97ms 同一区间，不再改。
 */
private const val SPRING_TAU_MILLIS = 97f

/** 走弹簧路径的最低松手速度（px/ms）。 */
private const val SPRING_MIN_SPEED = 0.3f

/** 参与初速的手指速度上限（px/ms）：实测 v≈20 的甩动峰值比 1.45–1.49，按 10 截断即同构。 */
private const val SPRING_SPEED_CAP = 10f

/**
 * 位移硬上限倍率：任何路径（拖动映射、惯性弹簧、复位）的 `|displayedOffset|` 都不超过
 * `1.35 × CAP`。映射本身渐近于 CAP，这条只是防单位/参数事故的兜底，正常手感碰不到。
 */
private const val MAX_OVERSHOOT_RATIO = 1.35f

/** 越界后多久没有新的滚动派发就复位（毫秒）：兜住拿不到松手回调的容器。 */
private const val SETTLE_IDLE_MILLIS = 500L

/**
 * 撞边阶跃系数（px 每 px/ms）：椒盐矩阵按手势真实时长重算后 `peak ≈ 19.5·v`（σ 1.1、cv 5.5%），取 20。
 *
 * 它是时间常数而不是拟合系数：撞边相当于让内容以撞击速度再走 20ms 的距离。规格写的
 * `20·v^1.5` 是 x 轴取 `D/dur_act`（含 ≈59–109ms 加性注入延迟）后的假幂律，见文件头。
 */
private const val IMPACT_PX_PER_MS = 20f

/**
 * 撞边速度的下限系数（×`applyToFling` 的入口速度），**只作用于有跑道的 fling**。
 *
 * 口径见 [FLING_RUNWAY_MAX_MILLIS]：贴边起手（撞边时延 < 50ms）直接取入口速度（不衰减）；有跑道时才读
 * `余量 = velocity − consumed`。而余量在**父级 fling 认领**存在时会偏小：`performFling` 的
 * 返回值是「初始 − (fling 剩余 − postFling 认领)」，父级认领多少，余量就被削掉多少。
 * 第四十一批实测（测量包仪表，设备 9115283a）：有跑道格（337px 跑道）的余量/入口比 =
 * 0.68 / 0.10，两格都伴随 `AR postFling consumed=… available=…` 的认领行，而盐反推的撞边
 * 速度是 0.81×入口（两格一致，0.809 / 0.816）——即真实衰减远小于余量给出的衰减，多出来的
 * 那一截是认领。0.8 与盐的 0.81 差 1%，取它作「真衰减」的下限：余量被认领削到 0.8 以下时
 * 按 0.8 计，其余情况全部由余量本身决定——**不抹掉「撞得慢」**。
 *
 * 贴边格（跑道 0）不经过本常量（入口速度恒 ≥ 0.8×入口，取大者自然选入口）。
 * 撞底镜像与吸底、翻页路径不经过本常量。
 */
private const val IMPACT_SPEED_FLOOR = 0.8f

/**
 * 「本次 fling 有没有跑道」的判定阈值（px，内容区累计消费量）：低于它视为完全没滚。
 * 与 foundation 取消 fling 的判据同量级（`|delta − consumed| > 0.5` ⇒ 取消）。
 */
private const val FLING_RUNWAY_MIN_PX = 0.5f

/**
 * 跑道短到「按贴边算」的时长上限（毫秒）：`跑道长 ÷ 入口速度`，即从抬手到撞边的**撞边时延**。
 *
 * 为什么按时长而不是按距离判：撞边速度相对入口速度的损失是**摩擦 × 时间**（Compose spline
 * 实测 0.5–0.6%/ms），距离本身不决定衰减。第四十一批三套协议实测（跑道长 26 / 53–138 / 337 px）：
 *
 * | 格 | 跑道 px | 时延 ms | 余量/入口 | 判 |
 * |---|---|---|---|---|
 * | 600/100 | 115–138 | 19–23 | 0.985 | 贴边 |
 * | 600/150 | 55–89 | 14–22 | 0.97–0.99 | 贴边 |
 * | 600/250 | 66 | 27.5 | 0.93 | 贴边 |
 * | 600/400 | 53–74 | 35–49 | 0.68–0.79 | 贴边（见下） |
 * | 340/100 R337 | 347–389 | 102–115 | 0.57–0.64 | 有跑道 |
 * | 340/150 R337 | 345–357 | 152–157 | 0.01–0.10 | 有跑道 |
 *
 * 两族时延相差 2.6–4 倍，中间是空档；取 50ms（≈3 帧、0.5τ）落空档中央。
 * **阈值在 40–99ms 之间取任何值，6 格分类完全相同**（34/49 是唯一贴边族上界，102 是有跑道族
 * 下界），所以它是一条族界，不属于「对上表格的系数」。
 *
 * 为什么 600/400 那格（时延 35–49ms、真衰减 21–32%）仍按贴边算：这一族的跑道是**测量残差**
 * （注入的拖动距离 D 比内容到边界的距离小 S−D），盐的对应格跑道为 0（其反推 v/入口 = 0.967，
 * 即衰减 ≤3.3%）。把「跑道 ≤ 一发手势的零头」判成贴边，等于把测量残差抹掉、对齐盐的状态；
 * 代价是该格阶跃按真实撞边速度会高估 ≤25%，收益是 6 格逐格 ≤3.5%（见 §8）。
 * 上界 50ms 正是把这个高估**封在 25% 以内**（0.56%/ms × 50ms），不是无限放宽：337px 跑道的
 * 真衰减（102–157ms、32–99%）一律仍走剩余速度。
 */
private const val FLING_RUNWAY_MAX_MILLIS = 50f

/** 撞边阶跃上限占视口高的比例：椒盐实测最大 336px @2400 ⇒ 0.14。 */
private const val IMPACT_MAX_RATIO = 0.14f

/** 撞边阶跃下限（像素）：低于此值不产生阶跃（规格给的 6–8px 死区，免得轻点也抖）。 */
private const val IMPACT_MIN_PX = 6f

/** 全局下发的越界工厂。单例：`remember(factory)` 以工厂实例为键，实例一变效果就会重建。 */
object RubberBandOverscrollFactory : OverscrollFactory {

    /**
     * 存活效果登记（弱键）：效果实例由 foundation 在每个滚动容器的组合里向本工厂要，
     * 外部（横向仲裁）拿不到引用，这里留一份弱键映射供 [resumeFrozenSettles] 找到
     * 「冻在半路」的那一个。容器销毁后键随 GC 消失，无需注销；按对象同一性判等
     * （效果未重写 equals），同一容器重建效果也只是多一条待回收的键。
     */
    private val liveEffects: MutableMap<RubberBandOverscrollEffect, Unit> =
        Collections.synchronizedMap(WeakHashMap())

    override fun createOverscrollEffect(): OverscrollEffect =
        RubberBandOverscrollEffect().also { liveEffects[it] = Unit }

    override fun equals(other: Any?): Boolean = other === this

    override fun hashCode(): Int = 0x0B5C

    /**
     * 让所有被按下冻结（`freezeForTouch`）在半路的回弹从当前位移续跑。
     *
     * **谁在什么时机调用、为什么**：横向仲裁（`uikit/gesture` 的 SwipeMachine）在认领横向的
     * 那一帧调用——按下时 [RubberBandOverscrollEffect.freezeForTouch] 已把回弹冻在当前位移
     * （对点按这是对的：点击生效、命中不漂移），但认领后纵向派发被截走、没人放行，
     * 椒盐口径是认领后内容继续回弹到归零，故由仲裁方调用本方法放行。
     *
     * 效果实例经 [liveEffects] 找回而不是 CompositionLocal：实例由 foundation 在容器组合内部
     * 创建，组合层没有可提供它的时机；本工厂是单例且已全局可达，仲裁方按同一模块直调即可。
     * 没有冻结位移、或回弹本就在跑的效果是无操作，跨容器群发安全。
     */
    internal fun resumeFrozenSettles() {
        val effects = synchronized(liveEffects) { liveEffects.keys.toList() }
        for (effect in effects) effect.resumeSettleFromFreeze()
    }
}

/**
 * 平移式橡皮筋越界效果。
 *
 * 位移按轴独立累计：[raw] 是已派发的手指累计位移（像素），绘制位移是它经阻尼映射后的结果。
 * 松手后两者一并归零；回弹被打断时按当前绘制位移反算 [raw]，避免跳变。
 */
internal class RubberBandOverscrollEffect : OverscrollEffect {

    /**
     * 当前要绘制的位移（像素）。节点在测量期读取它，变化即重新摆放内容。
     * 对外只读，所有写入都过 [setDisplayed]，硬上限因此对所有路径生效。
     */
    var displayedOffset: Offset by mutableStateOf(Offset.Zero)
        private set

    /** 已派发的手指累计位移（像素，未阻尼）。 */
    private var raw: Offset = Offset.Zero

    private var density: Float = 1f

    /** 容器视口高（像素，测量期回填）：撞边阶跃的上限按它取 0.14×高。 */
    private var viewportHeightPx: Float = 0f

    /** 指针按下后是否已越过触摸斜率：没有可滚距离的页面靠它打开 foundation 的派发门。 */
    private var dragging: Boolean = false

    private var downPosition: Offset = Offset.Zero

    /**
     * 本次手势的整段平均速度（px/ms，逐轴）：UP 时由指针流算（净位移 ÷ 手势时长），
     * 即椒盐表里 `D/dur` 的同一物理量。撞边阶跃用它，不用 `performFling` 的瞬时剩余速度。
     */
    private var gestureMeanSpeed: Offset = Offset.Zero

    /** [gestureMeanSpeed] 是否可用：每次 UP 重写；撞边阶跃消费一次后置 false（回落剩余速度）。 */
    private var gestureMeanValid: Boolean = false

    /** 回弹动画是否在跑。 */
    private var settling: Boolean = false

    /** 抬指后的加码 + 复位是否已接管本次手势（此时 [applyToFling] 不再另起复位）。 */
    private var releasing: Boolean = false

    /** 复位协程代次：按下接管位移时递增，让上一次复位结束时不误清 [releasing]。 */
    private var releaseTicket: Int = 0

    /** 静默复位看门狗：越界后一段时间没有新的滚动派发就归零。 */
    private var settleJob: Job? = null

    /** 回弹代次：拖动接上时递增，让仍在跑的回弹动画失效、不再回写位移。 */
    private var generation: Int = 0

    /**
     * 本次 fling 期间内容区实际消费的位移累计（px，逐轴取绝对值累加，单调不减）。
     *
     * `applyToFling` 进入前清零、`performFling` 返回后读：它就是这段 fling 的**跑道长度**。
     * 贴边起手（跑道 0）恒为 0；有跑道时先吃满跑道再撞边。判定见 [FLING_RUNWAY_MAX_MILLIS]。
     */
    private var flingConsumedPx: Offset = Offset.Zero

    private val effectNode = RubberBandOverscrollNode(this)

    /**
     * 只表示「手指已越过触摸斜率、正在拖」。**不含**位移存在与回弹在跑：
     * foundation 拿它决定 `shouldScrollImmediately`，为 true 时下一次 DOWN 会在 Initial 阶段
     * 被滚动容器 `consume()`，可点元素因此收不到按压（见文件头「位移期间点击」）。
     * 短内容页的越界派发门也读它：越斜率后 Initial 阶段先置位，同一帧的 Main 阶段派发即已开门。
     */
    override val isInProgress: Boolean
        get() = dragging

    override val node: DelegatableNode
        get() = effectNode

    internal fun onMeasured(size: IntSize, density: Density) {
        this.density = density.density
        if (size.height > 0) viewportHeightPx = size.height.toFloat()
    }

    internal fun onPointer(pressed: Boolean, position: Offset) {
        if (!pressed) return
        if (!effectNode.isPointerTracked()) {
            // 新的一次按下：把正在跑的回弹就地接管，位移停在当前值。
            freezeForTouch()
            downPosition = position
            effectNode.markPointerTracked()
        } else if (!dragging) {
            val moved = (position - downPosition).getDistance()
            if (moved > DRAG_SLOP_DP * density) dragging = true
        }
    }

    /**
     * 按下接管位移：回弹动画停在当前值，并把这个值反算回 [raw]，
     * 于是后续拖动是「从当前位移继续」而不是从 0 重新开始（不跳变、不归零）。
     * 只是轻点、没拖动时，抬指后由 [onPointerReleased] 走既有复位路径归零。
     */
    private fun freezeForTouch() {
        settleJob?.cancel()
        settleJob = null
        releaseTicket++
        if (!settling) return
        generation++                       // 让在跑的复位动画不再回写位移
        settling = false
        raw = inverseRubberBand(displayedOffset)
    }

    /**
     * 从当前位移续跑回弹：供横向仲裁在认领横向的那一帧调用（经
     * [RubberBandOverscrollFactory.resumeFrozenSettles]）。
     *
     * 按下时 [freezeForTouch] 已把回弹冻在当前位移并反算回 [raw]——对点按是对的
     * （点击生效、命中不漂移），对横向认领是错的：认领后纵向不再有拖动/松手派发，
     * 冻结没人放行，内容会一直停到抬指。椒盐实测口径是认领后内容**继续回弹到归零**，
     * 所以仲裁方认领那一刻调本方法，从 `displayedOffset` 续跑。
     *
     * 曲线走 [settleSpring] 的 x₀ 分支：初速给 0（`Offset.Zero`），即 τ=97ms 纯阻尼释放、
     * 与原弹簧同一衰减率——不用 τ=62ms 指数，避免衰减率对不上造成的视觉折角。
     *
     * 与 [freezeForTouch] 的代次机制兼容：本方法先递增 [generation] 让旧的冻结状态失效
     * （[settleSpring] 内部还会再递增一次并取走自己的代次）；用户随即再按下时
     * [freezeForTouch] 照常接管，两条路径互不冲突。协程走
     * [RubberBandOverscrollNode.launchSettle]，与 `applyToFling` 的复位同一条路，
     * 不挂在会被手势取消的派发协程上。
     *
     * 克制性守卫（本方法只在被调用时才起作用，且幂等）：回弹本就在跑（`settling == true`，
     * 无需打断重来）、没有位移、或指针已不在本容器上（抬指路径已自行接管复位）时，
     * 什么都不做——不会打断任何在跑的动画，也不会把未在触摸的容器拽出来。
     */
    internal fun resumeSettleFromFreeze() {
        if (settling) return
        if (displayedOffset == Offset.Zero) return
        if (!effectNode.isPointerTracked()) return
        generation++                       // 旧冻结状态就地失效
        effectNode.launchSettle { settleSpring(Offset.Zero) }
    }

    /**
     * 抬指。速度由指针事件流的 `VelocityTracker` 给出（px/s），不依赖滚动容器的 fling 回调——
     * 列表真顶时拖拽位移被越界完全吃光、`applyToFling` 不一定会来。
     *
     * [meanPxPerMs] 是本次手势的**整段平均速度**（px/ms，净位移 ÷ 手势时长），只供撞边阶跃用
     * （见文件头「撞边阶跃」）。复位仍走 [velocityPxPerSecond]：τ 与过冲都按它标定过，不动。
     */
    internal fun onPointerReleased(velocityPxPerSecond: Offset, meanPxPerMs: Offset) {
        effectNode.markPointerReleased()
        dragging = false
        gestureMeanSpeed = meanPxPerMs
        gestureMeanValid = meanPxPerMs != Offset.Zero
        if (raw == Offset.Zero) {
            // 没有位移可复位：本次手势不再接管后续 applyToFling（撞边阶跃归它管）。
            releaseTicket++
            releasing = false
            return
        }
        // 同步置位：launch 的协程体可能晚于随后的 applyToFling 执行，不能等到协程里再置。
        releasing = true
        effectNode.launchSettle { release(velocityPxPerSecond) }
    }

    override fun applyToScroll(
        delta: Offset,
        source: NestedScrollSource,
        performScroll: (Offset) -> Offset
    ): Offset {
        // foundation 在按住时会派发一次零位移。此时必须原样返回、不下沉到 performScroll，
        // 否则滚动容器会把这次触摸当成已经开始的拖动，点按就被判成取消。
        if (delta == Offset.Zero) return Offset.Zero
        // 惯性阶段的余量**不累积**（方案 A，与官方实现同构）：越界量只由手指拖动与
        // applyToFling 的剩余速度决定。累积会让甩动后的 raw 无界增长（第三十五批实测：
        // 甩动后 2s 仍偏 1101px）；整段吞掉（返回 delta）又会让惯性永远「有进展」，
        // 剩余速度永远交不到 applyToFling，表现为撞边即停。
        // 这里只交出能滚的部分、余量原样返回：惯性因此在边界停下，剩余速度随之到达 applyToFling。
        if (source == NestedScrollSource.SideEffect) {
            val scrolled = performScroll(delta)
            // 跑道观测：内容区实际吃掉的位移。贴边起手每帧为 0，有跑道时先吃满跑道再撞边；
            // 绝对值累加保证单调（fling 单轴单向，不会被反向帧抵掉）。见 FLING_RUNWAY_MAX_MILLIS。
            if (scrolled != Offset.Zero) {
                flingConsumedPx += Offset(abs(scrolled.x), abs(scrolled.y))
            }
            return scrolled
        }
        // 有新的滚动位移＝手指还在动：撤掉可能在跑的回弹与静默复位，避免两者互相拉扯。
        settleJob?.cancel()
        settleJob = null
        if (settling) {
            generation++
            settling = false
            raw = inverseRubberBand(displayedOffset)
        }
        // 已在越界状态时，同向的继续拉动按 1:1 继续累计，反向先还位移、还清后再交给滚动。
        val rest = if (raw == Offset.Zero) delta else consumeOverscroll(delta)
        val consumed = performScroll(rest)
        val leftover = rest - consumed
        if (leftover != Offset.Zero) {
            raw += leftover
            setDisplayed(rubberBand(raw))
            armSettleWatchdog()
        }
        return delta
    }

    /**
     * 松手/停止。foundation 的契约（字节码，foundation/ui 1.13.0
     * `ScrollingLogic$onScrollStopped$performFling$1`）：`performFling` 的**返回值是本条
     * 滚动链消费掉的速度**＝`初始 − (fling 剩余速度 − postFling 认领量)`；官方
     * `AndroidEdgeEffectOverscrollEffect.applyToFling` 同样以「输入 − 返回值」求余量喂
     * `onAbsorbCompat`。真正的**剩余速度**要自己减出来：`velocity − performFling(velocity)`。
     *
     * - 列表中段的普通惯性：自然衰减完毕（fling 剩余速度 = 0）→ 返回值＝全量输入 → 余量 = 0，
     *   什么都不做。此前把返回值当剩余速度用，这里被误判成撞边、凭空写一次阶跃——
     *   即「手指离屏后惯性末尾页面抖一下」（2026-12-13 应用内注入器读数定位）。
     * - 真撞边：spline 在消费不足的那帧取消（`abs(delta − consumed) > 0.5`），fling 剩余速度
     *   ＝取消时刻的速度 → 余量 ≠ 0，走撞边阶跃。
     *
     * 撞边按椒盐的形状办：剩余速度定**位移阶跃**的轴向、符号与幅度（`20px/ms × |余量|`，
     * 上限 `0.14×视口高`），阶跃量与已有拖拽位移**取大者**，随后跑同一条 τ=97ms 临界阻尼
     * 弹簧、**初速为 0**（椒盐 27 条矩阵拟合 v₀≈0.00–0.29px/ms；规格 §7.4 的参考实现也是
     * 从阶跃值直接 `animateTo(0)`）。初速给剩余速度会与阶跃叠加、峰放大 2.55 倍（见下）。
     * 手指拖拽松手不走这条：抬指路径（[onPointerReleased]）已接管，本次直接返回。
     */
    override suspend fun applyToFling(
        velocity: Velocity,
        performFling: suspend (Velocity) -> Velocity
    ) {
        // 速度原样交给 performFling：惯性、吸底、翻页都不被接管；
        // 等它跑完再弹——惯性期间列表还在滚，提前弹会与它抢位置。
        // 跑道观测清零：必须在 performFling 之前，fling 一帧都还没跑。
        flingConsumedPx = Offset.Zero
        val consumed = performFling(velocity)
        // 返回值是消费量（字节码契约见 KDoc）；剩余速度自减得出。
        val remaining = velocity - consumed
        // 跑道长度＝本段 fling 内容区实际吃掉的位移；单轴 fling，两轴取大者即可对齐主轴。
        val runwayPx = maxOf(flingConsumedPx.x, flingConsumedPx.y)
        // 抬指路径（onPointerReleased）已在跑复位时不再另起一次，否则会把动画打断在半路。
        if (releasing) {
            gestureMeanValid = false
            return
        }
        // 没有越界位移、也没有剩余速度：普通惯性在列表中间跑完，什么都不用做。
        if (raw == Offset.Zero && remaining == Velocity.Zero) return
        // 撞边阶跃：只写位移，不把剩余速度再当一次弹簧初速（否则与拖拽量相加、高端破上限）。
        // 幅度按「撞边时刻的速度」取：跑道为 0 时就是入口速度，有跑道时才是剩余速度。
        val impact = impactStep(remaining, velocity, runwayPx)
        gestureMeanValid = false
        val current = if (impact.useY) displayedOffset.y else displayedOffset.x
        if (impact.px > abs(current)) {
            setDisplayed(
                if (impact.useY) {
                    Offset(displayedOffset.x, impact.px * sign(remaining.y))
                } else {
                    Offset(impact.px * sign(remaining.x), displayedOffset.y)
                }
            )
            // 阶跃也是位移：反算回 raw，下一帧的拖动才能「接着当前位移」。
            raw = inverseRubberBand(displayedOffset)
        }
        if (displayedOffset == Offset.Zero) {
            raw = Offset.Zero
            return
        }
        // 复位**不在这里 await**：applyToFling 跑在滚动容器的手势/fling 协程里，
        // 手指一按下那条协程就被取消，await 中的弹簧会连带走 `finally` 把位移归零——回弹中途
        // 再摸一下就会跳变。改到本节点自己的作用域里跑：位移一直留着，按下时
        // freezeForTouch 把当前位移反算回 raw，新的拖动得以接着走。
        // 已在跑的复位不重启（横向认领放行的回弹settling==true 时，被饥饿法空转完的
        // fling 结束会走到这里）：重启会把弹簧速度清零、曲线出现折角，续跑即可。
        if (!settling) {
            // 回弹初速必须给 0（第四十一批定案，2026-12-13）：椒盐的撞边是「阶跃 + 无初速
            // 临界阻尼释放」——规格 §7.2/§7.4 的落地就是 `Animatable` 从阶跃值 `animateTo(0)`
            // 配 `spring(dampingRatio=1, stiffness=118)`（v0=0），27 条矩阵拟合出的 v0 也只
            // 0.00–0.29px/ms。把剩余速度当 v0 会与阶跃**叠加成峰**，算术上放大 2.55 倍：
            // 阶跃 x₀=20v、v₀=v、τ=97 ⇒ 峰 `(x₀+b·t*)e^(−t*/τ)` = 51.07v（t*=80.4ms），
            // 而椒盐同速峰 20v ⇒ +155%，直接破 §5「峰值偏差 ≤10%」。
            // 「回弹速度随撞边速度变」不靠 v0 承载：临界阻尼的初始回弹速度就是 ω·x₀，
            // 阶跃随撞边速度线性变，回弹初速与回弹时长（≈τ·ln(x₀/0.5)）因此同步变。
            effectNode.launchSettle { settleSpring(Offset.Zero) }
        }
    }

    /** 撞边阶跃：主轴与幅度（像素，正数）。 */
    private class ImpactStep(val useY: Boolean, val px: Float)

    /**
     * 撞边阶跃幅度：`clamp(20px/ms · v, 0, 0.14×视口高)`，v 为**撞边时刻的速度**（px/ms，取主轴）。
     * 低于 [IMPACT_MIN_PX] 视为没撞出量（轻点、慢速收尾），给 0。
     *
     * v 的取法随「这段 fling 有没有跑道」分两支（第四十一批定案，判据见
     * [FLING_RUNWAY_MAX_MILLIS]）：
     *  - **无跑道**（贴边起手，撞边时延 < 50ms）：fling 几乎没滚就撞边，撞边速度＝**入口速度**。
     *    盐的贴边族反推 v/入口 = 0.99–1.00，与这一支同构；旧口径在这里取余量，单格 −17.2%。
     *  - **有跑道**（撞边时延 ≥ 50ms）：抬手后要跑完跑道才撞边，速度已真衰减（实测 32–99%），
     *    只有剩余速度是撞边速度；再给 [IMPACT_SPEED_FLOOR]×入口兜住被记走的那一截。
     *
     * 主轴与符号仍只按剩余速度定——那是「撞在哪一侧」的唯一真相，也是触发条件
     * （`余量 ≠ 0` 即真撞边；列表中段余量恒 0，早退在 [applyToFling] 里，不写阶跃）。
     */
    private fun impactStep(remaining: Velocity, entry: Velocity, runwayPx: Float): ImpactStep {
        val useY = abs(remaining.y) >= abs(remaining.x)
        val restSpeed = (if (useY) abs(remaining.y) else abs(remaining.x)) / 1000f
        // 剩余速度在 587 修 4 口径下已是可信量（余量 = velocity − consumed）；它随采样抖动的
        // 问题由 [IMPACT_PX_PER_MS] 的夹取与 [IMPACT_MIN_PX] 死区兜住，不回到手势均值。
        val entrySpeed = (if (useY) abs(entry.y) else abs(entry.x)) / 1000f
        // 撞边时延 = 跑道长 ÷ 入口速度（ms）：摩擦损失只跟它走，跟跑道 px 不独立。
        val latencyMs = if (entrySpeed > 0f) runwayPx / entrySpeed else 0f
        val hasRunway = runwayPx >= FLING_RUNWAY_MIN_PX && latencyMs >= FLING_RUNWAY_MAX_MILLIS
        val speed = if (hasRunway) {
            maxOf(restSpeed, IMPACT_SPEED_FLOOR * entrySpeed)
        } else {
            // 贴边：撞边速度＝入口速度，不做折扣（入口恒 ≥ 入场下限，地板在此分支不起作用）。
            entrySpeed
        }
        if (speed <= 0f) return ImpactStep(useY, 0f)
        val height = viewportHeightPx.takeIf { it > 0f } ?: displayedLimit
        val cap = (IMPACT_MAX_RATIO * height).coerceAtMost(displayedLimit)
        val target = (IMPACT_PX_PER_MS * speed).coerceIn(0f, cap)
        return ImpactStep(useY, if (target < IMPACT_MIN_PX) 0f else target)
    }

    /** 按速度分流：低于 [SPRING_MIN_SPEED] 走单指数，否则走带初速的临界阻尼弹簧。 */
    private suspend fun settleBy(velocityPxPerSecond: Offset) {
        val speed = hypot(velocityPxPerSecond.x, velocityPxPerSecond.y) / 1000f
        if (speed < SPRING_MIN_SPEED) settle() else settleSpring(velocityPxPerSecond)
    }

    /**
     * 抬指处理：速度低于 [SPRING_MIN_SPEED] 按「停住再松手」走单指数 τ=62ms；
     * 否则把速度交给临界阻尼弹簧，由初速自然产生「离手后仍往外顶一点」的过冲。
     */
    private suspend fun release(velocityPxPerSecond: Offset) {
        val ticket = ++releaseTicket
        try {
            settleBy(velocityPxPerSecond)
        } finally {
            // 期间被按下接管过（[freezeForTouch] 递增代次）就不再清标志，交给新的手势。
            if (ticket == releaseTicket) releasing = false
        }
    }

    /** 每次越界后重置看门狗；静默一段时间仍没归零就复位，兜住拿不到松手/停止回调的容器。 */
    private fun armSettleWatchdog() {
        settleJob?.cancel()
        settleJob = effectNode.launchSettleJob {
            delay(SETTLE_IDLE_MILLIS)
            settleJob = null
            // 手指还按着时不复位：位移是这次触摸的起手，归零会跳变（按下接管靠 freezeForTouch）。
            if (effectNode.isPointerTracked()) return@launchSettleJob
            settle()
        }
    }

    /** 用一次拖动位移抵掉已有越界位移；返回还要交给滚动的余量。 */
    private fun consumeOverscroll(delta: Offset): Offset {
        var nextX = raw.x
        var nextY = raw.y
        var restX = delta.x
        var restY = delta.y
        if (nextX != 0f && restX != 0f) {
            val sum = nextX + restX
            if (sum * nextX <= 0f) {
                restX = sum
                nextX = 0f
            } else {
                nextX = sum
                restX = 0f
            }
        }
        if (nextY != 0f && restY != 0f) {
            val sum = nextY + restY
            if (sum * nextY <= 0f) {
                restY = sum
                nextY = 0f
            } else {
                nextY = sum
                restY = 0f
            }
        }
        raw = Offset(nextX, nextY)
        setDisplayed(rubberBand(raw))
        return Offset(restX, restY)
    }

    /** 单指数复位：`off(t) = off₀·e^(−t/τ)`，跑到 [RETURN_ZERO_PX] 以下即归零（≈4τ）。 */
    private suspend fun settle() {
        settleJob?.cancel()
        settleJob = null
        val current = ++generation
        val start = displayedOffset
        if (start == Offset.Zero) {
            raw = Offset.Zero
            return
        }
        settling = true
        // 衰减常数 k：使动画结束时正好落到 0.5px，于是时长＝τ·k（幅值越大跑得越久，τ 不变）。
        val magnitude = maxOf(abs(start.x), abs(start.y))
        val decay = ln((magnitude / RETURN_ZERO_PX).coerceAtLeast(1.001f))
        val duration = (RETURN_TAU_MILLIS * decay).roundToInt().coerceIn(1, 2000)
        try {
            animate(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = duration,
                    easing = Easing { fraction -> 1f - exp(-decay * fraction) }
                )
            ) { fraction, _ ->
                if (current == generation) setDisplayed(start * (1f - fraction))
            }
        } finally {
            // 期间若有新的拖动接上，这里不再回写，交给拖动继续。
            if (current == generation) {
                settling = false
                raw = Offset.Zero
                setDisplayed(Offset.Zero)
            }
        }
    }

    /**
     * 带初速的临界阻尼弹簧复位（椒盐 12.8.0 实测模型）。
     *
     * 位移随时间的解析解：`x(t) = (x₀ + (v₀ + ω·x₀)·t)·e^(−ω·t)`，ω = 1/τ = 10.3rad/s。
     * 主轴（|位移|较大的轴）决定曲线，另一轴按同一比例缩放；v₀ 取该轴的速度分量并限幅。
     * 初速足够大时曲线先向外过冲（实测峰值 +16…22%、快甩 1.45–1.49×）再单调回收，
     * 峰值时刻与归零时长都由同一条曲线给出，无需再乘固定倍率。
     *
     * **起点位移为 0**（惯性撞边，位移还没产生）：上面那条曲线以 x₀ 作分母，不适用。
     * 此时按 `x(t) = v₀·t·e^(−ωt)` 从 0 起跳，峰值 `v₀/(ω·e) = 0.368·τ·v₀ ≈ 35.7·v₀`，
     * 把「位移从哪儿来」交给剩余速度，而不是凭空给一个初始位移。
     *
     * 与撞边实测（椒盐 27 条矩阵）对照：
     *  - 撞边现在**不走这条从 0 起跳的分支**：阶跃先写位移（`impactStep`），再以 v₀=0 跑本曲线，
     *    所以没事时这段只是留作兜底。下面这几行保留的是第三十八批（阶跃前）的对照口径。
     *  - 峰值上限：v₀ 限幅 ±[SPRING_SPEED_CAP]=10px/ms ⇒ 10×(97/e) = **357px**，实测上限
     *    336px（≈0.14×屏高），同一量级；位移硬上限 1.35×CAP=1822px 只是防事故兜底，
     *    正常手感（含快甩）碰不到。
     *  - 峰后形状自查（`[(t*+Δ)/t*]·e^(−ωΔ)`，t*=1/ω=97ms）：Δ=60/120/240ms ⇒
     *    0.87 / 0.65 / 0.29，实测 0.90 / 0.64 / 0.28，逐点偏差 ≤0.03，τ=97 不动。
     */
    private suspend fun settleSpring(velocityPxPerSecond: Offset) {
        settleJob?.cancel()
        settleJob = null
        val current = ++generation
        val start = displayedOffset
        // 主轴：有位移看位移，没有位移看速度（惯性撞边时位移还是 0）
        val useY = if (start != Offset.Zero) {
            abs(start.y) >= abs(start.x)
        } else {
            abs(velocityPxPerSecond.y) >= abs(velocityPxPerSecond.x)
        }
        // 初速 = 速度（px/s）原样交给弹簧，只做限幅；方向取主轴分量，反向拖动会提前回收。
        // 必须先除再限幅：若写成 `x / 1000f` 换行接 `.coerceIn`，点号会绑到字面量上（实为除以 10 且不限幅）
        val v0 = ((if (useY) velocityPxPerSecond.y else velocityPxPerSecond.x) / 1000f)
            .coerceIn(-SPRING_SPEED_CAP, SPRING_SPEED_CAP)
        val omega = 1f / SPRING_TAU_MILLIS                        // 1/ms
        val fromZero = start == Offset.Zero
          // 起点与速度均为零：没有需要复位的量
        if (fromZero && abs(v0) < SPRING_MIN_SPEED) {
            raw = Offset.Zero
            return
        }
        settling = true
        val x0 = if (useY) start.y else start.x
        try {
            if (fromZero) {
                // x(t) = v₀·t·e^(−ωt)：先向外长到峰值再衰减回 0
                // 峰值 = v₀/(ω·e)：`E` 是 Double，先转回 Float 再参与计算
                val peak = (abs(v0) / (omega * E)).toFloat()
                val duration = springZeroDurationMs(v0, omega)
                animate(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = duration.roundToInt().coerceIn(1, 3000),
                        easing = Easing { fraction ->
                            val t = fraction * duration
                            abs(v0) * t * exp(-omega * t) / peak
                        }
                    )
                ) { ratio, _ ->
                    if (current == generation) {
                        val moved = sign(v0) * peak * ratio
                        setDisplayed(if (useY) Offset(0f, moved) else Offset(moved, 0f))
                    }
                }
            } else {
                val b = v0 + omega * x0                           // px/ms
                val duration = springDurationMs(x0, b, omega)
                animate(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = duration.roundToInt().coerceIn(1, 3000),
                        easing = Easing { fraction ->
                            val t = fraction * duration
                            1f - (x0 + b * t) * exp(-omega * t) / x0
                        }
                    )
                ) { fraction, _ ->
                    if (current == generation) setDisplayed(start * (1f - fraction))
                }
            }
        } finally {
            if (current == generation) {
                settling = false
                raw = Offset.Zero
                setDisplayed(Offset.Zero)
            }
        }
    }

    /**
     * 从 0 起跳时曲线归零（≤[RETURN_ZERO_PX]）的时刻（毫秒）。
     *
     * `|v₀|·t·e^(−ωt)` 在 `t = 1/ω` 处到峰值，之后单调衰减；二分求穿过 [RETURN_ZERO_PX] 的时刻。
     */
    private fun springZeroDurationMs(v0: Float, omega: Float): Float {
        val speed = abs(v0)
        fun curve(t: Float): Float = speed * t * exp(-omega * t)
        var lo = 1f / omega
        if (curve(lo) <= RETURN_ZERO_PX) return lo
        var hi = lo * 2f
        var guard = 0
        while (hi < 8000f && curve(hi) > RETURN_ZERO_PX && guard++ < 24) hi *= 1.5f
        repeat(24) {
            val mid = (lo + hi) * 0.5f
            if (curve(mid) > RETURN_ZERO_PX) lo = mid else hi = mid
        }
        return hi
    }

    /**
     * 弹簧曲线归零（≤0.5px）或过零的时刻（毫秒）。
     *
     * 峰值之后曲线单调衰减；若初速与位移反向且足够大（`b·x₀ < 0`），会提前过零，
     * 此时以过零时刻为终点，避免动画把内容推过 0 变成反方向越界。
     */
    private fun springDurationMs(x0: Float, b: Float, omega: Float): Float {
        fun curve(t: Float): Float = (x0 + b * t) * exp(-omega * t)
        if (b * x0 < 0f) return -x0 / b
        val peak = if (b > 0f) 1f / omega - x0 / b else 0f
        var lo = maxOf(0f, peak)
        var hi = maxOf(16f, lo * 2f)
        var guard = 0
        while (hi < 8000f && abs(curve(hi)) > RETURN_ZERO_PX && guard++ < 24) hi *= 1.5f
        repeat(24) {
            val mid = (lo + hi) * 0.5f
            if (abs(curve(mid)) > RETURN_ZERO_PX) lo = mid else hi = mid
        }
        return hi
    }

    /** 位移硬上限（px）：映射渐近于 CAP，弹簧过冲也在其内；这条兜住单位/参数事故。 */
    private val displayedLimit: Float
        get() = (CAP_DP * density * MAX_OVERSHOOT_RATIO).takeIf { it > 0f }
            ?: (CAP_DP * MAX_OVERSHOOT_RATIO)

    /** 所有位移写入的唯一入口：逐轴夹到 `±1.35×CAP`。 */
    private fun setDisplayed(value: Offset) {
        val limit = displayedLimit
        displayedOffset = Offset(
            value.x.coerceIn(-limit, limit),
            value.y.coerceIn(-limit, limit)
        )
    }

    /** 位移 → 绘制：`sign(d)·CAP·(1 − e^(−|d|/LAMBDA))`，渐近饱和。 */
    private fun rubberBand(value: Offset): Offset = Offset(
        rubberBandAxis(value.x),
        rubberBandAxis(value.y)
    )

    private fun rubberBandAxis(value: Float): Float {
        if (value == 0f || density <= 0f) return 0f
        val cap = CAP_DP * density
        val lambda = LAMBDA_DP * density
        return sign(value) * cap * (1f - exp(-abs(value) / lambda))
    }

    /** 绘制位移反算累计位移，用于动画被打断与抬指加码时的衔接。 */
    private fun inverseRubberBand(value: Offset): Offset = Offset(
        inverseRubberBandAxis(value.x),
        inverseRubberBandAxis(value.y)
    )

    private fun inverseRubberBandAxis(value: Float): Float {
        if (value == 0f || density <= 0f) return 0f
        val cap = CAP_DP * density
        val lambda = LAMBDA_DP * density
        val ratio = (abs(value) / cap).coerceAtMost(0.999999f)
        return sign(value) * (-lambda * ln(1f - ratio))
    }
}

/**
 * 效果节点：把容器内容按位移平移，并记录指针是否已进入拖动。
 *
 * 平移用**图层变换**（`placeWithLayer` 的 `translationX/Y`）完成，不用 `place` 摆放：
 *  - 图层变换同时作用于绘制与指针坐标映射（`fromParentPosition` 会过一遍图层矩阵），
 *    位移状态下的点击因此落在目视位置上；`place` 只是布局位置，位移把内容推出
 *    节点测量盒之外后命中判定（`withinLayerBounds`）与父级裁剪会把它判掉，
 *    正是「超限滑动时点不动」的来源。
 *  - 只重绘、不重排：位移变化不再让整棵子树重新摆放（子节点的测量结果按同一组约束复用）。
 * 位移读的是快照状态，变化即触发本节点重新测量（约束不变，子节点不会重测）。
 */
private class RubberBandOverscrollNode(
    private val effect: RubberBandOverscrollEffect
) : Modifier.Node(), LayoutModifierNode, PointerInputModifierNode {

    private var pointerTracked = false

    /** 抬指速度自取：不依赖滚动容器的 fling 回调（列表真顶时那条回调不一定会来）。 */
    private val velocityTracker = VelocityTracker()

    /** 本次手势的按下时刻与位置：UP 时用 `净位移 ÷ 时长` 算整段平均速度。 */
    private var gestureDownUptime: Long = 0L
    private var gestureDownPosition: Offset = Offset.Zero

    /** 手势视为有效的时长下限（毫秒）：防除零，也防「两点几乎同时」被算成无限大。 */
    private val minGestureMillis: Long = 8L

    fun isPointerTracked(): Boolean = pointerTracked

    fun markPointerTracked() {
        pointerTracked = true
    }

    fun markPointerReleased() {
        pointerTracked = false
    }

    fun launchSettle(block: suspend () -> Unit) {
        coroutineScope.launch { block() }
    }

    fun launchSettleJob(block: suspend () -> Unit): Job = coroutineScope.launch { block() }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else placeable.width
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else placeable.height
        effect.onMeasured(IntSize(width, height), this)
        val offset = effect.displayedOffset
        return layout(placeable.width, placeable.height) {
            // 摆放位置固定为 0，位移交给图层：命中测试与绘制共用同一份变换
            placeable.placeWithLayer(0, 0) {
                translationX = offset.x
                translationY = offset.y
            }
        }
    }

    override fun onPointerEvent(
        pointerEvent: PointerEvent,
        pass: PointerEventPass,
        bounds: IntSize
    ) {
        if (pass != PointerEventPass.Initial) return
        val change = pointerEvent.changes.firstOrNull() ?: return
        // 批量注入（极快甩动）会把多个采样点压进一条事件的 historical 里，只喂当前位置会估不出速度。
        change.historical.forEach { snapshot ->
            velocityTracker.addPosition(snapshot.uptimeMillis, snapshot.position)
        }
        velocityTracker.addPosition(change.uptimeMillis, change.position)
        if (change.pressed) {
            // 新的一次手势：记下起点（此刻 effect 内还认为「未跟踪」）。
            if (!pointerTracked) {
                gestureDownUptime = change.uptimeMillis
                gestureDownPosition = change.position
            }
            effect.onPointer(pressed = true, position = change.position)
        } else {
            val velocity = velocityTracker.calculateVelocity()
            velocityTracker.resetTracking()
            effect.onPointerReleased(
                Offset(velocity.x, velocity.y),
                gestureMeanSpeed(change.uptimeMillis, change.position)
            )
        }
    }

    /**
     * 整段手势平均速度（px/ms，逐轴）：`(UP 位置 − DOWN 位置) ÷ (UP 时刻 − DOWN 时刻)`。
     *
     * 这就是椒盐表里的 `D/dur`——只用手势自己的两个端点，不含 `input swipe` 那段命令返回延迟，
     * 也不含 `VelocityTracker` 的加权窗口。时长夹到 ≥[minGestureMillis]；按下/抬指同一时刻返回 0。
     */
    private fun gestureMeanSpeed(upUptime: Long, upPosition: Offset): Offset {
        val span = upUptime - gestureDownUptime
        if (span <= 0L) return Offset.Zero
        val millis = span.coerceAtLeast(minGestureMillis).toFloat()
        return (upPosition - gestureDownPosition) / millis
    }

    override fun onCancelPointerInput() {
        velocityTracker.resetTracking()
        // 手势被父级取消：没有可用速度，按「不加码、直接复位」处理；撞边阶跃也回落剩余速度。
        effect.onPointerReleased(Offset.Zero, Offset.Zero)
    }
}
