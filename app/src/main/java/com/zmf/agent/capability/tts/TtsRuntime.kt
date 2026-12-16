package com.zmf.agent.capability.tts

import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import android.util.Log
import com.zmf.agent.capability.runtime.TtsPlaybackService
import com.zmf.agent.core.prefs.TtsPrefs
import com.zmf.agent.infra.tts.EdgeTtsClient
import com.zmf.agent.infra.tts.SystemTtsEngine
import com.zmf.agent.infra.tts.TtsEngine
import com.zmf.agent.infra.tts.TtsEngineKind
import com.zmf.agent.infra.tts.TtsException
import com.zmf.agent.infra.tts.TtsFailure
import com.zmf.agent.infra.tts.TtsPlayer
import com.zmf.agent.infra.tts.TtsVoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 朗读的对外状态。
 *
 * [active] 含暂停态：暂停仍是「这一条正在读」，朗读条据此常驻；
 * [notice] 是降级或失败的一句说明，界面展示后调用 [TtsRuntime.clearNotice] 收起。
 */
data class TtsStatus(
    /** 正在朗读（含暂停）。 */
    val active: Boolean = false,
    /** 已暂停，[TtsRuntime.togglePause] 据此切换方向。 */
    val paused: Boolean = false,
    /** 第 n 段，1 起。 */
    val segmentIndex: Int = 0,
    /** 共 m 段。 */
    val segmentCount: Int = 0,
    /** 当前引擎，取 [TtsPrefs.ENGINE_EDGE] 或 [TtsPrefs.ENGINE_SYSTEM]。 */
    val engine: String = "",
    /** 朗读所属会话；界面据此只在本会话显示朗读条。 */
    val sessionId: String = "",
    /** 降级或失败提示，显示后由界面调用 clearNotice。 */
    val notice: String? = null,
    /** 设置页正在试听：试听不改变 [active] 与所属会话。 */
    val previewing: Boolean = false,
    /** 本次朗读的消息键（会话 id + 首条消息下标）：界面据此判断被双击的是否正在朗读。 */
    val messageKey: String = ""
)

/**
 * 朗读运行时：分段、合成、播放与失败降级都收敛在这里。
 *
 * 为什么不放在界面层：朗读要跨界面存活（切页、锁屏），状态必须离开 Compose 才能被
 * 前台服务与通知栏共用；界面只读 [status]、只调本对象的四个入口。
 *
 * 同一时刻只播一段：每段先合成到缓存文件再交给 [TtsPlayer]，播放期间并行合成下一段。
 * 语段产物按内容寻址持久缓存，停止与读完都不删除，重读同一条直接命中。
 * 在线合成失败时整条会话改走手机内置引擎，从当前段的开头重读；两路都不可用则停止并提示。
 */
object TtsRuntime {

    /** 语段产物缓存目录：与旧版的临时目录分开，便于整体统计与清理。 */
    private const val CACHE_DIR_NAME = "tts_cache"

    /**
     * 缓存上限 64 MB。
     *
     * 一段音频约 10–40 KB，上限足够容纳数百段、数条长回复；
     * 到顶后按最久未使用淘汰，避免长期读同一条时无限占用存储。
     */
    private const val CACHE_MAX_BYTES = 64L * 1024 * 1024

    /** 清理水位：一次删到上限的 80%，避免每开始一次朗读都触发删除。 */
    private const val CACHE_TRIM_TO = 0.8

    /** 十六进制小写字符表：手工拼字节比格式化快，也不受系统地区设置影响。 */
    private const val HEX_DIGITS = "0123456789abcdef"

    /** 日志标签，与 infra 的朗读实现共用同一关键字，便于一次过滤整条链路。 */
    private const val LOG_TAG = "MingentTts"

    /** 音色列表缓存有效期：列表重建代价高，24 小时内直接复用。 */
    private const val VOICE_TTL_MS = 24L * 60 * 60 * 1000

    /** 试听固定读这一句：只验证音色与语速，不读会话内容。 */
    private const val PREVIEW_TEXT = "这是当前音色的朗读试听。"

    private const val DEGRADE_NOTICE = "在线合成失败，已改用手机内置引擎。"
    private const val SYSTEM_FAIL_NOTICE = "手机内置引擎不可用，朗读已停止。"
    private const val FAIL_NOTICE = "朗读失败，请检查网络或系统语音数据后重试。"
    private const val PREVIEW_FAIL_NOTICE = "试听失败，请检查网络或系统语音数据。"

