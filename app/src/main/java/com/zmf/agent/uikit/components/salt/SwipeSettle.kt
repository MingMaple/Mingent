package com.zmf.agent.uikit.components.salt

import androidx.compose.animation.core.animate
import com.zmf.agent.uikit.theme.Motion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/*
 * progress 与左滑返回位移共用的弹簧写入器（D5 技术债收口）。
 *
 * 此前「三个写入方互斥」的规则抄了两份：SaltDrawer.SettleSlot 与 SaltFullPane.PaneSettleSlot
 * 逐行同构（cancelSettle / requestSettle / releaseTo），同一份「取消先行、代次拦截、在跑复用」
 * 的时序要在两处同步维护，改一处漏一处就会让某个容器的弹簧与手指并发写 progress。
 * 现在槽位与启动规则只有本文件一份，SaltDrawer（progress 与左滑返回各一个实例）与
 * SaltFullPane（progress 一个实例）各自实例化；「何时请求、目标取什么」的策略仍归各容器
 * （目标语义不同：抽屉是端点、左滑返回是按下时的位移），本文件不承载策略。
 */

/** 吸附协程的唯一槽位；写入时序细节见 [SettleController]。 */
internal class SettleSlot {
    var job: Job? = null
    var target = 0f

    // 旧协程被取消时可能已排入下一帧的写入，通过代次予以拦截
    var epoch = 0

    // 按下瞬间的进度与弹簧状态：用于「本次只是点击」时把让位的弹簧恢复原位
    var pressStart = 0f
    var pressWasSettling = false
}

/**
 * 一个 progress（或左滑返回位移）的弹簧写入器。
 *
 * - [cancel]：把值从弹簧交还手指，手指按下时调用；取消并递增代次，
 *   被取消协程已排入下一帧的写入随即失效。
 * - [requestSettle]：弹簧的唯一入口。同一目标正在吸附时直接复用（松手路径与
 *   LaunchedEffect(open) 会先后各请求一次相同 target；若每次均取消后重启，弹簧速度
 *   会被清零、轨迹重新起步，产生可见顿挫）；已贴边（0.001 内）时直接落定，不播弹簧。
 * - [launchSettle]：弹簧的唯一启动点，代次拦截被取消协程的尾帧写入。
 *   供目标策略不同的调用方（左滑返回的归位弹簧不做「在跑复用」）直接使用。
 *
 * 所有写入都经 [write]，读取都经 [read]：同一容器内多个实例各写各的值，互不串扰。
 */
internal class SettleController(
    private val scope: CoroutineScope,
    private val read: () -> Float,
    private val write: (Float) -> Unit,
) {
    val slot = SettleSlot()

    /** 把值从弹簧交还手指：手指按下或需要终止当前弹簧时调用。 */
    fun cancel() {
        slot.job?.cancel()
        slot.job = null
        slot.epoch++
    }

    /** 弹簧的唯一入口：同一目标正在吸附时直接复用；已贴边时直接落定。 */
    fun requestSettle(target: Float) {
        val running = slot.job?.isActive == true
        if (running) {
            if (slot.target == target) return
            slot.job?.cancel()
        } else if (abs(read() - target) < 0.001f) {
            // 已贴边时无需执行弹簧动画（每次翻页额外播放一帧并无意义）
            write(target)
            return
        }
        launchSettle(target)
    }

    /** 弹簧的唯一启动点：代次拦截被取消协程已排入下一帧的写入。 */
    fun launchSettle(target: Float) {
        slot.target = target
        val epoch = ++slot.epoch
        slot.job = scope.launch {
            animate(read(), target, animationSpec = Motion.spring()) { value, _ ->
                if (epoch == slot.epoch) {
                    write(value)
                }
            }
            if (epoch == slot.epoch) {
                write(target)
                slot.job = null
            }
        }
    }
}
