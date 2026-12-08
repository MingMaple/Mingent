package com.zmf.agent.core.store

import android.content.Context
import com.zmf.agent.core.AppPaths
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.ChatMessage
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 计费构成八段：七段上下文 + 输出。
 *
 * 口径与 DSH 一致：服务端给的 prompt tokens 是真实总额，按请求视图的估算占比拆分为七段；
 * 输出直接取 completionTokens。八段合计 = 真实输入 + 输出。
 */
data class LedgerComposition(
    val system: Int = 0,
    val skills: Int = 0,
    val tools: Int = 0,
    val user: Int = 0,
    val inject: Int = 0,
    val assistant: Int = 0,
    val toolResults: Int = 0,
    val output: Int = 0
) {
    val isEmpty: Boolean
        get() = system == 0 && skills == 0 && tools == 0 && user == 0 &&
            inject == 0 && assistant == 0 && toolResults == 0 && output == 0

    val total: Int
        get() = system + skills + tools + user + inject + assistant + toolResults + output

    operator fun plus(other: LedgerComposition): LedgerComposition = LedgerComposition(
        system = system + other.system,
        skills = skills + other.skills,
        tools = tools + other.tools,
        user = user + other.user,
        inject = inject + other.inject,
        assistant = assistant + other.assistant,
        toolResults = toolResults + other.toolResults,
        output = output + other.output
    )
}

/**
 * 一份用量桶：总账与按天共用同一形状。
 *
 * 时间字段全部是毫秒；[toolCalls] 是工具调用次数，[requests] 是成功的模型请求次数。
 */
data class LedgerUsage(
    val prompt: Int = 0,
    val completion: Int = 0,
    val requests: Int = 0,
    /** 联网检索的服务端调用次数（按次计费，不计 token）。 */
    val searches: Int = 0,
    /** 用户亲手输入的轮次（不含分叉克隆与 App 代发）；只增不减，删会话也不回落。 */
    val rounds: Int = 0,
    val steps: Int = 0,
    val cacheHit: Int = 0,
    val cacheMiss: Int = 0,
    /** 对话侧缓存写入：进全局命中率分母（与 [cacheHit] / [cacheMiss] 同口径）。旧账本无此键，读取为 0。 */
    val cacheWrite: Int = 0,
    // 旁路请求的缓存写入：只备案，不进任何命中率分母（与 auxCacheHit/auxCacheMiss 同口径）
    val auxCacheWrite: Int = 0,
    /**
     * 工具旁路请求（联网检索等）的缓存命中 / 未命中。
     *
     * 全局命中率只取对话侧两条（[cacheHit] / [cacheMiss]）：旁路是一次性短前缀，
     * 混入后会把命中率稀释到不可信。总量字段（prompt / completion / requests / costCny）不受影响。
     * 旧账本无这两个键，读取为 0。
     */
    val auxCacheHit: Int = 0,
    val auxCacheMiss: Int = 0,
    val modelMs: Long = 0L,
    val toolMs: Long = 0L,
    val activeMs: Long = 0L,
    val ttftMs: Long = 0L,
    val genMs: Long = 0L,
    val reasoningMs: Long = 0L,
    val textMs: Long = 0L,
    val toolArgMs: Long = 0L,
    val genTokens: Int = 0,
    val toolCalls: Int = 0,
    /** 估算费用（人民币）；只累加已注册价目的供应商（目前 DeepSeek）。 */
    val costCny: Double = 0.0,
    val composition: LedgerComposition = LedgerComposition()
)

/**
 * 全局总账的一份只读快照：统计页直接读它，不改 [UsageLedger] 内部状态。
 *
 * 旧字段（totalPromptTokens / todayPromptTokens 等）保留为计算属性，
 * 避免调用点随新结构同步修改。
 */
