package com.zmf.agent.capability.port

import com.zmf.agent.core.model.FigureRendered
import com.zmf.agent.core.model.FigureScene

/**
 * 图示渲染端口：把已校验的场景渲染成 PNG 字节与像素尺寸。
 *
 * 实现放在组合根所引用的基础设施层（Android Canvas），capability 不引用界面层。
 * 调用方负责在 IO 线程调用并把结果写入工作区；本端口只做渲染，不读写会话与文件。
 */
interface FigureRender {

    /**
     * 渲染一个场景。
     *
     * @throws com.zmf.agent.core.model.FigureException 场景在渲染前被判定为不可绘制（如曲线无有效点）。
     * @throws Exception 渲染或 PNG 编码失败。
     */
    suspend fun render(scene: FigureScene): FigureRendered
}