    private const val PAUSED_TITLE = "已暂停"

    private val _status = MutableStateFlow(TtsStatus())

    /** 朗读状态；界面用 `collectAsState()` 订阅。 */
    val status: StateFlow<TtsStatus> = _status.asStateFlow()

    /** 朗读协程的作用域：Main.immediate 保证状态写入与播放器调用在同一线程上串行。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var appContext: Context? = null
    private var job: Job? = null
    private var player: TtsPlayer? = null
    private var currentText: String? = null
    /** 本次朗读的脚本：段落单元与块映射；停止与读完即清，避免持有整轮文本。 */
    private var script: TtsScript? = null
    /** 会话最后一次实际使用的引擎：跳段重入时沿用降级后的引擎，不再回退在线端点。 */
    private var lastKind: TtsEngineKind? = null

    // 引擎实例按需创建并复用：每次朗读重新初始化系统 TTS 或重建连接都会带来可感的启动延迟
    private var edgeEngine: TtsEngine? = null
    private var systemEngine: TtsEngine? = null

    private val voiceCache = HashMap<String, CachedVoices>()

    private var previewJob: Job? = null
    private var previewPlayer: TtsPlayer? = null

    /**
     * 朗读一轮回复：脚本由界面层按段落单元构建，本入口只负责执行。
     *
     * 同一条再点即停止；点到另一条则切换（先停旧的再从头读新的）。
     * 进度与跳转的单位是段落单元；单元内的合成切片在运行时按当前引擎现切。
     */
    fun speak(context: Context, script: TtsScript, sessionId: String) {
        val body = script.fullText.trim()
        if (body.isEmpty()) return
        val current = _status.value
        if (current.active && current.sessionId == sessionId && currentText == body) {
            stop()
            return
        }
        stopPlayback()
        cancelPreview()
        val app = context.applicationContext
        appContext = app
        val engineName = TtsPrefs.loadEngine(app)
        val kind = kindOf(engineName)
        if (script.units.isEmpty()) {
            _status.value = TtsStatus(notice = "这条回复没有可朗读的文字。")
            return
        }
        this.script = script
        lastKind = kind
        currentText = body
        _status.value = TtsStatus(
            active = true,
            segmentIndex = 1,
            segmentCount = script.units.size,
            engine = engineName,
            sessionId = sessionId,
            messageKey = sessionId + "#" + script.firstMessageIndex
        )
        TtsPlaybackService.start(app)
        TtsPlaybackService.update(app, playingTitle(1, script.units.size), true)
        job = scope.launch { runSession(script, 0, sessionId, kind, trim = true) }
    }

    /** 暂停与继续：只切播放器与状态，不重新合成，也不改变当前段。 */
    fun togglePause(context: Context) {
        val current = _status.value
        if (!current.active) return
        val p = player ?: return
        if (current.paused) {
            p.resume()
            _status.update { it.copy(paused = false) }
            TtsPlaybackService.update(context, playingTitle(current.segmentIndex, current.segmentCount), true)
        } else {
            p.pause()
            _status.update { it.copy(paused = true) }
            TtsPlaybackService.update(context, PAUSED_TITLE, false)
        }
    }

    /** 停止：正式朗读与设置页试听一并停止，随后复位状态、停前台服务。 */
    fun stop() {
        cancelPreview()
        stopPlayback()
    }