data class LedgerSnapshot(
    val total: LedgerUsage = LedgerUsage(),
    val today: LedgerUsage = LedgerUsage(),
    val todayDate: String = "",
    /** 按天账本（`yyyy-MM-dd` → 当天用量），只保留最近 [UsageLedger.DAYS_KEEP] 天。 */
    val days: Map<String, LedgerUsage> = emptyMap(),
    /** 按小时账本（`yyyy-MM-dd-HH` → 该小时用量），只保留当天；供「今天」的折线使用。 */
    val hours: Map<String, LedgerUsage> = emptyMap(),
    val firstUsedAt: Long = 0L,
    val lastUsedAt: Long = 0L
) {
    val totalPromptTokens: Int get() = total.prompt
    val totalCompletionTokens: Int get() = total.completion
    val totalRequests: Int get() = total.requests
    val totalSteps: Int get() = total.steps
    val todayPromptTokens: Int get() = today.prompt
    val todayCompletionTokens: Int get() = today.completion
    val todayRequests: Int get() = today.requests

    /** 按天账本逐字段求和；`null` 表示尚未计算（由调用方缓存，避免在大循环中反复调用）。 */
    val daysSum: LedgerUsage by lazy { days.values.fold(LedgerUsage()) { acc, day -> acc.merge(day) } }

    /**
     * 历史遗留：总账里有、按天账本里没有的那部分。
     *
     * 来源是 v1 时代的累计值（迁移时只把「今日三项」放进当天桶）与已删会话的用量，
     * 它们没有可靠的日期归属。范围统计必须把它算进来，否则「全部」与「近 30 天」
     * 会给出两个互相矛盾的数字。
     */
    val legacy: LedgerUsage by lazy {
        val sum = daysSum
        LedgerUsage(
            prompt = (total.prompt - sum.prompt).coerceAtLeast(0),
            completion = (total.completion - sum.completion).coerceAtLeast(0),
            requests = (total.requests - sum.requests).coerceAtLeast(0),
            rounds = (total.rounds - sum.rounds).coerceAtLeast(0),
            steps = (total.steps - sum.steps).coerceAtLeast(0),
            cacheHit = (total.cacheHit - sum.cacheHit).coerceAtLeast(0),
            cacheMiss = (total.cacheMiss - sum.cacheMiss).coerceAtLeast(0),
            cacheWrite = (total.cacheWrite - sum.cacheWrite).coerceAtLeast(0),
            auxCacheWrite = (total.auxCacheWrite - sum.auxCacheWrite).coerceAtLeast(0),
            auxCacheHit = (total.auxCacheHit - sum.auxCacheHit).coerceAtLeast(0),
            auxCacheMiss = (total.auxCacheMiss - sum.auxCacheMiss).coerceAtLeast(0),
            modelMs = (total.modelMs - sum.modelMs).coerceAtLeast(0L),
            toolMs = (total.toolMs - sum.toolMs).coerceAtLeast(0L),
            activeMs = (total.activeMs - sum.activeMs).coerceAtLeast(0L),
            ttftMs = (total.ttftMs - sum.ttftMs).coerceAtLeast(0L),
            genMs = (total.genMs - sum.genMs).coerceAtLeast(0L),
            reasoningMs = (total.reasoningMs - sum.reasoningMs).coerceAtLeast(0L),
            textMs = (total.textMs - sum.textMs).coerceAtLeast(0L),
            toolArgMs = (total.toolArgMs - sum.toolArgMs).coerceAtLeast(0L),
            genTokens = (total.genTokens - sum.genTokens).coerceAtLeast(0),
            toolCalls = (total.toolCalls - sum.toolCalls).coerceAtLeast(0),
            costCny = (total.costCny - sum.costCny).coerceAtLeast(0.0)
            // composition 不参与差额：v1 无八段明细，凭空分摊到某一段属于伪造
        )
    }

    /** 有记录的最早一天（`yyyy-MM-dd`，轮次也算）；没记过返回空串。 */
    val firstDay: String get() = days.keys.minOrNull() ?: ""

    /**
     * 有**用量明细**的最早一天：只有轮次、没有 token/请求的那几天不算。
     *
     * 划定历史遗留的时间边界要靠它——`backfillRounds` 会把轮次铺到更早的日期上，
     * 拿 [firstDay] 判会把「只有轮次的日子」误当成已有明细，导致遗留被排除在近 7 天之外。
     */
    val firstUsageDay: String
        get() = days.entries
            .filter { it.value.prompt > 0 || it.value.requests > 0 }
            .map { it.key }
            .minOrNull() ?: ""
}

/**
 * 逐字段相加。总账、按天桶、范围求和共用同一份加法，避免某个字段漏加。
 *
 * 放在文件级（而不是 [UsageLedger] 内部）是因为 [LedgerSnapshot] 求和也要用它。
 */
