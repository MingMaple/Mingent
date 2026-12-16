package com.zmf.agent.core.store

import android.content.Context
import com.zmf.agent.core.AppPaths
import com.zmf.agent.core.log.FileLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 子智能体成员摘要索引：只存成员标题、状态、起止时间、归属、归档标记与统计摘要，不存正文。
 *
 * 正文与工具记录存放在隐藏子会话的会话事件流中，按成员 id 懒加载；本索引用于主会话面板、
 * 统计与重启恢复。文件位于 `appdata/subagents.json`，随备份数据文件一起导出导入。
 */
data class SubAgentSummary(
    val id: String,
    val sessionId: String = "",
    val parentSessionId: String = "",
    val description: String = "",
    val state: String = "running",
    val startedAt: Long = 0L,
    val finishedAt: Long = 0L,
    val archived: Boolean = false,
    val multiTurn: Boolean = false,
    val model: String = "",
    val updatedAt: Long = 0L,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cacheHitTokens: Int = 0,
    val cacheMissTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val requests: Int = 0,
    val pricedRequests: Int = 0,
    val unpricedRequests: Int = 0,
    val costCny: Double = 0.0,
    val toolCalls: Int = 0,
    val steps: Int = 0,
    val modelMillis: Long = 0L,
    val toolMillis: Long = 0L,
    val wallMs: Long = 0L,
    val turns: Int = 0,
    /** 累计计费构成八段；旧摘要为空，界面按「无明细」显示短横线。 */
    val composition: SessionComposition = SessionComposition(),
    val ttftMillis: Long = 0L,
    val ttftCount: Int = 0,
    val genMillis: Long = 0L,
    val genTokens: Int = 0,
    val reasoningMillis: Long = 0L,
    val textMillis: Long = 0L,
    val toolArgMillis: Long = 0L,
    /** 按天统计（日期 → 用量/费用/耗时），供父会话与全局范围统计读取，不加载正文。 */
    val days: Map<String, SubAgentDayStats> = emptyMap(),
    /** 最近一次上下文快照；旧数据缺省 null，界面显示「—」。 */
    val contextSnapshot: SubAgentContextSnapshot? = null
)

/** 子智能体最近一次上下文占用快照：只含摘要数字，不含正文。 */
data class SubAgentContextSnapshot(
    val windowTokens: Int = 0,
    val estimatedTokens: Int = 0,
    val systemTokens: Int = 0,
    val skillsTokens: Int = 0,
    val summaryTokens: Int = 0,
    val toolsTokens: Int = 0,
    val userTokens: Int = 0,
    val assistantTokens: Int = 0,
    val toolResultsTokens: Int = 0,
    val snapshotAt: Long = 0L
)

/** 子智能体某一天的用量、费用与耗时摘要。 */
data class SubAgentDayStats(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cacheHitTokens: Int = 0,
    val cacheMissTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val requests: Int = 0,
    val pricedRequests: Int = 0,
    val unpricedRequests: Int = 0,
    val costCny: Double = 0.0,
    val toolCalls: Int = 0,
    val modelMillis: Long = 0L,
    val toolMillis: Long = 0L
)

object SubAgentStore {

    private const val TAG = "subagent-store"
    const val FILE_NAME = "subagents.json"
    private const val KEY_ENTRIES = "entries"

    /** 摘要索引的内存修订号：每次成功写入后递增，供派生统计缓存判断是否需要重新解析。 */
    @Volatile
    private var revision: Long = 0L

    /** 当前修订号；同一进程内每次 [replaceAll] 成功写入后都会变化。 */
    fun revision(): Long = revision

    private fun file(context: Context): File = AppPaths.dataFile(context, FILE_NAME)

