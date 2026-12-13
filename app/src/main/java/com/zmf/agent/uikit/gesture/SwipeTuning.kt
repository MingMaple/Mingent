package com.zmf.agent.uikit.gesture

/*
 * 横向手势与纵向手势仲裁的全部数值参数：**全应用只有这一份**。
 *
 * 分两类，改动前先看类型：
 * - 结构性（不随取样改）：窗口化方向比、双阈值滞回、≥2 帧确认、单点仲裁、按轴认领；
 *   它们决定「判定形状」，见 HorizontalSwipe.kt 的状态机。
 * - 数值性（标 [待取样校准]）：本文件里的角度比、帧数、速度、行程比例。椒盐取样矩阵
 *   （第三十九批 B《取样方案》M0–M4）跑完后只改这里，状态机与调用点不动。
 *
 * 调用方（SaltDrawer / SaltFullPane / 后续新增页面）不得再定义同义常量：
 * 抽屉与轨迹页原先各有一套 600 / 0.35 / 0.002，两套之间曾出现过判定不一致。
 */
internal object SwipeTuning {

    /** 进入横向的方向比下限：窗口内 |Σx| / (|Σx| + |Σy|)，0.62 ≈ 51.8°。[待取样校准] */
    const val ENTER_RATIO = 0.62f

    /** 进入横向需连续满足的帧数；速度旁路命中时 1 帧即可。[待取样校准] */
    const val ENTER_FRAMES = 2

    /** 退出横向的方向比上限（滞回下沿，0.45 ≈ 42.3°；带宽 0.17 ≈ 9°）。[待取样校准] */
    const val LEAVE_RATIO = 0.45f

    /** 退出横向需连续满足的帧数，且其后还需再走一段纵向位移，见 LEAVE_EXTRA_RATIO。[待取样校准] */
    const val LEAVE_FRAMES = 3

    /** 退出横向还需补足的纵向位移，按触摸阈值取比例（1.0 = 一个 touchSlop）。[待取样校准] */
    const val LEAVE_EXTRA_SLOP = 1.0f

    /** 方向证据的时间窗：只统计最近这段时间内的位移，见 HorizontalSwipe.kt 的方向比说明。[待取样校准] */
    const val WINDOW_MS = 120L

    /** 速度旁路：横向速度达到该值且显著压倒纵向时，不等帧数确认。[待取样校准] */
    const val FAST_VELOCITY = 1200f

    /** 速度旁路的「显著压倒」判据：|vx| ≥ 该倍数 × |vy|。[待取样校准] */
    const val FAST_DOMINANCE = 2f

    /** 松手吸附：横向速度超过该值即直接到达端点（原 FLING_VELOCITY）。[待取样校准] */
    const val FLING_VELOCITY = 600f

    /** 松手吸附：速度不足时按进度吸附（原 SETTLE_THRESHOLD）。[待取样校准] */
    const val SETTLE_THRESHOLD = 0.35f

    /** 判定「本次仅为点击」的进度容差（原 TAP_SLOP_PROGRESS）。 */
    const val TAP_PROGRESS_SLOP = 0.002f

    /** 关闭态左滑返回的行程比例，乘以**运行期**面板宽。[待取样校准] */
    const val LEFT_SWIPE_TRAVEL_RATIO = 0.2f

    /** 抬起前已停住该时长即按速度 0 计，避免缓慢推至中途松手被判成甩动。 */
    const val IDLE_GAP_MS = 80L

    /** 方向证据窗口的采样容量：按 120Hz 计覆盖 2 × WINDOW_MS。 */
    const val WINDOW_CAPACITY = 32
}
