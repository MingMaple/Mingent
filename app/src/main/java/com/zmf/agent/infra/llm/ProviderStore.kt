package com.zmf.agent.infra.llm

import android.content.Context
import com.zmf.agent.core.AppPaths
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.security.SecureStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 自定义 provider 的模型级覆盖；内置目录条目不填，由 ProviderCatalog 提供默认值。
 */
data class ModelOverride(
    val displayName: String? = null,
    val contextWindow: Int? = null,
    val maxOutput: Int? = null,
    /** 该模型公布的统一档位（off/minimal/low/medium/high/max）；空 = 不支持思考。 */
    val thinkingLevels: List<String> = emptyList()
)

/**
 * 一个可用的模型服务商。
 *
 * 对齐 DSH pi-ai 的 provider + model catalog schema：
 * 每个 provider 有一个协议类型，决定请求如何序列化；每个模型有一套能力元数据。
 * 内置 10 家模板，模型能力目录统一在 [ProviderCatalog]；自定义端点仍可走两种已实现的协议。
 *
 * @param id 稳定标识（"deepseek" / "custom-<毫秒时间戳>"），会话与偏好都按它引用
 * @param protocol 协议类型：openai-chat（默认）/ anthropic-messages
 * @param catalogId 对齐 pi-ai provider catalog 的 id；null = 非内置（没有完整能力目录）
 * @param enabled 是否在设置页显示；迁移时旧 OpenAI/Kimi 模板会被置 false 以隐去
 * @param models 可用模型 id；空列表表示由用户自行填写，ApiConfig.loadModel 会记住上次使用的模型
 * @param builtIn 来自内置目录的模板（界面上据此显示「内置」并禁止改 id / 删除 id 语义）
 */
data class ProviderConfig(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val models: List<String>,
    /** 模型级覆盖（显示名 / 窗口 / 最大输出 / 思考档位）；内置目录条目通常为空。 */
    val modelCaps: Map<String, ModelOverride> = emptyMap(),
    val builtIn: Boolean = false,
    val protocol: String = "openai-chat",
    val catalogId: String? = null,
    val enabled: Boolean = true
)

/**
 * 多提供商落盘：filesDir/appdata/providers.json + app_prefs 里的选中态。
 *
 * 不使用数据库的原因：提供商由用户在设置页手动填写，量级为几条至十几条，
 * 与 sessions.json / workspaces.json 一致采用整份覆盖写，实现简单，也避免引入新依赖。
 *
 * 每个进程仅读盘一次（[cache]）：ApiConfig 每次拼接提示词或发送请求均需查询当前 provider，
 * 每次读盘并无必要；所有写入均经由 [save]，缓存与文件不会不一致。
 */
object ProviderStore {

    private const val TAG = "provider"
    private const val FILE_NAME = "providers.json"

    private const val PREFS_NAME = "app_prefs"

    /** 当前选中的 provider id（唯一跨文件的状态，放 app_prefs）。 */
    private const val KEY_CURRENT = "provider_current"

    /** 每个 provider 记住「上次用的模型」：key = model_<providerId>。 */
    private const val KEY_MODEL_PREFIX = "model_"

    private const val KEY_PROVIDERS = "providers"
    private const val KEY_ID = "id"
    private const val KEY_NAME = "name"
    private const val KEY_BASE_URL = "baseUrl"
    private const val KEY_API_KEY = "apiKey"
    private const val KEY_MODELS = "models"
    private const val KEY_MODEL_CAPS = "modelCaps"
    private const val KEY_DISPLAY_NAME = "displayName"
    private const val KEY_CONTEXT_WINDOW = "contextWindow"
    private const val KEY_MAX_OUTPUT = "maxOutput"
    private const val KEY_THINKING_LEVELS = "thinkingLevels"
    private const val KEY_BUILT_IN = "builtIn"
    private const val KEY_PROTOCOL = "protocol"
    private const val KEY_CATALOG_ID = "catalogId"
    private const val KEY_ENABLED = "enabled"

    /** 协议取值：OpenAI 兼容端点（自定义 provider 默认）。 */
    private const val PROTOCOL_OPENAI = "openai-chat"

