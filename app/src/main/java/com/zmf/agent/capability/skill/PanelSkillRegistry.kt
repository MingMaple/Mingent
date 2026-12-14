package com.zmf.agent.capability.skill

/**
 * 面板 SKILL 注册通道：会话输入区的加号面板「指令」段按**注册顺序**展示已注册的技能指令。
 *
 * 数据来源是 `core/store/SkillStore` 的目录扫描（ChatViewModel 在重扫后整表重建，顺序沿用扫描序）；
 * 运行期来源也可经 [register] 直接注册。顺序只按注册先后，不做名字排序——排序口径只留在
 * SkillStore 一处，本通道原样保存，避免两处排序漂移。
 *
 * 纯内存、无 Android 依赖：单测可直接注册假 skill 验证注册序（面板行计划读同一份顺序）。
 */
object PanelSkillRegistry {

    private val names = mutableListOf<String>()

    /** 已注册的技能指令名，顺序＝注册顺序。 */
    val registered: List<String> get() = names.toList()

    /** 注册一个技能指令；重复注册不改变既有位置。 */
    fun register(name: String) {
        if (!names.contains(name)) names.add(name)
    }

    /** 注销一个技能指令；不存在时静默返回。 */
    fun unregister(name: String) {
        names.remove(name)
    }

    /** 用一份名单整表重建，顺序即给定顺序；目录扫描后同步用，避免残留已删除的技能。 */
    fun replaceAll(names: List<String>) {
        this.names.clear()
        this.names.addAll(names)
    }

    /** 清空全部注册。 */
    fun clear() {
        names.clear()
    }
}
