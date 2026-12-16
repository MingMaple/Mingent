package com.zmf.agent.capability.tools.media.draw_figure

import com.zmf.agent.capability.port.FigureRender
import com.zmf.agent.capability.port.ToolEnv
import com.zmf.agent.capability.tools.PathAccess
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.core.model.FigureException
import com.zmf.agent.core.model.FigureLimits
import com.zmf.agent.core.model.FigureRendered
import com.zmf.agent.core.model.FigureScene
import com.zmf.agent.core.model.FigureSpecParser
import com.zmf.agent.core.model.PermissionLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * 按结构化场景绘制思维导图、几何图或函数图，输出 PNG 与场景源 JSON。
 *
 * 模型只给内容与几何关系，应用负责校验、布局、渲染与文件写入。成功时图示会在本轮回复中
 * 自动显示，因此无需调用 `present`，也不应在正文写图片链接；目标路径已存在时拒绝覆盖。
 * 失败时不留下 PNG、源 JSON 或 `.part` 临时文件。
 */
class DrawFigureTool : Tool {

    override val name = "draw_figure"

    /** 绘制会写入工作区：只读档与计划模式均由执行闸门拒绝。 */
    override val mutates = true

    override val description =
        "按结构化场景绘制思维导图、几何图或函数图：spec 提供内容，应用渲染为工作区 PNG 并自动显示在本轮回复中。" +
            "无需调用 present，也不要在正文写图片链接。" +
            "kind 取 mindmap、geometry 或 plot；output_path 是工作区内以 .png 结尾的新路径，已存在则拒绝覆盖。" +
            "节点或图元总数不超过 " + FigureLimits.MAX_ELEMENTS + "，标签不超过 " + FigureLimits.MAX_LABEL_CHARS +
            " 字，spec 不超过 32 KB。需要「工作区」及以上权限。" +
            "不用于照片、插画与任意 SVG；这些场景用文字说明，或在提供图像生成工具时改用图像生成。" +
            "表达式须显式书写乘号与函数括号，例如 2*x、sin(x)。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "kind": {
              "type": "string",
              "enum": ["mindmap", "geometry", "plot"],
              "description": "图种：mindmap 为树形思维导图；geometry 为 0–1000 归一化坐标的几何图；plot 为表达式或点列函数图"
            },
            "spec": {
              "type": "object",
            "description": "场景对象，字段随 kind 不同。mindmap：root 节点树 {text, note?, children?}，节点总数不超过 80、深度不超过 4、标签不超过 40 字。geometry：shapes 图元数组与可选 labels [{x, y, text}]，坐标为 0–1000（y 轴向上），图元含 point{x, y, label?}、segment{x1, y1, x2, y2}、line{x1, y1, x2, y2}、circle{cx, cy, r}、polygon{points:[{x, y}]}、arc{cx, cy, r, startAngle, sweepAngle}（度，逆时针为正）、angle{vertex, from, to, label?}。plot：series 数组，每条给 expr（关于 x 的白名单表达式，支持 + - * / ^、括号与 sin/cos/tan/sqrt/abs/log 等；乘法必须写显式乘号，如 2*x，不能写 2x；函数名后必须带括号，如 sin(x)，不能写 sin x；^ 的优先级高于一元正负号，负数或复合底数需加括号）或 points [{x, y}] 之一，可带 label 与 samples（2–400，默认 200）；可给 xRange 与 yRange 为 [最小值, 最大值]"
            },
            "title": {
              "type": "string",
              "description": "图示标题，可选，不超过 80 字符"
            },
            "output_path": {
              "type": "string",
              "description": "PNG 保存路径，工作区内相对路径且以 .png 结尾；目标与同名 .figure.json 都不得已存在；必填，无默认值"
            }
          },
          "required": ["kind", "spec", "output_path"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.WORKSPACE

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) { run(args, ctx) }

    private suspend fun run(args: JSONObject, ctx: ToolContext): ToolResult {
        val spec = args.optJSONObject("spec")
            ?: return ToolResult.Error(
                "[E_INVALID_ARGUMENT] spec 必须是描述图示结构的对象；请按 kind 对应字段填写后重试。"
            )
        val title = args.optString("title", "").trim().takeIf { it.isNotEmpty() }
        val scene = try {
            FigureSpecParser.parse(args.optString("kind", ""), spec, title)
        } catch (e: FigureException) {
            return ToolResult.Error("[" + e.code + "] " + (e.message ?: "场景不合法，请检查后重试。"))
        }
        val rawPath = args.optString("output_path", "").trim()
        val paths = when (val resolved = FigurePaths.resolveNew(ctx.workspaceRoot, rawPath)) {
            is FigurePathResult.Failed ->
                return ToolResult.Error("[" + resolved.code + "] " + resolved.message)
            is FigurePathResult.Ok -> resolved
        }
        val pngFile = File(ctx.workspaceRoot, paths.png)
        if (!PathAccess.canWrite(ctx, pngFile)) {
            return ToolResult.Error(
                "[E_PATH_OUTSIDE] 当前权限档不能写入该路径：" + rawPath +
                    "；请改用工作区内的路径并确认权限档为「工作区」及以上。"
            )
        }
        val renderer = ToolEnv.services().figureRender
            ?: return ToolResult.Error(
                "[E_SERVICE_UNAVAILABLE] 图示渲染服务未装配，当前环境不能绘制图示；此项不能通过调整参数解决。"
            )
        val sourceFile = File(ctx.workspaceRoot, paths.source)
        return renderAndWrite(scene, spec, renderer, paths, pngFile, sourceFile)
    }

    /**
     * 带进程级并发闸门的渲染与写入：同一进程同时至多 [MAX_CONCURRENT_RENDERS] 个图示在渲染与写盘，
     * 超出的调用在这里挂起排队，避免多个子智能体同时绘制大图导致位图与编码缓冲叠加而 OOM。
     */
    internal suspend fun renderAndWrite(
        scene: FigureScene,
        spec: JSONObject,
        renderer: FigureRender,
        paths: FigurePathResult.Ok,
        pngFile: File,
        sourceFile: File
    ): ToolResult = renderGate.withPermit {
        renderAndWriteLocked(scene, spec, renderer, paths, pngFile, sourceFile)
    }

    private suspend fun renderAndWriteLocked(
        scene: FigureScene,
        spec: JSONObject,
        renderer: FigureRender,
        paths: FigurePathResult.Ok,
        pngFile: File,
        sourceFile: File
    ): ToolResult {
        val parent = pngFile.parentFile
            ?: return ToolResult.Error(
                "[E_WORKSPACE_WRITE_FAILED] output_path 没有父目录：" + pngFile.absolutePath +
                    "；请给出完整文件路径后重试。"
            )
        if (!parent.exists() && !parent.mkdirs()) {
            return ToolResult.Error(
                "[E_WORKSPACE_WRITE_FAILED] 无法创建目录：" + parent.absolutePath + "；请检查存储空间与目录权限。"
            )
        }
        if (!parent.isDirectory) {
            return ToolResult.Error(
                "[E_WORKSPACE_WRITE_FAILED] 目标路径的父级不是目录：" + parent.absolutePath + "；请改用文件路径。"
            )
        }
        val sourcePart = File(parent, sourceFile.name + ".part")
        val pngPart = File(parent, pngFile.name + ".part")
        var finished = false
        var sourceWritten = false
        try {
            writeSource(sourcePart, sourceFile, sourceJsonOf(scene, spec), paths.source)?.let { return it }
            sourceWritten = true
            val rendered = renderer.render(scene)
            validateRendered(rendered)?.let { return it }
            writePng(pngPart, pngFile, rendered, paths.png)?.let { return it }
            finished = true
            return ToolResult.Ok(
                text = "已生成图示：" + paths.png +
                    "\n源文件：" + paths.source +
                    "\n尺寸：" + rendered.width + "x" + rendered.height +
                    "\n字节：" + rendered.png.size +
                    "\n图示会自动显示在本轮回复中，无需再调用 present，也不要在正文写图片链接。",
                imageDataUrls = emptyList(),
                imagePaths = listOf(paths.png)
            )
        } catch (e: FigureException) {
            return ToolResult.Error("[" + e.code + "] " + (e.message ?: "场景无法绘制，请检查后重试。"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ToolResult.Error(
                "[E_WORKSPACE_WRITE_FAILED] 绘制或写入图示失败：" + (e.message ?: e.javaClass.simpleName) +
                    "；请检查存储空间与路径后重试。"
            )
        } finally {
            if (!finished) {
                pngPart.delete()
                sourcePart.delete()
                if (sourceWritten) sourceFile.delete()
            }
        }
    }

    /** 把场景 JSON 写入 `.part` 后改名为源文件；目标已存在时返回参数错误，不覆盖。 */
    private fun writeSource(part: File, target: File, content: String, sourcePath: String): ToolResult? {
        part.writeText(content, Charsets.UTF_8)
        if (target.exists()) {
            return ToolResult.Error(
                "[E_INVALID_ARGUMENT] 目标源文件已存在：" + sourcePath +
                    "；图示不覆盖已有文件，请换一个新的 output_path 重试。"
            )
        }
        if (!part.renameTo(target)) {
            throw IllegalStateException("无法改为源文件名：" + target.absolutePath)
        }
        return null
    }

    /** 把 PNG 字节写入 `.part` 后改名为正式文件；目标已存在时返回参数错误，不覆盖。 */
    private fun writePng(part: File, target: File, rendered: FigureRendered, pngPath: String): ToolResult? {
        part.writeBytes(rendered.png)
        if (target.exists()) {
            return ToolResult.Error(
                "[E_INVALID_ARGUMENT] 目标文件已存在：" + pngPath +
                    "；图示不覆盖已有文件，请换一个新的 output_path 重试。"
            )
        }
        if (!part.renameTo(target)) {
            throw IllegalStateException("无法改为正式文件名：" + target.absolutePath)
        }
        return null
    }

    private fun validateRendered(rendered: FigureRendered): ToolResult? {
        if (rendered.width <= 0 || rendered.height <= 0 || rendered.png.isEmpty()) {
            return ToolResult.Error(
                "[E_WORKSPACE_WRITE_FAILED] 渲染器返回了空图像；请减少图元后重试。"
            )
        }
        val longEdge = maxOf(rendered.width, rendered.height)
        if (longEdge < FigureLimits.MIN_PNG_LONG_EDGE || longEdge > FigureLimits.MAX_PNG_LONG_EDGE) {
            return ToolResult.Error(
                "[E_WORKSPACE_WRITE_FAILED] 渲染尺寸 " + longEdge + " 像素超出 " +
                    FigureLimits.MIN_PNG_LONG_EDGE + "–" + FigureLimits.MAX_PNG_LONG_EDGE +
                    " 的长边范围；请减少图元后重试。"
            )
        }
        if (rendered.png.size > FigureLimits.MAX_PNG_BYTES) {
            return ToolResult.Error(
                "[E_TOO_LARGE] 图示 PNG 有 " + rendered.png.size + " 字节，超过 4 MB 上限；请减少图元或标签后重试。"
            )
        }
        return null
    }

    private fun sourceJsonOf(scene: FigureScene, spec: JSONObject): String {
        val root = JSONObject()
        root.put("kind", scene.kind.wire)
        root.put("spec", spec)
        scene.title?.let { root.put("title", it) }
        return root.toString(2)
    }

    companion object {
        /** 同一进程同时渲染与写盘的图示上限，控制最坏情况下的位图与 PNG 缓冲内存叠加。 */
        internal const val MAX_CONCURRENT_RENDERS = 2

        private val renderGate = Semaphore(MAX_CONCURRENT_RENDERS)
    }
}