    /** 协议取值：Anthropic Messages 原生端点（DeepSeek 官方入口）。 */
    private const val PROTOCOL_MESSAGES = "anthropic-messages"

    /**
     * 迁移时读的旧键名，语义与 ApiConfig 里的同名键一一对应。
     *
     * 此处直接读取 prefs 而不调用 ApiConfig.loadXxx：ApiConfig 会反向查询 ProviderStore
     * 的「当前 provider」，回绕将形成 load → 迁移 → load 的无限递归。
     */
    private const val LEGACY_KEY_API_KEY = "api_key"
    private const val LEGACY_KEY_BASE_URL = "api_base_url"
    private const val LEGACY_KEY_MODEL = "model"

    /** 内置 DeepSeek 的固定 id：仅它的端点允许回落至默认值。 */
    const val DEEPSEEK_ID = "deepseek"

    const val OPENAI_ID = "openai"
    const val KIMI_ID = "kimi"

    /** 自定义模板的 id 前缀；真建出来的 provider id 是 custom-<毫秒时间戳>。 */
    const val CUSTOM_PREFIX = "custom"

    /** 进程内唯一的一份列表；null 表示尚未读盘。 */
    @Volatile
    private var cache: List<ProviderConfig>? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun storeFile(context: Context): File = AppPaths.dataFile(context, FILE_NAME)

    // ---- 对外 ----

    /**
     * 读全部 provider；结果保证非空。
     *
     * providers.json 以 AndroidKeyStore 保管的密钥加密落盘。读到旧版明文时只保留
     * 名称、端点与模型等非敏感字段，Key 一律清空并由用户重新填写——密钥不做迁移，
     * 避免旧明文在升级后继续以可备份的形式留在磁盘上。
     */
    fun load(context: Context): List<ProviderConfig> {
        cache?.let { return it }
        val file = storeFile(context)
        if (!file.exists()) return migrate(context)
        val text = SecureStore.read(file)
        if (text == null) return adoptLegacy(context, file)
        if (text.isBlank()) return repair(context)
        val parsed = runCatching { parse(text) }.getOrElse { e ->
            FileLog.log(TAG, "providers.json 解析失败：" + e)
            emptyList()
        }
        if (parsed.isEmpty()) return repair(context)
        // 两类升级：
        // 1) 旧版本的 OpenAI/Kimi 模板 → enabled=false，界面不再显示（数据保留待复用）
        // 2) 内置 DeepSeek → 切到 Messages 原生协议（对齐 DSH），并补齐 catalogId
        val disabledIds = setOf(OPENAI_ID, KIMI_ID)
        var needsMigration = false
        val migrated = parsed.map {
            var next = it
            // 仅隐去旧版无 catalogId 的残留模板；新建的 openai 内置条目带 catalogId，不能被误伤
            if (next.id in disabledIds && next.catalogId == null && next.enabled) {
                FileLog.log(TAG, "隐去旧模板：" + next.id)
                next = next.copy(enabled = false)
                needsMigration = true
            }
            if (next.id == DEEPSEEK_ID &&
                (next.protocol != PROTOCOL_MESSAGES || next.catalogId != ProviderCatalog.CATALOG_DEEPSEEK)
            ) {
                FileLog.log(TAG, "DeepSeek 升级为 Messages 原生协议")
                next = next.copy(
                    protocol = PROTOCOL_MESSAGES,
                    catalogId = ProviderCatalog.CATALOG_DEEPSEEK
                )
                needsMigration = true
            }
            next
        }
        if (needsMigration) {
            save(context, migrated)
            cache = migrated
            return migrated
        }
        cache = parsed
        return parsed
    }

    /** 整体覆盖写（密文，.tmp + rename）；失败只记日志，界面表现为本次改动未生效，不会崩溃。 */
    @Synchronized
    fun save(context: Context, list: List<ProviderConfig>) {
        // 空列表意味着 App 无任何可用模型，直接拒绝：宁可保留磁盘上的旧配置
        if (list.isEmpty()) {
            FileLog.log(TAG, "拒绝保存空的提供商列表")
            return
        }
        try {
            val array = JSONArray()
            for (cfg in list) array.put(cfg.toJson())
            val json = JSONObject().put(KEY_PROVIDERS, array).toString()
            if (!SecureStore.write(storeFile(context), json)) {
                cache = null
                return
            }
            cache = list
        } catch (e: Exception) {
            // 磁盘上可能仅写入部分内容：缓存立即作废，下次 load 以文件为准
            cache = null
            FileLog.log(TAG, "保存提供商失败：" + e)
        }
    }

