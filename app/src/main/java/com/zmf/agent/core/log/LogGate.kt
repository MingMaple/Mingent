package com.zmf.agent.core.log

/**
 * 日志门控：级别闸、同模板限速与单会话预算，全部先于字符串拼接执行。
 *
 * 设计依据（`_Temp/Mingent/Scratch/第四十一批/调研/07_日志优化_权威做法与我们的方案.md`）：
 * - 级别四档对齐 OTel SeverityNumber 的 DEBUG/INFO/WARN/ERROR 段（S5），端上无 TRACE/FATAL 语义；
 * - 同模板限速对齐 zap 的采样思想（S8）与 S12 的「模板」概念：键 = tag + 归一化模板，
 *   60s 窗口内首条必写、其后只累加计数，窗口到期由下一次同模板首条带出聚合计数；
 * - WARN/ERROR 不参与限速与降级（S11：错误 0 采样）；
 * - 单会话预算：一个会话的真实证据量 ≈ 10 KB（调研 §3.3 实测），256 KB 是 25 倍余量，
 *   超限即死循环或高频重试，正是要压的场景；
 * - 地图上限 256 键，超限整表清空，防 tag 拼装泄漏（调研 4.2）。
 *
 * 本类不依赖 Android：纯 JVM 可测，[FileLog] 持有一份单例并串行调用。
 * 门控分两级：[passesLevel] 只做整数比较（调用点据此决定是否求值 lambda）；
 * [template] 在消息已拼出之后做模板限速，省的是写入字节而不是拼串。
 */
class LogGate(
    /** 时钟可注入，单测用假钟推进窗口。 */
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {

    /** 全局最低级别：release 默认 INFO，debug 默认 DEBUG；可被设置页开关覆盖（下一批接 UI）。 */
    @Volatile
    var minLevel: Lvl = Lvl.INFO

    /** 每个模板键一个窗口：起点 + 窗口内被省略的条数。 */
    private class Window {
        var start = 0L
        var suppressed = 0
    }

    private val windows = HashMap<String, Window>()

    /** 单会话已写入字节（不含 WARN/ERROR）；进程重启归零（端上会话不长驻，够用）。 */
    private val sidBytes = HashMap<String, Long>()

    /** 超预算后的 INFO 抽样计数器（1/10 抽样）。 */
    private var infoSampleCounter = 0

    /**
     * 第一级闸：只比较级别与单会话预算，不接触消息文本。
     * 调用点用 lambda 形式时，返回 false 即不调用 lambda——字符串拼接被完全跳过。
     */
    fun passesLevel(level: Lvl, sid: String): Boolean {
        if (level.ordinal < minLevel.ordinal) return false
        // 错误 0 采样：WARN/ERROR 永远放行（S11）
        if (level.ordinal >= Lvl.WARN.ordinal) return true
        if (sid.isNotEmpty() && (sidBytes[sid] ?: 0L) >= SID_BUDGET_BYTES) {
            // 超预算：DEBUG 全关，INFO 按 1/10 抽
            if (level == Lvl.DEBUG) return false
            infoSampleCounter = (infoSampleCounter + 1) % INFO_SAMPLE_DIVISOR
            return infoSampleCounter == 0
        }
        return true
    }

    /**
     * 第二级闸：同模板限速（仅 DEBUG/INFO）。
     *
     * 返回 -1 表示本行不写；返回 0 表示直接写；返回 n>0 表示先写本行并附带
     * 「同模板 n 次已省略」（上一窗口的聚合计数由本窗口首条带出）。
     */
    fun template(level: Lvl, tag: String, message: String, sid: String): Int {
        if (level.ordinal >= Lvl.WARN.ordinal) return 0
        val now = nowMs()
        val key = tag + '|' + normalize(message)
        val w = windows[key]
        if (w != null && now - w.start < WINDOW_MS) {
            w.suppressed++
            return -1
        }
        val carried = w?.suppressed ?: 0
        if (w == null) {
            if (windows.size >= MAX_KEYS) windows.clear()
            windows[key] = Window()
        }
        val fresh = windows[key]!!
        fresh.start = now
        fresh.suppressed = 0
        return carried
    }

    /** 记账单会话已写字节；由 [FileLog] 在写入成功后调用。 */
    fun onWritten(sid: String, bytes: Int) {
        if (sid.isEmpty()) return
        sidBytes[sid] = (sidBytes[sid] ?: 0L) + bytes
    }

    companion object {
        /** 同模板限速窗口（调研 4.2：60 s）。 */
        const val WINDOW_MS = 60_000L

        /** 模板键上限，超限整表清空（防 tag 拼装泄漏，调研 4.2）。 */
        const val MAX_KEYS = 256

        /** 单会话已写字节预算（调研 4.6：256 KB/sid）。 */
        const val SID_BUDGET_BYTES = 256L * 1024L

        /** 超预算后 INFO 的抽样分母（1/10，调研 4.6）。 */
        const val INFO_SAMPLE_DIVISOR = 10

        private const val TEMPLATE_MAX = 400

        /**
         * 模板归一化：数字、十六进制、双引号内内容、行内 `[sid=…]` 一律替换为 `#`，
         * 使「同一形态、不同参数」的行落在同一个键上（S12 的模板概念）。
         */
        fun normalize(raw: String): String {
            var s = if (raw.length > TEMPLATE_MAX) raw.take(TEMPLATE_MAX) else raw
            s = s.replace(Regex("\\[sid=[^\\]]*\\]"), "[sid=#]")
            s = s.replace(Regex("\"[^\"]*\""), "\"#\"")
            s = s.replace(Regex("0[xX][0-9a-fA-F]+"), "#")
            s = s.replace(Regex("\\d+"), "#")
            return s
        }
    }
}

/**
 * 日志级别（对齐 OTel 四档；端上无 TRACE/FATAL 语义，调研 4.1）。
 */
enum class Lvl {
    DEBUG,
    INFO,
    WARN,
    ERROR
}