    /**
     * 设置页试听：读一句固定短句，不改变 [TtsStatus.active] 与所属会话。
     *
     * 正在朗读时先停止朗读再试听：两路音频同时出声只会互相打扰，
     * 而试听的用途本来就是「先听清再决定用哪个音色」。试听本身不写朗读状态。
     * 试听文本固定，产物同样进内容缓存，第二次起即时出声。
     */
    fun preview(context: Context, engine: String, voiceId: String, rate: Float) {
        if (_status.value.active) stopPlayback()
        cancelPreview()
        val app = context.applicationContext
        appContext = app
        val kind = kindOf(engine)
        _status.update { it.copy(previewing = true) }
        previewJob = scope.launch {
            val voice = voiceOf(kind, voiceId)
            val speed = rate.coerceIn(TtsPrefs.RATE_MIN, TtsPrefs.RATE_MAX)
            try {
                val file = synthesizeCached(app, kind, PREVIEW_TEXT, voice, speed)
                val p = TtsPlayer()
                previewPlayer = p
                awaitPlayback(app, p, file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _status.update { it.copy(notice = PREVIEW_FAIL_NOTICE) }
            } finally {
                previewPlayer?.release()
                previewPlayer = null
                _status.update { it.copy(previewing = false) }
            }
        }
    }

    /** 已缓存的音色列表；未拉取过时为空。 */
    fun cachedVoices(engine: String): List<TtsVoice> =
        voiceCache[keyOf(engine)]?.voices.orEmpty()

    /**
     * 拉取音色列表。
     *
     * [refresh] 为真时忽略缓存；失败返回上一次结果（首次失败返回空表），不抛出：
     * 列表拿不到只影响设置页的选项，不应阻断朗读。
     */
    suspend fun loadVoices(context: Context, engine: String, refresh: Boolean = false): List<TtsVoice> {
        val key = keyOf(engine)
        val cached = voiceCache[key]
        val now = System.currentTimeMillis()
        if (!refresh && cached != null && now - cached.stamp < VOICE_TTL_MS) return cached.voices
        return try {
            val voices = withContext(Dispatchers.IO) {
                engineFor(kindOf(key)).voices(context.applicationContext)
            }
            voiceCache[key] = CachedVoices(voices, now)
            voices
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cached?.voices.orEmpty()
        }
    }

    /** 手机是否装了可用的系统语音引擎；只看服务是否存在，不初始化引擎。 */
    fun systemAvailable(context: Context): Boolean {
        val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        return context.packageManager.queryIntentServices(intent, 0).isNotEmpty()
    }

    /** 收起提示；界面展示完一遍即调用，避免下一轮朗读重复显示旧提示。 */
    fun clearNotice() {
        _status.update { it.copy(notice = null) }
    }

    /** 通知栏动作转发入口：`toggle` 暂停或继续，`stop` 停止。 */
    fun onServiceAction(action: String) {
        val context = appContext ?: return
        when (action) {
            "toggle" -> togglePause(context)
            "stop" -> stop()
        }
    }

    /**
     * 一次朗读的完整流程：逐单元、逐片「合成 → 播放」，播放期间预取下一片。
     *
     * 进度只在单元（段落）开始时更新：单元内多片连续播放，界面上段号不逐片跳动。
     * 声明为 [CoroutineScope] 扩展是为了让预取成为本次朗读的子协程：停止与跳段时随父任务
     * 一起取消，不会留下还在下载的孤儿请求。
     */
    private suspend fun CoroutineScope.runSession(
        script: TtsScript,
        startUnit: Int,
        sessionId: String,
        initialKind: TtsEngineKind,
        trim: Boolean
    ) {
        val context = appContext ?: return
        val session = Session(context, sessionId, script.units.size, initialKind, engineNameOf(initialKind))
        // 播放器整次朗读只建一次；结束与停止时统一释放焦点
        val p = playerFor()
        try {
            // 清理只在新朗读开始、尚未合成任何片之前执行：此时没有正在播放的文件，
            // 也就不存在「删掉正在被 MediaPlayer 读的文件」的风险；跳段重入不重复清理
            if (trim) withContext(Dispatchers.IO) { trimCache(context) }
            var pending: Deferred<Result<File>>? = null
            var unit = startUnit
            var shard = 0
            while (unit < script.units.size) {
                // 单元的切片按当前引擎现算：中途降级后，后续单元自然改走系统引擎的切分
                val shards = shardsOf(script.units[unit], session.kind)
                if (shards.isEmpty()) {
                    unit++
                    shard = 0
                    continue
                }
                val file = pending?.await()?.getOrThrow() ?: prepare(session, shards[shard])
                pending = null
                if (shard == 0) markUnitStart(session, unit)
                pending = prefetchFrom(session, script, unit, shard + 1)
                awaitPlayback(context, p, file)
                shard++
                if (shard >= shards.size) {
                    unit++
                    shard = 0
                }
            }
            finish()
        } catch (e: CancellationException) {
            throw e
        } catch (e: TtsException) {
            stopWithNotice(if (session.kind == TtsEngineKind.SYSTEM) SYSTEM_FAIL_NOTICE else FAIL_NOTICE)
        } catch (e: Exception) {
            stopWithNotice(FAIL_NOTICE)
        }
    }

    /**
     * 单元的合成切片：按引擎选度量，一段单元文本切成 ≤180 字节（在线）或 ≤200 字（系统）。
     * 切片之间连续播放、不留停顿；缓存键仍是切片文本本身，单元化不改变缓存口径。
     */
    private fun shardsOf(unit: TtsUnit, kind: TtsEngineKind): List<String> =
        if (kind == TtsEngineKind.SYSTEM) {
            TtsSegments.splitPlain(unit.text, TtsSegments.SYSTEM_SEGMENT_CHARS)
        } else {
            TtsSegments.split(unit.text, TtsSegments.EDGE_SEGMENT_BYTES)
        }

    /** 从 (unit, shard) 起找下一个待合成片，跨单元也照常预取；没有下一片时返回 null。 */
    private fun CoroutineScope.prefetchFrom(
        session: Session,
        script: TtsScript,
        unit: Int,
        shard: Int
    ): Deferred<Result<File>>? {
        var u = unit
        var s = shard
        while (u < script.units.size) {
            val shards = shardsOf(script.units[u], session.kind)
            if (s < shards.size) {
                return async { prepareSafely(session, shards[s]) }
            }
            u++
            s = 0
        }
        return null
    }

    /** 双击跳段：命中的块映射到单元下标后从该段第一个字重读；没在读本条或块无归属时静默忽略。 */
    fun onBlockDoubleTap(messageKey: String, messageIndex: Int, renderedBlock: Int) {
        val current = _status.value
        if (!current.active || current.messageKey != messageKey) {
            Log.i(LOG_TAG, "双击未生效：不在朗读或键不匹配（来 " + messageKey + " / 读 " + current.messageKey + "）")
            return
        }
        val target = script?.unitOf(messageIndex, renderedBlock)
        if (target == null) {
            Log.i(LOG_TAG, "双击未生效：块 " + renderedBlock + " 不属于任何单元（消息 " + messageIndex + "）")
            return
        }
        Log.i(LOG_TAG, "双击跳段 → 第 " + (target + 1) + "/" + (script?.units?.size ?: 0) + " 段")
        jumpToUnit(messageKey, target)
    }

    /**
     * 跳到指定单元重读：取消当前片与预取，从目标段的第一片开始；状态、服务与消息键保持在场。
     *
     * 引擎沿用会话最后一次的实际引擎：降级后跳段不回退在线端点，否则一次网络失败
     * 会被跳段反复放大成重新握手。
     */
    fun jumpToUnit(messageKey: String, unit: Int) {
        val current = _status.value
        if (!current.active || current.messageKey != messageKey) return
        val script = script ?: return
        if (unit < 0 || unit >= script.units.size) return
        job?.cancel()
        job = null
        player?.stop()
        val context = appContext ?: return
        val kind = lastKind ?: kindOf(TtsPrefs.loadEngine(context))
        lastKind = kind
        _status.update { it.copy(segmentIndex = unit + 1, paused = false, engine = engineNameOf(kind)) }
        TtsPlaybackService.update(context, playingTitle(unit + 1, script.units.size), true)
        job = scope.launch { runSession(script, unit, current.sessionId, kind, trim = false) }
    }

    /**
     * 合成一段；在线失败时改走手机内置引擎，从这一段开头重读。
     *
     * 降级一旦发生，本次朗读余下的段都用系统引擎：连续重试在线端点只会把失败等待叠加起来。
     */
    private suspend fun prepare(session: Session, text: String): File {
        if (session.kind == TtsEngineKind.SYSTEM) {
            return synthesize(session, text, TtsEngineKind.SYSTEM)
        }
        return try {
            synthesize(session, text, TtsEngineKind.EDGE)
        } catch (e: TtsException) {
            Log.w(LOG_TAG, "在线合成失败，改用手机内置引擎：" + (e.message ?: "无说明"))
            session.kind = TtsEngineKind.SYSTEM
            session.engineName = TtsPrefs.ENGINE_SYSTEM
            _status.update { it.copy(engine = TtsPrefs.ENGINE_SYSTEM, notice = DEGRADE_NOTICE) }
            synthesize(session, text, TtsEngineKind.SYSTEM)
        }
    }

    /** 按当前偏好（音色、语速）取这一段的产物，命中缓存则不请求端点。 */
    private suspend fun synthesize(session: Session, text: String, kind: TtsEngineKind): File {
        val voice = voiceOf(kind, null)
        val rate = TtsPrefs.loadRate(session.context)
        return synthesizeCached(session.context, kind, text, voice, rate)
    }

    /**
     * 内容寻址的语段缓存：命中直接返回，未命中合成后落盘。
     *
     * 键含引擎、音色、语速与文本，任一项变化都会自然分开；
     * 合成失败必须删除目标文件，否则半成品会以「命中」的身份被读出噪声。
     */
    private suspend fun synthesizeCached(
        context: Context,
        kind: TtsEngineKind,
        text: String,
        voice: TtsVoice,
        rate: Float
    ): File {
        val dir = File(context.cacheDir, CACHE_DIR_NAME)
        val ext = if (kind == TtsEngineKind.SYSTEM) "wav" else "mp3"
        val target = File(dir, cacheKey(kind, voice.id, rate, text) + "." + ext)
        // 命中判定与合成都在 IO 线程：主线程只管状态与播放器
        return withContext(Dispatchers.IO) {
            dir.mkdirs()
            if (target.isFile && target.length() > 0) {
                // 刷新修改时间作为 LRU 记号：清理时越久未用越先删
                target.setLastModified(System.currentTimeMillis())
                return@withContext target
            }
            // 先写临时文件再改名：失败或进程被杀都不会留下可被命中的半成品
            val temp = File(dir, target.nameWithoutExtension + "-" + System.nanoTime() + "." + ext)
            try {
                engineFor(kind).synthesize(context, text, voice, rate, temp)
                if (!temp.renameTo(target)) {
                    throw TtsException(TtsFailure.CONTENT, "语段缓存写入失败")
                }
            } catch (e: Exception) {
                temp.delete()
                throw e
            }
            target
        }
    }

    /** 缓存键：引擎 + 音色 + 两位小数的语速 + 文本，取 SHA-256 十六进制。 */
    private fun cacheKey(kind: TtsEngineKind, voiceId: String, rate: Float, text: String): String {
        val raw = kind.name + "|" + voiceId + "|" +
            String.format(Locale.US, "%.2f", rate) + "|" + text
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(64)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            out.append(HEX_DIGITS[value shr 4]).append(HEX_DIGITS[value and 0x0F])
        }
        return out.toString()
    }