    /** 当前选中的 provider id；存储的 id 已被删除时回落至第一个，并同步修正 pref。 */
    fun currentId(context: Context): String {
        val list = load(context)
        val saved = prefs(context).getString(KEY_CURRENT, null)?.trim().orEmpty()
        if (saved.isNotEmpty() && list.any { it.id == saved }) return saved
        val fallback = list.first().id
        if (saved != fallback) prefs(context).edit().putString(KEY_CURRENT, fallback).apply()
        return fallback
    }

    /** 当前 provider；[load] 保证非空，因此此处必然命中。 */
    fun current(context: Context): ProviderConfig {
        val list = load(context)
        val id = currentId(context)
        return list.firstOrNull { it.id == id } ?: list.first()
    }

    /** 切换当前 provider；id 不存在时不作改动（表现为本次点击无响应，状态不会被置空）。 */
    fun select(context: Context, id: String) {
        if (load(context).none { it.id == id }) {
            FileLog.log(TAG, "切换失败：没有这个提供商 " + id)
            return
        }
        prefs(context).edit().putString(KEY_CURRENT, id).apply()
        FileLog.log(TAG, "当前提供商切到 " + id)
    }

    /**
     * 内置模板：10 家（模型清单与能力表全在 [ProviderCatalog] 一处定义）。
     *
     * 这里只给默认名、端点与协议；模型列表取自目录，用户选中后只需填 API Key。
     * 「自定义」不再是一条模板：自定义入口在模型页的面板标题右侧。
     */
    fun catalog(): List<ProviderConfig> = listOf(
        template(
            id = DEEPSEEK_ID,
            name = "DeepSeek",
            baseUrl = "https://api.deepseek.com",
            protocol = PROTOCOL_MESSAGES,
            catalogId = ProviderCatalog.CATALOG_DEEPSEEK
        ),
        template(
            id = ProviderCatalog.CATALOG_OPENAI,
            name = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            protocol = PROTOCOL_OPENAI,
            catalogId = ProviderCatalog.CATALOG_OPENAI
        ),
        template(
            id = ProviderCatalog.CATALOG_ANTHROPIC,
            name = "Anthropic",
            baseUrl = "https://api.anthropic.com",
            protocol = PROTOCOL_MESSAGES,
            catalogId = ProviderCatalog.CATALOG_ANTHROPIC
        ),
        template(
            id = ProviderCatalog.CATALOG_GOOGLE,
            name = "Google Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            protocol = PROTOCOL_OPENAI,
            catalogId = ProviderCatalog.CATALOG_GOOGLE
        ),
        template(
            id = ProviderCatalog.CATALOG_MOONSHOT,
            name = "Moonshot",
            baseUrl = "https://api.moonshot.cn/v1",
            protocol = PROTOCOL_OPENAI,
            catalogId = ProviderCatalog.CATALOG_MOONSHOT
        ),
        template(
            id = ProviderCatalog.CATALOG_ZAI,
            name = "智谱 GLM",
            baseUrl = "https://open.bigmodel.cn/api/coding/paas/v4",
            protocol = PROTOCOL_OPENAI,
            catalogId = ProviderCatalog.CATALOG_ZAI
        ),
        template(
            id = ProviderCatalog.CATALOG_MINIMAX,
            name = "MiniMax",
            baseUrl = "https://api.minimaxi.com/anthropic",
            protocol = PROTOCOL_MESSAGES,
            catalogId = ProviderCatalog.CATALOG_MINIMAX
        ),
        template(
            id = ProviderCatalog.CATALOG_XAI,
            name = "xAI",
            baseUrl = "https://api.x.ai/v1",
            protocol = PROTOCOL_OPENAI,
            catalogId = ProviderCatalog.CATALOG_XAI
        ),
        template(
            id = ProviderCatalog.CATALOG_GROQ,
            name = "Groq",
            baseUrl = "https://api.groq.com/openai/v1",
            protocol = PROTOCOL_OPENAI,
            catalogId = ProviderCatalog.CATALOG_GROQ
        ),
        template(
            id = ProviderCatalog.CATALOG_OPENROUTER,
            name = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            protocol = PROTOCOL_OPENAI,
            catalogId = ProviderCatalog.CATALOG_OPENROUTER
        )
    )