internal fun LedgerUsage.merge(other: LedgerUsage): LedgerUsage = LedgerUsage(
    prompt = prompt + other.prompt,
    completion = completion + other.completion,
    requests = requests + other.requests,
    searches = searches + other.searches,
    rounds = rounds + other.rounds,
    steps = steps + other.steps,
    cacheHit = cacheHit + other.cacheHit,
    cacheMiss = cacheMiss + other.cacheMiss,
    cacheWrite = cacheWrite + other.cacheWrite,
    auxCacheWrite = auxCacheWrite + other.auxCacheWrite,
    auxCacheHit = auxCacheHit + other.auxCacheHit,
    auxCacheMiss = auxCacheMiss + other.auxCacheMiss,
    modelMs = modelMs + other.modelMs,
    toolMs = toolMs + other.toolMs,
    activeMs = activeMs + other.activeMs,
    ttftMs = ttftMs + other.ttftMs,
    genMs = genMs + other.genMs,
    reasoningMs = reasoningMs + other.reasoningMs,
    textMs = textMs + other.textMs,
    toolArgMs = toolArgMs + other.toolArgMs,
    genTokens = genTokens + other.genTokens,
    toolCalls = toolCalls + other.toolCalls,
    costCny = costCny + other.costCny,
    composition = composition + other.composition
)

/**
 * 某一天按整点拆开的用量：返回 24 个桶（0 时至 23 时）。
 *
 * 只接受 `yyyy-MM-dd-HH` 且属于 [date] 的键；其余键（其他日期、无法解析的小时）一律忽略。
 * 抽成纯函数是为了可直接单测：账本自身依赖 Android 的 Context，图表口径却必须能脱离设备验证。
 */
internal fun hourlyBucketsOf(hours: Map<String, LedgerUsage>, date: String): List<LedgerUsage> {
    val out = MutableList(24) { LedgerUsage() }
    if (date.isEmpty()) return out
    val prefix = date + "-"
    for ((key, usage) in hours) {
        if (!key.startsWith(prefix)) continue
        val hour = key.removePrefix(prefix).toIntOrNull() ?: continue
        if (hour !in 0..23) continue
        out[hour] = out[hour].merge(usage)
    }
    return out
}

/**
 * 历史遗留项是否落在该范围窗口内。
 *
 * 「历史遗留」（`total − Σdays`）没有逐日记录：窗口起点早于「第一条有明细的日期」时与它重叠，
 * 必须计入，否则「全部」与「近 30 天」会给出两个互相矛盾的数字；窗口整段落在有明细的区间内时不
 * 计入，否则今天的数字会被历史撑起来。
 *
 * 区间总量（KPI）与折线各档的摊分必须共用这一条判定：两处各判一次，一旦分叉，折线各档之和
 * 就不再等于区间总量，图上会冒出一根只属于历史的假尖峰。
 */
internal fun legacyCoversRange(allRange: Boolean, firstUsageDay: String, windowStartDate: String): Boolean =
    allRange || firstUsageDay.isEmpty() || windowStartDate < firstUsageDay

/** 逐字段相减并夹到 0：用于求「当天桶里尚未分到小时」的差额。internal 以便直接单测。 */
internal fun LedgerUsage.minusFloor(other: LedgerUsage): LedgerUsage = LedgerUsage(
    prompt = (prompt - other.prompt).coerceAtLeast(0),
    completion = (completion - other.completion).coerceAtLeast(0),
    requests = (requests - other.requests).coerceAtLeast(0),
    searches = (searches - other.searches).coerceAtLeast(0),
    rounds = (rounds - other.rounds).coerceAtLeast(0),
    steps = (steps - other.steps).coerceAtLeast(0),
    cacheHit = (cacheHit - other.cacheHit).coerceAtLeast(0),
    cacheMiss = (cacheMiss - other.cacheMiss).coerceAtLeast(0),
    cacheWrite = (cacheWrite - other.cacheWrite).coerceAtLeast(0),
    auxCacheWrite = (auxCacheWrite - other.auxCacheWrite).coerceAtLeast(0),
    auxCacheHit = (auxCacheHit - other.auxCacheHit).coerceAtLeast(0),
    auxCacheMiss = (auxCacheMiss - other.auxCacheMiss).coerceAtLeast(0),
    modelMs = (modelMs - other.modelMs).coerceAtLeast(0L),
    toolMs = (toolMs - other.toolMs).coerceAtLeast(0L),
    activeMs = (activeMs - other.activeMs).coerceAtLeast(0L),
    ttftMs = (ttftMs - other.ttftMs).coerceAtLeast(0L),
    genMs = (genMs - other.genMs).coerceAtLeast(0L),
    reasoningMs = (reasoningMs - other.reasoningMs).coerceAtLeast(0L),
    textMs = (textMs - other.textMs).coerceAtLeast(0L),
    toolArgMs = (toolArgMs - other.toolArgMs).coerceAtLeast(0L),
    genTokens = (genTokens - other.genTokens).coerceAtLeast(0),
    toolCalls = (toolCalls - other.toolCalls).coerceAtLeast(0),
    costCny = (costCny - other.costCny).coerceAtLeast(0.0)
)