    /**
     * 缓存超出上限时按最久未使用清理。
     *
     * 不变量：只在一次朗读开始、任何段都还未播放时调用，所以不会删除正在播放的文件；
     * 播放期间与停止时都不做删除，缓存文件只在容量压力下被淘汰。
     */
    private fun trimCache(context: Context) {
        val files = File(context.cacheDir, CACHE_DIR_NAME).listFiles() ?: return
        var total = 0L
        for (file in files) total += file.length()
        if (total <= CACHE_MAX_BYTES) return
        val waterline = (CACHE_MAX_BYTES * CACHE_TRIM_TO).toLong()
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= waterline) break
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    /** 单元开始时同步状态与通知栏标题；单元内的切片推进不更新段号。 */
    private fun markUnitStart(session: Session, unit: Int) {
        _status.update {
            it.copy(
                active = true,
                paused = false,
                segmentIndex = unit + 1,
                segmentCount = session.count,
                engine = session.engineName,
                sessionId = session.sessionId
            )
        }
        TtsPlaybackService.update(session.context, playingTitle(unit + 1, session.count), true)
    }

    /**
     * 播放一个文件，播放结束、播放失败或取消时恢复协程。
     *
     * 失败必须恢复协程：否则本段没有完成回调，整条朗读会一直停在等待态。
     * 取消不在这里停播放器：停止入口会显式停一次，避免同一条路径被停两遍。
     * 焦点只在暂时丢失时由播放器自动续播，这里把暂停与恢复同步到状态与通知栏。
     */
    private suspend fun awaitPlayback(context: Context, p: TtsPlayer, file: File) {
        suspendCancellableCoroutine { cont ->
            p.play(
                context = context,
                file = file,
                onComplete = { if (cont.isActive) cont.resume(Unit) },
                onError = {
                    if (cont.isActive) {
                        cont.resumeWithException(TtsException(TtsFailure.CONTENT, "音频播放失败"))
                    }
                },
                onInterrupted = { transient ->
                    Log.i(LOG_TAG, if (transient) "焦点暂时丢失，已暂停" else "焦点永久丢失，已暂停")
                    // 试听不持有通知栏，状态也不属于朗读，只在朗读中同步
                    if (_status.value.active) {
                        _status.update { it.copy(paused = true) }
                        appContext?.let { TtsPlaybackService.update(it, PAUSED_TITLE, false) }
                    }
                },
                onResumed = {
                    // 自动续播后界面与通知栏都要回到「朗读中」，否则会一直显示暂停
                    if (_status.value.active) {
                        val current = _status.value
                        _status.update { it.copy(paused = false) }
                        appContext?.let {
                            TtsPlaybackService.update(
                                it,
                                playingTitle(current.segmentIndex, current.segmentCount),
                                true
                            )
                        }
                    }
                }
            )
        }
    }