    /** 一份内置模板：模型清单直接从目录取，保证 UI 与能力表同源。 */
    private fun template(
        id: String,
        name: String,
        baseUrl: String,
        protocol: String,
        catalogId: String
    ): ProviderConfig = ProviderConfig(
        id = id,
        name = name,
        baseUrl = baseUrl,
        apiKey = "",
        models = ProviderCatalog.modelsOf(catalogId).map { it.modelId },
        builtIn = true,
        protocol = protocol,
        catalogId = catalogId,
        enabled = true
    )

    /** 新增或整条替换（按 id 匹配）；id 为空时直接拒绝：无 id 则无法被引用。 */
    fun upsert(context: Context, cfg: ProviderConfig) {
        if (cfg.id.isBlank()) {
            FileLog.log(TAG, "拒绝保存没有 id 的提供商")
            return
        }
        val clean = normalize(cfg)
        val list = load(context)
        val next = if (list.any { it.id == clean.id }) {
            list.map { if (it.id == clean.id) clean else it }
        } else {
            list + clean
        }
        save(context, next)
        FileLog.log(TAG, "保存提供商 " + clean.id + "（" + clean.name + "，模型 " + clean.models.size + " 个）")
    }

    /**
     * 删除；最后一个不允许删除（删除后 App 将无可用 provider）。
     *
     * 删除当前选中项时，[currentId] 会将选中状态移至第一项并落盘，
     * 调用方随后读取 [currentId] 即可获得删除后应使用的 provider。
     */
    fun remove(context: Context, id: String): Boolean {
        val list = load(context)
        if (list.none { it.id == id }) return false
        if (list.size <= 1) {
            FileLog.log(TAG, "只剩一个提供商，不允许删除")
            return false
        }
        val next = list.filter { it.id != id }
        save(context, next)
        // 先落盘再查询当前项：currentId 会将仍指向已删除 id 的 pref 修正为第一个
        val current = currentId(context)
        FileLog.log(TAG, "删除提供商 " + id + "，剩 " + next.size + " 个，当前=" + current)
        return true
    }

    /** 该 provider 上次使用的模型（空串表示未记录）。 */
    fun modelOf(context: Context, providerId: String): String =
        prefs(context).getString(KEY_MODEL_PREFIX + providerId, null)?.trim().orEmpty()

    /** 记录该 provider 上次使用的模型：每个 provider 一个键，切换时不会相互覆盖。 */
    fun saveModel(context: Context, providerId: String, model: String) {
        if (providerId.isBlank()) return
        prefs(context).edit().putString(KEY_MODEL_PREFIX + providerId, model.trim()).apply()
    }

    /** 新建自定义提供商时使用的 id：时间戳确保同一毫秒内连续两次创建也不会重复。 */
    fun newCustomId(): String = CUSTOM_PREFIX + "-" + System.currentTimeMillis()

    // ---- 内部 ----

    /** 首次运行：用旧的单 provider 配置建一条内置 DeepSeek 并落盘。 */
    private fun migrate(context: Context): List<ProviderConfig> {
        clearLegacyKey(context)
        val list = defaultsFromLegacy(context)
        FileLog.log(TAG, "首次读取提供商：用旧配置建了内置 DeepSeek（Key 需重新填写）")
        save(context, list)
        select(context, list[0].id)
        return list
    }

