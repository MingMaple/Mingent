package com.zmf.agent.core.model

/** 模型发起的一次工具调用：[arguments] 是模型给出的原始 JSON 字符串，由执行层再解析。 */
data class ToolCall(
    val id: String,
    val name: String,
    val arguments: String
)

/** 唤醒来源：用户手动发送。 */
const val ORIGIN_USER = "user"

/** 唤醒来源：定时任务在后台代发。 */
const val ORIGIN_SCHEDULE = "schedule"

/** 唤醒来源：后台任务结算通知。只给模型读，界面不渲染成用户气泡。 */
const val ORIGIN_JOB = "job"

/** 唤醒来源：其他会话经助手工具 peer 投递。与 [ORIGIN_SCHEDULE] 不同，不计入轮次。 */
const val ORIGIN_PEER = "peer"

/**
 * 唤醒来源：子智能体结论的系统转交通知（D2）。
 *
 * 与 [ORIGIN_JOB] 同型：界面按「子智能体结论回传」触发行展示，不画成用户气泡，
 * 也不计入轮次；通知正文以固定抬头开头，模型据此识别「这是转交的结论，不是用户发言」。
 */
const val ORIGIN_SUBAGENT = "subagent"

/**
 * 唤醒来源：P32 的崩溃恢复中断标记。进程被杀时未收尾的回合，重启后由恢复路径补一条
 * 合成 closer（DSH 口径：补一致，不续执行）；正文告知模型「未结算的工具结果未知，只重试
 * 只读或幂等操作」。界面按触发行展示，不计入轮次。
 */
const val ORIGIN_RECOVERY = "recovery"

/**
 * 唤醒来源：工具结果里的图片回填（`read_image` 一类）。
 *
 * 这条消息**不是用户发言**，也不是工具结果的第二份呈现：它只承担「把图片交给模型」这一件事
 * （OpenAI 兼容端点的 tool 消息只能放文本，图片必须挂在 user 消息上）。
 *
 * 界面口径与 DSH 的 `tool.call.images` 一致：图片画在**工具卡内部**（缩略图附件行），
 * 这条回填消息本身不画气泡、不画触发行，因此同一条结果在会话里只出现一次、且位于该工具的输出流内。
 * 正文固定以 [TOOL_IMAGE_NOTICE_PREFIX] 开头，旧数据没有 origin 时界面按抬头识别。
 */
const val ORIGIN_TOOL_IMAGE = "tool_image"

/** 图片回填消息的固定抬头（`[图片] 工具 <name> 返回的图片`），界面与模型共用同一份口径。 */
const val TOOL_IMAGE_NOTICE_PREFIX = "[图片] 工具 "

/**
 * 用户中止回合时补写的合成工具结果里的内部原因：调用已派发（开始执行）但没有返回。
 *
 * 与 [ABORTED_BEFORE_DISPATCH] 一起作为可检索的内部标识写在结果正文里；
 * 模型据此区分「副作用可能已经发生」与「根本没有执行」。
 */
const val ABORTED_IN_FLIGHT = "ABORTED_IN_FLIGHT"

/** 用户中止回合时补写的合成工具结果里的内部原因：调用尚未派发（未开始执行）。 */
const val ABORTED_BEFORE_DISPATCH = "ABORTED_BEFORE_DISPATCH"

/**
 * 一条图片消息的内容指纹：随会话落盘，用于发送前校验缺件与替换。
 *
 * 只记校验所需的最小信息，不存图片字节：[sha256] 识别内容是否被替换，
 * [bytes] 提供无需读盘的快速比对，[width] / [height] 便于排查尺寸异常。
 */
data class ImageMeta(
    /** 工作区相对路径，与 [ChatMessage.images] 中的条目对应。 */
    val path: String,
    val sha256: String,
    val width: Int,
    val height: Int,
    val bytes: Long
)

/**
 * 会话里的一条消息，user / assistant / tool / system 四种角色共用。
 *
 * 字段即落盘格式（[imageDataUrls] 这类请求期数据例外，见各自说明），
 * 各字段的取值口径直接决定请求前缀是否与上一轮逐字节一致。
 */