    /** 全部读完：停服务、释放播放器与焦点；语段产物留在缓存里供下次复用。 */
    private fun finish() {
        job = null
        currentText = null
        script = null
        lastKind = null
        appContext?.let { TtsPlaybackService.stop(it) }
        player?.release()
        _status.value = TtsStatus(notice = _status.value.notice)
    }

    /** 失败收尾：与 [finish] 同一套复位，另带一句说明。 */
    private fun stopWithNotice(notice: String) {
        stopPlayback()
        _status.value = TtsStatus(notice = notice)
    }

    /**
     * 停止的公共实现：播放器、协程、通知与状态一次复位。
     *
     * 播放器对象本身保留复用，这里只释放底层解码器与音频焦点；
     * 语段缓存不随停止删除，重读同一条才能直接命中。
     */
    private fun stopPlayback() {
        // 先停播放器再取消协程：取消会立即触发协程收尾，
        // 顺序反过来等于对已释放的播放器再停一次
        player?.stop()
        job?.cancel()
        job = null
        currentText = null
        script = null
        lastKind = null
        appContext?.let { TtsPlaybackService.stop(it) }
        _status.value = TtsStatus()
    }

    /** 试听不打断朗读，但正式朗读开始时要让位。 */
    private fun cancelPreview() {
        previewJob?.cancel()
        previewJob = null
        // 协程若尚未启动，收尾块不会执行，试听标记在这里落下，避免一直显示「试听中」
        _status.update { it.copy(previewing = false) }
    }