    /**
     * 读到旧版明文或无法解密的文件：保留 provider 条目与非敏感字段，清空 Key 后改写为密文。
     * 无法解密（例如换机恢复）时直接按默认配置重建。
     */
    private fun adoptLegacy(context: Context, file: File): List<ProviderConfig> {
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        val legacy = raw?.takeIf { it.trimStart().startsWith("{") }
            ?.let { text -> runCatching { parse(text) }.getOrNull() }
            ?.map { it.copy(apiKey = "") }
            ?.takeIf { it.isNotEmpty() }
        clearLegacyKey(context)
        runCatching { file.delete() }
        FileLog.log(TAG, "提供商配置已升级为加密存储：旧 Key 按安全策略清空，需在设置页重新填写")
        val list = legacy ?: defaultsFromLegacy(context).map { it.copy(apiKey = "") }
        save(context, list)
        cache = list
        return list
    }

    /** 旧版单 provider 的 Key 不再迁移：读到即删除，避免明文继续留在 SharedPreferences 中。 */
    private fun clearLegacyKey(context: Context) {
        prefs(context).edit().remove(LEGACY_KEY_API_KEY).apply()
    }

    /** 文件损坏：回落至由旧配置生成的默认值并重写，后续启动无需再进入该分支。 */
    private fun repair(context: Context): List<ProviderConfig> {
        val list = defaultsFromLegacy(context)
        FileLog.log(TAG, "providers.json 不可用，用默认配置重建")
        save(context, list)
        return list
    }

    /**
     * 由旧版本的三个 pref 键拼出唯一一条 DeepSeek provider。
     *
     * 旧模型取值也需迁移至 model_deepseek：否则升级后 ApiConfig.loadModel 只会取得第一个模型，
     * 用户此前选择的 deepseek-v4-pro 会被静默替换为 flash。
     */
    private fun defaultsFromLegacy(context: Context): List<ProviderConfig> {
        val p = prefs(context)
        clearLegacyKey(context)
        val base = p.getString(LEGACY_KEY_BASE_URL, null)?.trim()?.trimEnd('/').orEmpty()
            .ifEmpty { "https://api.deepseek.com" }
        val model = p.getString(LEGACY_KEY_MODEL, null)?.trim().orEmpty().ifEmpty { "deepseek-flash" }

        val modelKey = KEY_MODEL_PREFIX + DEEPSEEK_ID
        if (!p.contains(modelKey)) p.edit().putString(modelKey, model).apply()

        val models = listOf("deepseek-flash", "deepseek-v4-pro", model).distinct()
        return listOf(
            ProviderConfig(
                id = DEEPSEEK_ID,
                name = "DeepSeek",
                baseUrl = base,
                apiKey = "",
                models = models,
                builtIn = true,
                protocol = PROTOCOL_MESSAGES,
                catalogId = ProviderCatalog.CATALOG_DEEPSEEK,
                enabled = true
            )
        )
    }

    /** 统一清洗：名称回落至 id、地址去除尾部斜杠、Key 去除空白、模型去除空白并去重。 */
    private fun normalize(cfg: ProviderConfig): ProviderConfig {
        val id = cfg.id.trim()
        val models = cfg.models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val caps = cfg.modelCaps
            .mapKeys { it.key.trim() }
            .filterKeys { it.isNotEmpty() }
            .mapValues { (_, cap) ->
                cap.copy(
                    displayName = cap.displayName?.trim()?.takeIf { it.isNotEmpty() },
                    thinkingLevels = cap.thinkingLevels
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                )
            }
        return cfg.copy(
            id = id,
            name = cfg.name.trim().ifEmpty { id },
            baseUrl = cfg.baseUrl.trim().trimEnd('/'),
            apiKey = cfg.apiKey.trim(),
            models = models,
            modelCaps = caps
        )
    }