data class ChatMessage(
    val role: String,                 // user / assistant / tool / system
    val content: String = "",
    val reasoningContent: String? = null,
    /**
     * 思考块签名（Anthropic Messages 协议回放用）；OpenAI 兼容端点恒为 null。
     *
     * 与 [reasoningContent] 成对落盘：缺少签名时回放思考块会被服务端拒绝，
     * 所以它必须随会话持久化，不能只存在于内存。
     */
    val reasoningSignature: String? = null,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    /**
     * 这条工具结果是否成功；null = 未记录（非工具消息、旧版本落盘、或结果未知）。
     *
     * 存在的理由：产物卡要判断「这个文件真的写成功了吗」。若改为匹配工具回执文案，
     * 回执措辞一改，卡片就会静默消失，且不会有任何编译期提示。
     */
    val toolOk: Boolean? = null,
    /**
     * 这条消息附带的图片：**工作区相对路径**（如 uploads/img-1700000000000-1.jpg），随会话持久化。
     *
     * 仅存路径而不存图片本身：图片已是工作区中的真实文件，工具（read_file 等）与界面均可按路径读取；
     * 将 base64 写入 sessions.json 会使会话文件增大到数十 MB。
     */
    val images: List<String> = emptyList(),
    /**
     * 请求期临时数据：[images] 对应的 base64 data URL（data:image/jpeg;base64,...）。
     *
     * **不持久化**（SessionStore 只写 [images]）：每次发请求前按路径现读现编码，请求结束即可丢弃。
     * 之所以不直接复用 [images]：模型接口要的是 data URL，而磁盘上只有文件，
     * 编码结果只对「这一次请求」有意义，存下来只会让落盘文件无谓变大。
     */
    val imageDataUrls: List<String> = emptyList(),
    /**
     * [images] 的内容指纹（sha256 / 尺寸 / 字节数），随会话落盘。
     *
     * 发送前据此判断工作区副本是否缺失或被替换；旧会话没有该字段，读取为空列表，
     * 此时只做存在性校验。
     */
    val imageMeta: List<ImageMeta> = emptyList(),
    /**
     * 已被卸载的图片路径：**随会话落盘**，表示这些图不再随请求传输，改为模型可见的占位文本。
     *
     * 卸载是持久决策（对齐 DSH 的 `IMAGE_OFFLOAD_REQUIRED` + 历史标记）：一旦某张图因
     * 请求体超出内联预算被卸载，后续每轮都不再尝试发送它。这样前缀不会因重新计算而回退，
     * 也避免每轮重复读盘编码；代价是图片一旦卸载就不会自动恢复。
     */
    val imageOffload: List<String> = emptyList(),
    /**
     * 本回合由 present 声明并通过校验的产物；[ProducedArtifact.path] 为工作区相对路径或绝对路径。
     *
     * 与 [images] 不同：产物涵盖图片、视频、文档等全部媒体，只有显式调用 present 才会记录；
     * 界面据此显示气泡后缀与预览入口。
     */
    val produced: List<ProducedArtifact> = emptyList(),
    /**
     * 这一轮问上去的输入 tokens。
     *
     * 仅写在**本轮最后一条** assistant 消息上：一轮中每次工具调用后都会再次请求模型，
     * 中间几条 assistant 仅代表某一步，将用量分摊到每条气泡会产生多行显示。
     * 默认 0 表示该消息无用量（历史会话读回时同样为 0），界面据此决定是否显示胶囊标识。
     */
    val promptTokens: Int = 0,
    /** 这一轮收下来的输出 tokens；口径同 [promptTokens]。 */
    val completionTokens: Int = 0,
    /**
     * 这一轮输入里命中提示词缓存的 tokens；口径同 [promptTokens]（只写在最后一条 assistant 上）。
     *
     * 单条消息单独存储一份，用于「本轮用量」面板：面板需拆分为未缓存输入与缓存读取两行，
     * 仅会话级累计值不足；用户关注的是**本轮**花费与命中量。
     */
    val cachedTokens: Int = 0,
    /**
     * 服务端这一次到底报没报缓存字段。
     *
     * false 时面板的「缓存命中」显示「—」：若显示 0%，用户会误以为从未命中缓存，
     * 实际只是该服务商未提供该项。
     */
    val usageCacheReported: Boolean = false,
    /** 未缓存输入（服务商口径已归一化）：面板的「未缓存输入」行即取此值。 */
    val uncachedInputTokens: Int = 0,
    /** 写入缓存的 tokens；null = 这家服务商没有这一项，面板上不显示这一行。 */
    val cacheWriteTokens: Int? = null,
    /** 输出里的推理 tokens；null = 不报，面板上不显示括号里那句。 */
    val reasoningTokens: Int? = null,
    /**
     * 本轮的「提供方/模型」（形如 `deepseek/deepseek-flash`，用量面板据此显示）。
     *
     * 写入后即固定：此后切换模型，查看历史时面板仍应显示当时的取值。
     */
    val usageModel: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    /**
     * 这条 user 消息是不是 App 代发的。
     *
     * 高危操作的一次性确认仅认可真实用户输入：模型生成的是 assistant 消息，无法伪造 user 消息；
     * 但 App 会以 user 角色代发内容（例如计划页的「按计划开始执行」），
     * 将其与用户手动输入的内容区分后，确认码校验才不会将程序文本视为用户授权。
     * 该标记随消息落盘并按原值读回；定时任务的提问同样是 App 代发，不构成授权。
     */
    val programmatic: Boolean = false,
    /**
     * 唤醒来源：[ORIGIN_USER]（用户手动发送）、[ORIGIN_SCHEDULE]（定时任务）、
     * [ORIGIN_JOB]（后台任务结算）、[ORIGIN_PEER]（其他会话经 peer 工具投递）
     * 或 [ORIGIN_SUBAGENT]（子智能体结论的系统转交）。
     *
     * 只影响后台统计口径：定时任务与普通任务一样计入轮次，后台任务结算、peer 投递与
     * 子智能体结论通知不计；后三者都会置 [programmatic] = true——无人值守时不构成高危操作授权。
     */
    val origin: String = ORIGIN_USER,
    /**
     * 这条 assistant 消息是不是被用户中止的回合留下的半截内容。
     *
     * 只写在被中止回合的最后一条 assistant 上：正文照常保留，界面据此在消息尾部追加「已停止」。
     * 随消息落盘；旧会话没有该键，读取为 false。
     */
    val interrupted: Boolean = false,
    /**
     * 本回合终态失败的说明（自动重试已用尽 / 不可重试）。
     *
     * 用内容为空的 assistant 消息承载：界面在消息流末尾画「本轮运行失败」节点（与 DSH 的
     * turn-error 同口径），而请求视图会丢弃空 assistant，模型不会看到这条记录。
     * 随消息落盘；旧会话没有该键，读取为 null。
     */
    val errorText: String? = null,
    /** 与 [errorText] 配套的稳定分类码（AUTH / RATE_LIMIT / SERVER ...），错误节点右侧展示。 */
    val errorCode: String? = null,
    /**
     * 这条 tool 消息是不是「用户中止后补写的合成结果」（不是工具的真实输出）。
     *
     * 界面据此把工具卡标为「已中止」，而不是「完成」或永久停在「执行中…」。
     * 随消息落盘；旧会话没有该键，读取为 false。
     */
    val toolAborted: Boolean = false,
    /**
     * 这条 user 消息发出时附带的「运行时快照」正文（权限档 / 工作区 / 计划模式 / 时间）。
     *
     * **不渲染到界面**，但随消息持久化，并在每次组装请求时原样拼回该消息末尾：
     * 目的是使「上一轮实际发送的字节」与「本轮读到的历史前缀」完全一致；
     * DeepSeek 的提示词缓存按前缀完整匹配，相差一个字节即导致整段缓存失效。
     * 历史会话读回为空串，表示无快照，不予拼接。
     */
    val runtimeSnapshot: String = "",
    /**
     * 这条 user 消息携带的语音朗读提示（开启语 / 一次性恢复语，文案见
     * [com.zmf.agent.capability.prompt.TtsPromptInjection]）。
     *
     * DSH `RuntimeContextProjection` 的同构实现：指令**只在状态变化时写入一次**并随消息持久化，
     * 每轮组装请求在该消息之后展开为一条独立 system 消息；写入后位置随历史固定，
     * 跨回合请求前缀不因它移动，服务端前缀缓存零损失。失效（恢复语）也是追加一条持久消息，
     * 不删改开启语——开启语留在历史里被恢复语覆盖，与 DSH 的 CLEARED 哨兵同口径。
     * **不渲染到界面**；随消息落盘，旧会话读回为空串，不予展开。
     */
    val ttsNotice: String = "",
    /**
     * 该条提示是哪种口径：`speak`（朗读友好）/ `plain`（普通写作）/ 空串（旧数据或没有提示）。
     *
     * 只给状态判定用：会话字段记着「上一次注入的是哪一份、在第几条」，靠这两个值做 O(1) 校验；
     * 旧数据没有这个键，按空串读，视为「不认识的口径」，下次开启会重新注入完整策略。
     */
    val ttsNoticeKind: String = "",
    /**
     * 本回合由 `draw_figure` 绘制并挂载的图示；只在末尾 assistant 消息上非空，随会话落盘。
     *
     * [FigureRef.source] 与 [FigureRef.image] 都是工作区相对路径；不放进 [images]，
     * 因此不会进入请求的图像列表、图片卸载或缺件预检。旧会话没有该字段，读取为空列表。
     */
    val figures: List<FigureRef> = emptyList()
) {
    /**
     * 后台统计口径里的「一轮」：真人输入，以及定时系统唤醒的任务。
     *
     * 「定时任务当普通任务处理、只是唤醒来源不同」——统计上也按同一口径计轮次；
     * 其他 App 代发（计划页按钮、后台任务结算、peer 投递、子智能体结论通知）仍不算。
     */
    val countsAsRound: Boolean
        get() = role == "user" && (!programmatic || origin == ORIGIN_SCHEDULE)
}

