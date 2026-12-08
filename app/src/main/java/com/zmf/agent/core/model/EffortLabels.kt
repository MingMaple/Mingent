package com.zmf.agent.core.model

/**
 * 推理等级的界面标签。
 *
 * 会话面板与设置-模型页共用这一份映射：此前前者显示中文、后者显示裸接口取值，
 * 同一概念在两处呈现不同，排查时容易误读。接口取值（`low` / `high` / `max`）仍只在数据层出现。
 *
 * 思考开关本身（开启／关闭）不由本表承担，那是一个独立的开关键。
 */
object EffortLabels {

    /** 标签：首字母大写；`off` 为界面上的关闭档；无法识别的值回落默认档。 */
    fun label(effort: String): String = when (effort.trim().lowercase()) {
        SessionPreference.EFFORT_OFF -> "Off"
        "low" -> "Low"
        "high" -> "High"
        "max" -> "Max"
        else -> label(SessionPreference.EFFORT_DEFAULT)
    }
}