    /** 会话级播放器：懒创建、进程内复用，避免每次朗读重建解码器与焦点通道。 */
    private fun playerFor(): TtsPlayer = player ?: TtsPlayer().also { player = it }

    private fun engineFor(kind: TtsEngineKind): TtsEngine = when (kind) {
        TtsEngineKind.EDGE -> edgeEngine ?: EdgeTtsClient().also { edgeEngine = it }
        TtsEngineKind.SYSTEM -> systemEngine ?: SystemTtsEngine().also { systemEngine = it }
    }

    /** 音色对象按偏好拼装；[overrideId] 供试听指定未保存的音色。 */
    private fun voiceOf(kind: TtsEngineKind, overrideId: String?): TtsVoice {
        // 内置引擎只提供一把嗓子：界面不再提供音色选择，一律走引擎默认，忽略历史存档的 id
        if (kind == TtsEngineKind.SYSTEM) {
            return TtsVoice(kind, "", "系统默认", "")
        }
        val context = appContext
        val stored = when {
            overrideId != null -> overrideId
            context == null -> ""
            else -> TtsPrefs.loadEdgeVoice(context)
        }
        val known = cachedVoices(TtsPrefs.ENGINE_EDGE).firstOrNull { it.id == stored }
        if (known != null) return known
        return TtsVoice(kind, stored, stored.ifBlank { "默认音色" }, "zh-CN")
    }

    private fun kindOf(engine: String): TtsEngineKind =
        if (engine == TtsPrefs.ENGINE_SYSTEM) TtsEngineKind.SYSTEM else TtsEngineKind.EDGE

    private fun keyOf(engine: String): String = if (kindOf(engine) == TtsEngineKind.SYSTEM) {
        TtsPrefs.ENGINE_SYSTEM
    } else {
        TtsPrefs.ENGINE_EDGE
    }

    private fun engineNameOf(kind: TtsEngineKind): String =
        if (kind == TtsEngineKind.SYSTEM) TtsPrefs.ENGINE_SYSTEM else TtsPrefs.ENGINE_EDGE

    private fun playingTitle(index: Int, count: Int): String = "朗读中 · 第 $index/$count 段"

    /**
     * 预取用的安全包装：把失败转成失败值，取消异常继续向上传播。
     *
     * 为什么连非朗读异常也接住：预取是子协程，异常若直接抛出会立刻取消父任务，
     * 正在播的那一段会被中断，用户看不到任何说明。改成失败值后由主循环统一收尾。
     */
    private suspend fun prepareSafely(session: Session, text: String): Result<File> = try {
        Result.success(prepare(session, text))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private class Session(
        val context: Context,
        val sessionId: String,
        val count: Int,
        var kind: TtsEngineKind,
        var engineName: String
    )

    private class CachedVoices(val voices: List<TtsVoice>, val stamp: Long)
}