/**
 * 这条 user 消息是不是「工具图片回填」。
 *
 * 工具结果里的图片必须挂一条 user 消息才能交给模型（OpenAI 兼容端点的 tool 消息只放文本），
 * 但它在界面上**不是用户发言**：图片属于该工具的输出（DSH 的 `tool.call.images` 就在工具行内部），
 * 同一条结果因此只呈现一次。判据先看 origin，旧数据没有该键时按固定抬头识别。
 *
 * 放在 core：界面各层（会话页、小窗、轨迹页）必须用同一判据，
 * 而 feature 之间不许互相依赖，判据只能落在 core 或 uikit。
 */
fun isToolImageCarrier(message: ChatMessage): Boolean {
    if (message.role != "user") return false
    return message.origin == ORIGIN_TOOL_IMAGE ||
        (message.programmatic && message.content.startsWith(TOOL_IMAGE_NOTICE_PREFIX))
}

/**
 * 这条消息是不是系统代发的通知，界面一律不画成用户气泡。
 *
 * 覆盖后台任务结算、子智能体结论、崩溃恢复标记与工具图片回填四类。
 * 旧数据的判断（按正文抬头识别）留在会话页的 [com.zmf.agent.feature.chat.userNoticeLabel]，
 * 这里只服务 origin 已写入的新数据与不依赖 capability 的渲染方（如小窗）。
 */