/** 全字段为 0（含构成为空）。 */
private fun LedgerUsage.isZero(): Boolean =
    prompt == 0 && completion == 0 && requests == 0 && searches == 0 && rounds == 0 && steps == 0 &&
        cacheHit == 0 && cacheMiss == 0 && cacheWrite == 0 && auxCacheWrite == 0 &&
        auxCacheHit == 0 && auxCacheMiss == 0 && modelMs == 0L &&
        toolMs == 0L && activeMs == 0L &&
        ttftMs == 0L && genMs == 0L && reasoningMs == 0L && textMs == 0L && toolArgMs == 0L &&
        genTokens == 0 && toolCalls == 0 && costCny == 0.0 && composition.isEmpty

/**
 * 全局用量总账（stats.json）：**只增不减的历史总账**。
 *
 * 口径（固定，不得修改）：
 * - 删会话 / 归档 / 清工作区都**不动**这里；只有真的发生模型请求才往上加。
 * - 本会话的累计另存在 sessions.json 的会话记录里，两套账互不覆盖。
 * - 按天桶用于「近 7 天 / 近 30 天 / 范围筛选」；只保留最近 [DAYS_KEEP] 天。
 * - 按小时桶只服务「今天」的折线：与按天桶同时写，跨天后清掉旧键。
 * - `hours` 是后加的可选键，落盘版本仍为 2：旧版本读到会忽略，新版本读到缺省为空。
 *
 * 落盘格式 v2（version=2）；读到 v1 的扁平键时原样迁入 `total`，
 * 并先把旧文件复制成 `stats.json.bak`。坏文件 / 缺字段一律回落 0，绝不抛。
 */
object UsageLedger {

    private const val FILE_NAME = "stats.json"
    private const val TAG = "stats"

    /** 按天账本保留天数：覆盖 7 天、30 天与全部区间。 */
    const val DAYS_KEEP = 120

    private const val KEY_VERSION = "version"
    private const val KEY_TOTAL = "total"
    private const val KEY_DAYS = "days"
    private const val KEY_HOURS = "hours"
    private const val KEY_FIRST_USED_AT = "firstUsedAt"
    private const val KEY_LAST_USED_AT = "lastUsedAt"
    private const val KEY_COST_BACKFILLED = "costBackfilled"
    private const val KEY_ROUNDS_BACKFILLED = "roundsBackfilled"

    // v1 扁平键：仅用于只读迁移，不参与写入
    private const val KEY_TOTAL_PROMPT = "totalPromptTokens"
    private const val KEY_TOTAL_COMPLETION = "totalCompletionTokens"
    private const val KEY_TOTAL_REQUESTS = "totalRequests"
    private const val KEY_TOTAL_STEPS = "totalSteps"
    private const val KEY_TODAY_PROMPT = "todayPromptTokens"
    private const val KEY_TODAY_COMPLETION = "todayCompletionTokens"
    private const val KEY_TODAY_REQUESTS = "todayRequests"
    private const val KEY_TODAY_DATE = "todayDate"

    /** 内存里是否已经读过盘；进程重启后由 init 里的 load 置位。 */
    private var loaded = false

    private var total = LedgerUsage()
    private val days = HashMap<String, LedgerUsage>()
    /** 当天按整点拆分的用量；只保留当天，跨天后由 [trimHours] 清掉旧键。 */
    private val hours = HashMap<String, LedgerUsage>()
    private var firstUsedAt = 0L
    private var lastUsedAt = 0L
    /** 历史费用是否已从现存会话回填（只做一次）。 */
    private var costBackfilled = false
    private var roundsBackfilled = false

    /** 落盘位置：filesDir/appdata/stats.json（首次读时由 [AppPaths] 从旧位置迁过来）。 */
    private fun storeFile(context: Context): File = AppPaths.dataFile(context, FILE_NAME)