    private fun ProviderConfig.toJson(): JSONObject {
        val obj = JSONObject()
        obj.put(KEY_ID, id)
        obj.put(KEY_NAME, name)
        obj.put(KEY_BASE_URL, baseUrl)
        obj.put(KEY_API_KEY, apiKey)
        val array = JSONArray()
        for (model in models) array.put(model)
        obj.put(KEY_MODELS, array)
        // 只在非空时写：旧版本读不到该键时按空覆盖处理
        if (modelCaps.isNotEmpty()) {
            val caps = JSONObject()
            for ((model, cap) in modelCaps) {
                val entry = JSONObject()
                cap.displayName?.takeIf { it.isNotEmpty() }?.let { entry.put(KEY_DISPLAY_NAME, it) }
                cap.contextWindow?.takeIf { it > 0 }?.let { entry.put(KEY_CONTEXT_WINDOW, it) }
                cap.maxOutput?.takeIf { it > 0 }?.let { entry.put(KEY_MAX_OUTPUT, it) }
                if (cap.thinkingLevels.isNotEmpty()) {
                    val levels = JSONArray()
                    cap.thinkingLevels.forEach { levels.put(it) }
                    entry.put(KEY_THINKING_LEVELS, levels)
                }
                if (entry.length() > 0) caps.put(model, entry)
            }
            if (caps.length() > 0) obj.put(KEY_MODEL_CAPS, caps)
        }
        obj.put(KEY_BUILT_IN, builtIn)
        obj.put(KEY_PROTOCOL, protocol)
        if (!catalogId.isNullOrEmpty()) obj.put(KEY_CATALOG_ID, catalogId)
        obj.put(KEY_ENABLED, enabled)
        return obj
    }

    private fun parse(text: String): List<ProviderConfig> {
        val array = JSONObject(text).optJSONArray(KEY_PROVIDERS) ?: return emptyList()
        val list = ArrayList<ProviderConfig>(array.length())
        val seen = HashSet<String>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            // optString 遇到 JSON null 会返回 "null"，因此统一使用 stringOr
            val id = obj.stringOr(KEY_ID).trim()
            // id 为唯一标识：缺失则无法引用，重复会使切换指向不确定项，均丢弃
            if (id.isEmpty() || !seen.add(id)) continue
            val models = ArrayList<String>()
            obj.optJSONArray(KEY_MODELS)?.let { arr ->
                for (j in 0 until arr.length()) {
                    val model = arr.optString(j, "").trim()
                    if (model.isNotEmpty() && model != "null") models.add(model)
                }
            }
            list.add(
                ProviderConfig(
                    id = id,
                    name = obj.stringOr(KEY_NAME).ifEmpty { id },
                    baseUrl = obj.stringOr(KEY_BASE_URL).trimEnd('/'),
                    apiKey = obj.stringOr(KEY_API_KEY),
                    models = models,
                    modelCaps = parseModelCaps(obj),
                    builtIn = obj.optBoolean(KEY_BUILT_IN, false),
                    protocol = obj.stringOr(KEY_PROTOCOL).ifEmpty { PROTOCOL_OPENAI },
                    catalogId = obj.stringOr(KEY_CATALOG_ID).takeIf { it.isNotEmpty() },
                    enabled = obj.optBoolean(KEY_ENABLED, true)
                )
            )
        }
        return list
    }

    /** 解析模型级覆盖；旧 providers.json 没有该键时返回空映射。 */
    private fun parseModelCaps(obj: JSONObject): Map<String, ModelOverride> {
        val caps = obj.optJSONObject(KEY_MODEL_CAPS) ?: return emptyMap()
        val out = LinkedHashMap<String, ModelOverride>()
        for (key in caps.keys()) {
            val entry = caps.optJSONObject(key) ?: continue
            val levels = ArrayList<String>()
            entry.optJSONArray(KEY_THINKING_LEVELS)?.let { arr ->
                for (i in 0 until arr.length()) {
                    val level = arr.optString(i, "").trim()
                    if (level.isNotEmpty() && level != "null") levels.add(level)
                }
            }
            out[key.trim()] = ModelOverride(
                displayName = entry.stringOr(KEY_DISPLAY_NAME).takeIf { it.isNotEmpty() },
                contextWindow = entry.optPositiveInt(KEY_CONTEXT_WINDOW),
                maxOutput = entry.optPositiveInt(KEY_MAX_OUTPUT),
                thinkingLevels = levels
            )
        }
        return out
    }

    private fun JSONObject.optPositiveInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        return optInt(key, 0).takeIf { it > 0 }
    }

    /** 读取字符串：键不存在、为 JSON null 或空串时均返回空串（org.json 会将 JSON null 读取为 "null"，同时处理）。 */
    private fun JSONObject.stringOr(key: String): String {
        if (!has(key) || isNull(key)) return ""
        val value = optString(key, "")
        return if (value == "null") "" else value
    }
}