fun ChatMessage.isSystemNotice(): Boolean =
    role == "user" && (
        origin == ORIGIN_JOB || origin == ORIGIN_SUBAGENT || origin == ORIGIN_RECOVERY ||
            isToolImageCarrier(this)
        )

/**
 * 这条消息引用的图片是否需要在发送前做缺件／被替换校验（会弹「这一张不发、其余继续」）。
 *
 * 只有**用户真实附件**才算。系统代发的通知（后台结算、子智能体结论、恢复标记、工具图片回填）
 * 不是用户附件：它们引用的文件被工具删掉后，用户没有「跳过这张」这个可理解的选项，
 * 弹窗只会挡住整条发送（2026-12-13 实测：`read_image` 的载体图被 `delete_file` 删掉后，
 * 该会话此后每次发送都被拦）。这类引用失效时静默不带这张图，见 [staleNoticeImages]。
 */
fun ChatMessage.imageNeedsPrecheck(): Boolean = role == "user" && !isSystemNotice()

/**
 * 系统代发消息里已经取不到的图片路径（[exists] 判定）。
 *
 * 调用方据此把失效引用从历史里摘掉：既不阻塞发送，也不让 Files 通道因为一张读不到的历史图
 * 整份退回内联 base64。空列表＝无需处理；非 user 消息与用户真实附件恒为空。
 */
fun ChatMessage.staleNoticeImages(exists: (String) -> Boolean): List<String> {
    if (role != "user" || !isSystemNotice() || images.isEmpty()) return emptyList()
    return images.filterNot { it in imageOffload }.filterNot(exists)
}

/** 权限档：只读、工作区、完全；高低顺序见 tools 包的 rank()，不应依赖枚举声明顺序。 */
enum class PermissionLevel { READ_ONLY, WORKSPACE, FULL }

/**
 * 一条产物记录。
 *
 * [kind] 取文件类别的稳定标识（image／video／pdf／docx 等），[source] 固定为 `present`，
 * 二者只服务显示与排查。
 */
data class ProducedArtifact(val path: String, val kind: String, val source: String)