    /** "yyyy-MM-dd" 本地日期；毫秒时间戳 <= 0（从没用过）返回空串。 */
    fun dateText(millis: Long): String {
        if (millis <= 0L) return ""
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(millis))
    }

    /** "yyyy-MM-dd-HH" 本地整点；毫秒时间戳 <= 0 返回空串。 */
    fun hourText(millis: Long): String {
        if (millis <= 0L) return ""
        return SimpleDateFormat("yyyy-MM-dd-HH", Locale.US).format(Date(millis))
    }

    // ---- 对外 ----

    /**
     * 读取总账。重复调用为空操作（内存中已载入则不再次读盘），因此可安全调用。
     * 文件不存在、为空、JSON 损坏或缺少字段时一律按 0 处理，不崩溃。
     */
    @Synchronized
    fun load(context: Context) {
        if (loaded) return
        val file = storeFile(context)
        if (file.exists() && file.length() > 0L) {
            try {
                val root = JSONObject(file.readText(Charsets.UTF_8))
                val version = root.optInt(KEY_VERSION, 1)
                if (version >= 2) {
                    total = usageFromJson(root.optJSONObject(KEY_TOTAL))
                    val dayObj = root.optJSONObject(KEY_DAYS)
                    if (dayObj != null) {
                        for (key in dayObj.keys()) {
                            days[key] = usageFromJson(dayObj.optJSONObject(key))
                        }
                    }
                    val hourObj = root.optJSONObject(KEY_HOURS)
                    if (hourObj != null) {
                        for (key in hourObj.keys()) {
                            hours[key] = usageFromJson(hourObj.optJSONObject(key))
                        }
                    }
                } else {
                    // v1：先留备份，再将旧值原样迁入 total；今日三项按旧日期落到当天桶
                    backupV1(file)
                    total = LedgerUsage(
                        prompt = root.optInt(KEY_TOTAL_PROMPT, 0),
                        completion = root.optInt(KEY_TOTAL_COMPLETION, 0),
                        requests = root.optInt(KEY_TOTAL_REQUESTS, 0),
                        steps = root.optInt(KEY_TOTAL_STEPS, 0)
                    )
                    val oldDate = root.optString(KEY_TODAY_DATE, "")
                    if (oldDate.isNotEmpty()) {
                        days[oldDate] = LedgerUsage(
                            prompt = root.optInt(KEY_TODAY_PROMPT, 0),
                            completion = root.optInt(KEY_TODAY_COMPLETION, 0),
                            requests = root.optInt(KEY_TODAY_REQUESTS, 0)
                        )
                    }
                }
                firstUsedAt = root.optLong(KEY_FIRST_USED_AT, 0L)
                lastUsedAt = root.optLong(KEY_LAST_USED_AT, 0L)
                costBackfilled = root.optBoolean(KEY_COST_BACKFILLED, false)
                roundsBackfilled = root.optBoolean(KEY_ROUNDS_BACKFILLED, false)
            } catch (e: Exception) {
                FileLog.log(TAG, "读取总账失败，从 0 开始：" + e)
                clearMemory()
            }
        }
        loaded = true
        // 读盘后补齐当天缺失的分时记录：只影响本功能上线当天，见 seedHours 的注释
        seedHours(context)
    }

    /**
     * 补齐当天尚未分到小时的用量。
     *
     * 差额 = 当天桶 − 已记小时之和。分时记账上线当天，此前的用量只有按天记录；不补的话
     * 「今天」折线之和会小于当天累计，读起来像图表丢数据。差额归到当天最后一次请求所在整点
     * （无法判断时归 0 时）——位置只能近似，但此后每笔都双写，差额恒为 0，不会累积偏差。
     *
     * [load] 之外，两个一次性回填（[backfillCost]、[backfillRounds]）末尾也要再补一次：
     * 它们在读盘之后才写当天的按天桶，不补则那一天的小时桶之和会比当天桶少掉回填部分。
     */
    private fun seedHours(context: Context) {
        val now = System.currentTimeMillis()
        val today = dateText(now)
        val day = days[today] ?: return
        val recorded = hours
            .filterKeys { it.startsWith(today) }
            .values
            .fold(LedgerUsage()) { acc, usage -> acc.merge(usage) }
        val diff = day.minusFloor(recorded)
        if (diff.isZero()) return
        val fallback = hourText(lastUsedAt).takeIf { it.startsWith(today) } ?: (today + "-00")
        hours[fallback] = (hours[fallback] ?: LedgerUsage()).merge(diff)
        save(context)
    }

    /**
     * 本次启动是否还需要回填历史费用；与 [backfillCost] 的幂等闸同源。
     *
     * 存在的意义是让调用方在**构造入参之前**判断：回填的入参是全部会话的正文，
     * 已经回填过时那份列表纯属无用构造（首次启动之外每次都要白拼一遍）。
     * 只读：不改内存状态，也不写盘。
     */
    @Synchronized
    fun needsCostBackfill(context: Context): Boolean {
        load(context)
        return !costBackfilled
    }

    /**
     * 本次启动是否还需要回填历史轮次；与 [backfillRounds] 的幂等闸同源。
     *
     * 与 [needsCostBackfill] 分开的理由：两者各自落标记，进程在两次回填之间被杀时
     * 会出现「费用已回填、轮次未回填」的状态，此时只需为轮次再准备一次会话表。
     */
    @Synchronized
    fun needsRoundsBackfill(context: Context): Boolean {
        load(context)
        return !roundsBackfilled
    }

    /**
     * 一次性回填历史费用：按现存会话自己的消息（分叉克隆段不计）逐轮算钱，写进按天桶与总额。
     *
     * 这样费用像 token 总账一样持久：之后删会话不会让费用下降。
     */
    @Synchronized
    fun backfillCost(context: Context, messages: List<ChatMessage>) {
        load(context)
        if (costBackfilled) return
        var sum = 0.0
        for (message in messages) {
            val cost = UsageCost.turnCost(message) ?: continue
            sum += cost
            val date = dateText(message.createdAt)
            if (date.isNotEmpty()) {
                days[date] = (days[date] ?: LedgerUsage()).copy(
                    costCny = (days[date]?.costCny ?: 0.0) + cost,
                    requests = days[date]?.requests ?: 0
                )
            }
        }
        if (sum > 0.0) total = total.copy(costCny = total.costCny + sum)
        costBackfilled = true
        // 回填写了当天的按天桶：补一次分时，「今天」的小时桶之和才不会小于当天桶
        seedHours(context)
        save(context)
    }

    /**
     * 一次性回填历史轮次：只数现存会话自分叉边界之后、用户亲手输入的 user 消息。
     *
     * 回填后轮次计入总账，此后删除会话不会导致全局轮次回落。
     */
    @Synchronized
    fun backfillRounds(context: Context, sessions: List<ChatSession>) {
        load(context)
        if (roundsBackfilled) return
        var sum = 0
        for (session in sessions) {
            for (message in session.messages.drop(session.inheritedUsage.messages)) {
                // 与洞察页同口径：真人输入与定时任务都算一轮
                if (!message.countsAsRound) continue
                val date = dateText(message.createdAt)
                if (date.isEmpty()) continue
                days[date] = (days[date] ?: LedgerUsage()).copy(
                    rounds = (days[date]?.rounds ?: 0) + 1
                )
                sum++
            }
        }
        if (sum > 0) total = total.copy(rounds = total.rounds + sum)
        roundsBackfilled = true
        // 同 backfillCost：轮次也写当天的按天桶，补一次分时才不会与小时桶失配
        seedHours(context)
        save(context)
    }

    /** 记一次用户亲手提问：轮次只增不减，删会话不影响。 */
    @Synchronized
    fun recordRound(context: Context) {
        load(context)
        val now = System.currentTimeMillis()
        val date = dateText(now)
        total = total.copy(rounds = total.rounds + 1)
        days[date] = (days[date] ?: LedgerUsage()).copy(rounds = (days[date]?.rounds ?: 0) + 1)
        bumpHour(now, LedgerUsage(rounds = 1))
        trimDays()
        if (firstUsedAt <= 0L) firstUsedAt = now
        lastUsedAt = now
        save(context)
    }

    /**
     * 记一次请求：总账累加、当天桶累加、首次/最近使用时间跟着更新。
     *
     * @param requests 本次请求数；联网检索这类一次调用里含多条 query 的旁路请求按实际条数传
     * @param searches 本次会话侧服务端检索次数；只计次、不占 token
     * @param aux 本次是否为工具旁路请求：缓存命中 / 未命中 / 写入改记 [LedgerUsage.auxCacheHit] /
     *   [LedgerUsage.auxCacheMiss] / [LedgerUsage.auxCacheWrite]，不进全局命中率的分母。总量字段的写法不变
     */
    @Synchronized
    fun record(
        context: Context,
        promptTokens: Int,
        completionTokens: Int,
        cacheHitTokens: Int,
        cacheMissTokens: Int,
        composition: LedgerComposition = LedgerComposition(),
        costCny: Double = 0.0,
        requests: Int = 1,
        searches: Int = 0,
        aux: Boolean = false,
        cacheWriteTokens: Int = 0
    ) {
        load(context)
        val now = System.currentTimeMillis()
        val date = dateText(now)
        val add = LedgerUsage(
            prompt = promptTokens,
            completion = completionTokens,
            requests = requests.coerceAtLeast(0),
            searches = searches.coerceAtLeast(0),
            cacheHit = if (aux) 0 else cacheHitTokens,
            cacheMiss = if (aux) 0 else cacheMissTokens,
            cacheWrite = if (aux) 0 else cacheWriteTokens,
            auxCacheWrite = if (aux) cacheWriteTokens else 0,
            auxCacheHit = if (aux) cacheHitTokens else 0,
            auxCacheMiss = if (aux) cacheMissTokens else 0,
            costCny = costCny,
            composition = composition
        )
        total = total.merge(add)
        days[date] = (days[date] ?: LedgerUsage()).merge(add)
        bumpHour(now, add)
        trimDays()
        if (firstUsedAt <= 0L) firstUsedAt = now
        lastUsedAt = now
        save(context)
    }

    /** 记一次回复的时间账：模型/工具/活跃/六段细分 + 工具调用次数。 */
    @Synchronized
    fun recordTiming(
        context: Context,
        modelMs: Long,
        toolMs: Long,
        activeMs: Long,
        ttftMs: Long,
        genMs: Long,
        reasoningMs: Long,
        textMs: Long,
        toolArgMs: Long,
        genTokens: Int,
        toolCalls: Int
    ) {
        load(context)
        val now = System.currentTimeMillis()
        val date = dateText(now)
        val add = LedgerUsage(
            modelMs = modelMs,
            toolMs = toolMs,
            activeMs = activeMs,
            ttftMs = ttftMs,
            genMs = genMs,
            reasoningMs = reasoningMs,
            textMs = textMs,
            toolArgMs = toolArgMs,
            genTokens = genTokens,
            toolCalls = toolCalls
        )
        total = total.merge(add)
        days[date] = (days[date] ?: LedgerUsage()).merge(add)
        bumpHour(now, add)
        trimDays()
        lastUsedAt = now
        save(context)
    }

    /** 加步数：由调用方在每次回复结束时加**一次**（onRound 里加会重复计）。 */
    @Synchronized
    fun addSteps(context: Context, count: Int) {
        if (count <= 0) return
        load(context)
        val now = System.currentTimeMillis()
        val date = dateText(now)
        total = total.copy(steps = total.steps + count)
        days[date] = (days[date] ?: LedgerUsage()).copy(steps = (days[date]?.steps ?: 0) + count)
        bumpHour(now, LedgerUsage(steps = count))
        trimDays()
        save(context)
    }

    /** 当前值快照；load 之后才有效（ChatViewModel init 里已经读过一次）。 */
    @Synchronized
    fun snapshot(): LedgerSnapshot {
        val todayKey = dateText(System.currentTimeMillis())
        return LedgerSnapshot(
            total = total,
            today = days[todayKey] ?: LedgerUsage(),
            todayDate = todayKey,
            days = HashMap(days),
            hours = HashMap(hours),
            firstUsedAt = firstUsedAt,
            lastUsedAt = lastUsedAt
        )
    }

    // ---- 内部 ----

    private fun trimDays() {
        if (days.size <= DAYS_KEEP) return
        val drop = days.keys.sorted().take(days.size - DAYS_KEEP)
        for (key in drop) days.remove(key)
    }

    /**
     * 把一笔用量同时记进所在整点。
     *
     * 按天桶与按小时桶必须一起写：只写一个会让「今天」的折线与当天累计对不上，
     * 而两者在页面上是同一张卡片里并排给出的。
     */
    private fun bumpHour(now: Long, add: LedgerUsage) {
        val key = hourText(now)
        if (key.isEmpty()) return
        hours[key] = (hours[key] ?: LedgerUsage()).merge(add)
        trimHours()
    }

    /** 折线只画当天，旧小时没有用途；留着会让 stats.json 逐日变大。 */
    private fun trimHours() {
        if (hours.isEmpty()) return
        val today = dateText(System.currentTimeMillis())
        if (hours.keys.all { it.startsWith(today) }) return
        hours.keys.retainAll { it.startsWith(today) }
    }

    private fun backupV1(file: File) {
        try {
            val bak = File(file.parentFile, FILE_NAME + ".bak")
            if (!bak.exists()) file.copyTo(bak, overwrite = true)
        } catch (e: Exception) {
            FileLog.log(TAG, "总账 v1 备份失败（不影响读取）：" + e)
        }
    }

    private fun clearMemory() {
        total = LedgerUsage()
        days.clear()
        hours.clear()
        firstUsedAt = 0L
        lastUsedAt = 0L
    }

    /** 整体覆盖写；先写 .tmp 再 rename，失败时退化为直接覆盖，不抛出异常。 */
    @Synchronized
    private fun save(context: Context) {
        try {
            val root = JSONObject()
            root.put(KEY_VERSION, 2)
            root.put(KEY_TOTAL, usageToJson(total))
            val dayObj = JSONObject()
            for ((key, usage) in days) dayObj.put(key, usageToJson(usage))
            root.put(KEY_DAYS, dayObj)
            val hourObj = JSONObject()
            for ((key, usage) in hours) hourObj.put(key, usageToJson(usage))
            root.put(KEY_HOURS, hourObj)
            root.put(KEY_FIRST_USED_AT, firstUsedAt)
            root.put(KEY_LAST_USED_AT, lastUsedAt)
            root.put(KEY_COST_BACKFILLED, costBackfilled)
            root.put(KEY_ROUNDS_BACKFILLED, roundsBackfilled)

            val file = storeFile(context)
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, FILE_NAME + ".tmp")
            temp.writeText(root.toString(), Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                temp.delete()
            }
        } catch (e: Exception) {
            FileLog.log(TAG, "保存总账失败：" + e)
        }
    }

    // internal 以便直接单测（JSON 落盘 / 旧账缺键的读取口径）
    internal fun usageToJson(usage: LedgerUsage): JSONObject = JSONObject().apply {
        put("prompt", usage.prompt)
        put("completion", usage.completion)
        put("requests", usage.requests)
        put("searches", usage.searches)
        put("rounds", usage.rounds)
        put("steps", usage.steps)
        put("cacheHit", usage.cacheHit)
        put("cacheMiss", usage.cacheMiss)
        if (usage.cacheWrite != 0) put("cacheWrite", usage.cacheWrite)
        if (usage.auxCacheWrite != 0) put("auxCacheWrite", usage.auxCacheWrite)
        if (usage.auxCacheHit != 0) put("auxCacheHit", usage.auxCacheHit)
        if (usage.auxCacheMiss != 0) put("auxCacheMiss", usage.auxCacheMiss)
        put("modelMs", usage.modelMs)
        put("toolMs", usage.toolMs)
        put("activeMs", usage.activeMs)
        put("ttftMs", usage.ttftMs)
        put("genMs", usage.genMs)
        put("reasoningMs", usage.reasoningMs)
        put("textMs", usage.textMs)
        put("toolArgMs", usage.toolArgMs)
        put("genTokens", usage.genTokens)
        put("toolCalls", usage.toolCalls)
        put("costCny", usage.costCny)
        if (!usage.composition.isEmpty) {
            put("composition", compositionToJson(usage.composition))
        }
    }

    internal fun usageFromJson(obj: JSONObject?): LedgerUsage {
        if (obj == null) return LedgerUsage()
        return LedgerUsage(
            prompt = obj.optInt("prompt", 0),
            completion = obj.optInt("completion", 0),
            requests = obj.optInt("requests", 0),
            searches = obj.optInt("searches", 0),
            rounds = obj.optInt("rounds", 0),
            steps = obj.optInt("steps", 0),
            cacheHit = obj.optInt("cacheHit", 0),
            cacheMiss = obj.optInt("cacheMiss", 0),
            cacheWrite = obj.optInt("cacheWrite", 0),
            auxCacheWrite = obj.optInt("auxCacheWrite", 0),
            auxCacheHit = obj.optInt("auxCacheHit", 0),
            auxCacheMiss = obj.optInt("auxCacheMiss", 0),
            modelMs = obj.optLong("modelMs", 0L),
            toolMs = obj.optLong("toolMs", 0L),
            activeMs = obj.optLong("activeMs", 0L),
            ttftMs = obj.optLong("ttftMs", 0L),
            genMs = obj.optLong("genMs", 0L),
            reasoningMs = obj.optLong("reasoningMs", 0L),
            textMs = obj.optLong("textMs", 0L),
            toolArgMs = obj.optLong("toolArgMs", 0L),
            genTokens = obj.optInt("genTokens", 0),
            toolCalls = obj.optInt("toolCalls", 0),
            costCny = obj.optDouble("costCny", 0.0),
            composition = compositionFromJson(obj.optJSONObject("composition"))
        )
    }

    private fun compositionToJson(c: LedgerComposition): JSONObject = JSONObject().apply {
        put("system", c.system)
        put("skills", c.skills)
        put("tools", c.tools)
        put("user", c.user)
        put("inject", c.inject)
        put("assistant", c.assistant)
        put("toolResults", c.toolResults)
        put("output", c.output)
    }

    private fun compositionFromJson(obj: JSONObject?): LedgerComposition {
        if (obj == null) return LedgerComposition()
        return LedgerComposition(
            system = obj.optInt("system", 0),
            skills = obj.optInt("skills", 0),
            tools = obj.optInt("tools", 0),
            user = obj.optInt("user", 0),
            inject = obj.optInt("inject", 0),
            assistant = obj.optInt("assistant", 0),
            toolResults = obj.optInt("toolResults", 0),
            output = obj.optInt("output", 0)
        )
    }
}
