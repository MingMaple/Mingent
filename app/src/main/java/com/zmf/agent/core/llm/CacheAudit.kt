package com.zmf.agent.core.llm

/**
 * 缓存未命中归因：只观测，不参与请求组装、不落盘。
 *
 * 口径对齐 DSH `core/cache-stats.js`：
 * - 噪声底 [NOISE_FLOOR_TOKENS]：未命中不超过它视为前缀抖动，不告警；
 * - 空闲阈值 [CACHE_TTL_MS]：距上一次请求超过该时长，服务端缓存可能已过期；
 * - 未命中量公式 = `min(上一轮输入, 本轮输入) - 本轮缓存读取`（负数归零）。
 *
 * 与 DSH 的关键差异：DSH 不识别「请求前缀本身被改写/缩短」的情况（它的历史只读、
 * 附件以 attachmentId 持久化），而我们的人为裁剪（压缩只进摘要、工具输出折叠）会让
 * 本轮请求比上一轮短。此时服务端缓存还活着，但上一轮独有的那一段不可能被本轮命中，
 * 为此额外增加 `PREFIX_CHANGED` 原因。
 *
 * 注意：APP 重启后历史消息的 `imageDataUrls` 丢失**本身**不会使前缀失效——发送前会按
 * 落盘路径重新编码，同一份文件得到同一字节；真正失效只发生在工作区副本缺件（或被替换）时，
 * 而这种情况已由发送前预检显式拦截，不会静默改变请求前缀。
 *
 * 判定优先级固定（同一次归因只报最可能的一个原因）：
 * `FIRST_TURN` → 无输入 / 从未上报缓存（`UNKNOWN`）→ `NOISE` → `MODEL_CHANGED` →
 * `PREFIX_CHANGED` → `IDLE_TTL` → `UNKNOWN`。
 * - 「换模型」是确定性失效，必须排在「前缀变化」之前：换模型与前缀缩短同时发生时不得被掩蔽；
 * - 「请求前缀变化」作为兜底：APP 重启/压缩时高频出现，但它只是推断，模型明确变了就不再猜；
 * - 「空闲超时」是概率性推测，排在最后；
 * - 模型比较两侧均取 `substringAfterLast('/')`，[Input.prevModel] 为 null 视为未变。
 *
 * 本对象位于 core 层：纯 Kotlin，不依赖 Android / Compose / 网络。
 */
object CacheAudit {

    /** 未命中不超过该 token 数时视为噪声（与 DSH 的 NOISE_FLOOR_TOKENS 一致）。 */
    const val NOISE_FLOOR_TOKENS = 1024

    /**
     * 本轮 prompt 比上一轮短超过该比例时视为「前缀被改写」。
     *
     * 正常追加一轮对话只会让 prompt 递增（至少多一条 user + 一条 assistant 的增量）；
     * 比例阈值比固定 token 阈值更稳：长会话里丢 100 tokens 是噪声、短会话里丢 10000 是截断。
     */
    private const val PREFIX_SHRINK_RATIO = 0.90f

    /** 距上一次请求超过该时长，服务端缓存可能已过期（与 DSH 的 CACHE_TTL_MS 一致）。 */
    const val CACHE_TTL_MS = 5 * 60 * 1000L

    /** 未命中的最可能原因。 */
    enum class Reason {
        /** 无上一轮参照（会话首轮、上下文重置）。 */
        FIRST_TURN,

        /** 未命中量在噪声底以内，可能是前缀抖动或服务端统计误差。 */
        NOISE,

        /** 请求前缀本身被改写或缩短（APP 重启导致历史图片丢失、压缩、工具输出折叠等）。 */
        PREFIX_CHANGED,

        /** 模型已更换，服务端缓存天然不共享。 */
        MODEL_CHANGED,

        /** 距上一轮请求已超过缓存 TTL。 */
        IDLE_TTL,

        /** 无输入、服务商从未上报缓存字段，或以上原因均不成立。 */
        UNKNOWN
    }

    /**
     * 一次请求的归因输入。
     *
     * [prevPromptTokens] 为 null 表示没有任何上一轮参照；[prevReportedCache] 表示该服务商
     * 此前是否上报过缓存字段（从未上报时无从判断缓存行为）。
     */
    data class Input(
        val prevPromptTokens: Int?,
        val prevModel: String?,
        val prevReportedCache: Boolean,
        val promptTokens: Int,
        val cacheReadTokens: Int,
        val cacheWriteTokens: Int,
        val idleMillis: Long?,
        val model: String
    )

    /** 归因结果：[missTokens] 为本轮本应命中却未命中的输入 token 数，[reason] 为最可能原因。 */
    data class Result(val missTokens: Int, val reason: Reason)

    /** 按固定优先级给出归因；只读入参，无副作用。 */
    fun audit(input: Input): Result {
        // 首轮（或上下文重置后）没有参照，DSH 同样不计未命中
        val prevPrompt = input.prevPromptTokens
            ?: return Result(missTokens = 0, reason = Reason.FIRST_TURN)

        // 没有输入或没有可比对的上一轮输入，无法计算未命中
        if (input.promptTokens <= 0 || prevPrompt <= 0) {
            return Result(missTokens = 0, reason = Reason.UNKNOWN)
        }

        // 服务商从未上报缓存字段且本轮也没有缓存活动：不能把「未上报」当成「未命中」
        if (input.cacheReadTokens <= 0 && input.cacheWriteTokens <= 0 && !input.prevReportedCache) {
            return Result(missTokens = 0, reason = Reason.UNKNOWN)
        }

        val miss = (minOf(prevPrompt, input.promptTokens) - input.cacheReadTokens).coerceAtLeast(0)
        // 噪声底以内不视为异常，避免前缀几十个 token 的抖动引发误报
        if (miss <= NOISE_FLOOR_TOKENS) return Result(missTokens = miss, reason = Reason.NOISE)

        // 换模型是确定性失效，必须排在「前缀缩短」之前：两者同时发生时不得被前缀变化掩蔽
        val prevModel = input.prevModel
        if (prevModel != null && shortModel(prevModel) != shortModel(input.model)) {
            return Result(missTokens = miss, reason = Reason.MODEL_CHANGED)
        }

        // 本轮请求比上一轮显著缩短：前缀被改写（图片丢失、压缩、工具输出折叠等）。
        // 此时服务端缓存还活着、但上一轮独有的那段不可能被命中，不属于 TTL。
        if (input.promptTokens < prevPrompt * PREFIX_SHRINK_RATIO) {
            return Result(missTokens = miss, reason = Reason.PREFIX_CHANGED)
        }

        val idle = input.idleMillis
        if (idle != null && idle >= CACHE_TTL_MS) {
            return Result(missTokens = miss, reason = Reason.IDLE_TTL)
        }

        return Result(missTokens = miss, reason = Reason.UNKNOWN)
    }

    /** 模型标识可能带 `provider/` 前缀，只比较最后一段。 */
    private fun shortModel(model: String): String = model.substringAfterLast('/')
}