    @Synchronized
    fun load(context: Context): List<SubAgentSummary> {
        val f = file(context)
        if (!f.isFile || f.length() == 0L) return emptyList()
        return try {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val array = root.optJSONArray(KEY_ENTRIES) ?: return emptyList()
            val out = ArrayList<SubAgentSummary>(array.length())
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { out.add(summaryFromJson(it)) }
            }
            out
        } catch (e: Exception) {
            FileLog.log(TAG, "读取子智能体摘要失败，按空处理：" + (e.message ?: e.javaClass.simpleName))
            emptyList()
        }
    }

    @Synchronized
    fun replaceAll(context: Context, entries: List<SubAgentSummary>) {
        val root = JSONObject()
        val array = JSONArray()
        entries.forEach { array.put(summaryToJson(it)) }
        root.put(KEY_ENTRIES, array)
        val f = file(context)
        val tmp = File(f.parentFile, f.name + ".tmp")
        try {
            f.parentFile?.mkdirs()
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (f.isFile) f.delete()
            if (!tmp.renameTo(f)) {
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
            revision++
        } catch (e: Exception) {
            if (tmp.isFile) tmp.delete()
            FileLog.log(TAG, "写入子智能体摘要失败：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    fun upsert(context: Context, entry: SubAgentSummary) {
        val list = load(context).filterNot { it.id == entry.id } + entry
        replaceAll(context, list)
    }

    fun remove(context: Context, id: String) {
        val list = load(context).filterNot { it.id == id }
        replaceAll(context, list)
    }

    fun removeByParent(context: Context, parentSessionId: String) {
        val list = load(context).filterNot { it.parentSessionId == parentSessionId }
        replaceAll(context, list)
    }

    fun byParent(context: Context, parentSessionId: String): List<SubAgentSummary> =
        load(context).filter { it.parentSessionId == parentSessionId }

    fun find(context: Context, id: String): SubAgentSummary? =
        load(context).firstOrNull { it.id == id }

    internal fun summaryToJson(e: SubAgentSummary): JSONObject = JSONObject()
        .put("id", e.id)
        .put("sessionId", e.sessionId)
        .put("parentSessionId", e.parentSessionId)
        .put("description", e.description)
        .put("state", e.state)
        .put("startedAt", e.startedAt)
        .put("finishedAt", e.finishedAt)
        .put("archived", e.archived)
        .put("multiTurn", e.multiTurn)
        .put("model", e.model)
        .put("updatedAt", e.updatedAt)
        .put("promptTokens", e.promptTokens)
        .put("completionTokens", e.completionTokens)
        .put("cacheHitTokens", e.cacheHitTokens)
        .put("cacheMissTokens", e.cacheMissTokens)
        .put("cacheWriteTokens", e.cacheWriteTokens)
        .put("requests", e.requests)
        .put("pricedRequests", e.pricedRequests)
        .put("unpricedRequests", e.unpricedRequests)
        .put("costCny", e.costCny)
        .put("toolCalls", e.toolCalls)
        .put("steps", e.steps)
        .put("modelMillis", e.modelMillis)
        .put("toolMillis", e.toolMillis)
        .put("wallMs", e.wallMs)
        .put("turns", e.turns)
        .put("ttftMillis", e.ttftMillis)
        .put("ttftCount", e.ttftCount)
        .put("genMillis", e.genMillis)
        .put("genTokens", e.genTokens)
        .put("reasoningMillis", e.reasoningMillis)
        .put("textMillis", e.textMillis)
        .put("toolArgMillis", e.toolArgMillis)
        .also { obj ->
            if (!e.composition.isEmpty) {
                obj.put("composition", JSONObject()
                    .put("system", e.composition.system)
                    .put("skills", e.composition.skills)
                    .put("tools", e.composition.tools)
                    .put("user", e.composition.user)
                    .put("inject", e.composition.inject)
                    .put("assistant", e.composition.assistant)
                    .put("toolResults", e.composition.toolResults)
                    .put("output", e.composition.output))
            }
            e.contextSnapshot?.let { s ->
                obj.put("contextSnapshot", JSONObject()
                    .put("windowTokens", s.windowTokens)
                    .put("estimatedTokens", s.estimatedTokens)
                    .put("systemTokens", s.systemTokens)
                    .put("skillsTokens", s.skillsTokens)
                    .put("summaryTokens", s.summaryTokens)
                    .put("toolsTokens", s.toolsTokens)
                    .put("userTokens", s.userTokens)
                    .put("assistantTokens", s.assistantTokens)
                    .put("toolResultsTokens", s.toolResultsTokens)
                    .put("snapshotAt", s.snapshotAt))
            }
        }
        .put("days", JSONObject().also { days ->
            for ((date, d) in e.days) {
                days.put(date, JSONObject()
                    .put("promptTokens", d.promptTokens)
                    .put("completionTokens", d.completionTokens)
                    .put("cacheHitTokens", d.cacheHitTokens)
                    .put("cacheMissTokens", d.cacheMissTokens)
                    .put("cacheWriteTokens", d.cacheWriteTokens)
                    .put("requests", d.requests)
                    .put("pricedRequests", d.pricedRequests)
                    .put("unpricedRequests", d.unpricedRequests)
                    .put("costCny", d.costCny)
                    .put("toolCalls", d.toolCalls)
                    .put("modelMillis", d.modelMillis)
                    .put("toolMillis", d.toolMillis))
            }
        })

    internal fun summaryFromJson(obj: JSONObject): SubAgentSummary = SubAgentSummary(
        id = obj.optString("id", ""),
        sessionId = obj.optString("sessionId", ""),
        parentSessionId = obj.optString("parentSessionId", ""),
        description = obj.optString("description", ""),
        state = obj.optString("state", "running"),
        startedAt = obj.optLong("startedAt", 0L),
        finishedAt = obj.optLong("finishedAt", 0L),
        archived = obj.optBoolean("archived", false),
        multiTurn = obj.optBoolean("multiTurn", false),
        model = obj.optString("model", ""),
        updatedAt = obj.optLong("updatedAt", 0L),
        promptTokens = obj.optInt("promptTokens", 0),
        completionTokens = obj.optInt("completionTokens", 0),
        cacheHitTokens = obj.optInt("cacheHitTokens", 0),
        cacheMissTokens = obj.optInt("cacheMissTokens", 0),
        cacheWriteTokens = obj.optInt("cacheWriteTokens", 0),
        requests = obj.optInt("requests", 0),
        pricedRequests = obj.optInt("pricedRequests", 0),
        unpricedRequests = obj.optInt("unpricedRequests", 0),
        costCny = obj.optDouble("costCny", 0.0),
        toolCalls = obj.optInt("toolCalls", 0),
        steps = obj.optInt("steps", 0),
        modelMillis = obj.optLong("modelMillis", 0L),
        toolMillis = obj.optLong("toolMillis", 0L),
        wallMs = obj.optLong("wallMs", 0L),
        turns = obj.optInt("turns", 0),
        composition = parseComposition(obj.optJSONObject("composition")),
        ttftMillis = obj.optLong("ttftMillis", 0L),
        ttftCount = obj.optInt("ttftCount", 0),
        genMillis = obj.optLong("genMillis", 0L),
        genTokens = obj.optInt("genTokens", 0),
        reasoningMillis = obj.optLong("reasoningMillis", 0L),
        textMillis = obj.optLong("textMillis", 0L),
        toolArgMillis = obj.optLong("toolArgMillis", 0L),
        days = parseDays(obj.optJSONObject("days")),
        contextSnapshot = parseSnapshot(obj.optJSONObject("contextSnapshot"))
    )

    private fun parseComposition(obj: JSONObject?): SessionComposition {
        if (obj == null) return SessionComposition()
        return SessionComposition(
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

    private fun parseSnapshot(obj: JSONObject?): SubAgentContextSnapshot? {
        if (obj == null) return null
        return SubAgentContextSnapshot(
            windowTokens = obj.optInt("windowTokens", 0),
            estimatedTokens = obj.optInt("estimatedTokens", 0),
            systemTokens = obj.optInt("systemTokens", 0),
            skillsTokens = obj.optInt("skillsTokens", 0),
            summaryTokens = obj.optInt("summaryTokens", 0),
            toolsTokens = obj.optInt("toolsTokens", 0),
            userTokens = obj.optInt("userTokens", 0),
            assistantTokens = obj.optInt("assistantTokens", 0),
            toolResultsTokens = obj.optInt("toolResultsTokens", 0),
            snapshotAt = obj.optLong("snapshotAt", 0L)
        )
    }

    private fun parseDays(obj: JSONObject?): Map<String, SubAgentDayStats> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, SubAgentDayStats>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val date = keys.next()
            val d = obj.optJSONObject(date) ?: continue
            out[date] = SubAgentDayStats(
                promptTokens = d.optInt("promptTokens", 0),
                completionTokens = d.optInt("completionTokens", 0),
                cacheHitTokens = d.optInt("cacheHitTokens", 0),
                cacheMissTokens = d.optInt("cacheMissTokens", 0),
                cacheWriteTokens = d.optInt("cacheWriteTokens", 0),
                requests = d.optInt("requests", 0),
                pricedRequests = d.optInt("pricedRequests", 0),
                unpricedRequests = d.optInt("unpricedRequests", 0),
                costCny = d.optDouble("costCny", 0.0),
                toolCalls = d.optInt("toolCalls", 0),
                modelMillis = d.optLong("modelMillis", 0L),
                toolMillis = d.optLong("toolMillis", 0L)
            )
        }
        return out
    }
}
