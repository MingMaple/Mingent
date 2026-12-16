# Mingent

**Mingent** 是运行在 Android 上的本地 AI Agent 客户端。用户填写模型 API Key 后，可调用工具完成文件管理、文件编辑、网页操作、绘图、命令执行与联网检索等任务；会话记录、密钥、记忆与附件均保存在本机应用私有目录内。

当前版本 **1.4.0**（versionCode 706），支持 Android 8.0（API 26）及以上；内置终端与记忆内核只支持 arm64 设备，详见[已知限制](#已知限制)。

## 能力

### 文件与工作区

- **工作区**：支持多个工作区、内置目录与系统授权目录（SAF），可在应用内切换与管理工作区。
- **文件页**：预览页提供文件管理标签，可逐级浏览工作区目录、按名称递归搜索，并查看文件类型与大小。
- **读取与编辑**：可读取文本与图片，精确替换文件片段，或按补丁批量新增、更新、删除文件；改动前先校验整批补丁的路径、上下文与体积。
- **预览与导出**：回复中的产物与聊天附件共用预览页，支持 Markdown、代码、纯文本、PDF、图片与 docx，导出入口固定在右上角。
- **回收站**：文件工具删除优先移入回收站，保留期内可在「设置 → 数据 → 回收站」恢复或导出；回收站只由用户操作，模型无法读取、写入或清空。
- **删除防护**：删除操作经过统一的安全闸门。工作区外的删除在无法移入回收站时、范围较大的删除，以及终端中无法静态判定的删除，需要用户**一次一码**授权；关键目录永久拒绝，全过程写入审计日志。应用启动时自动执行删除判定自检，关键用例失败或自检异常时整体停用删除能力，并在设置页提示，重启后重跑自检。

### Web 与网页操作

- **内置浏览器**：支持多标签、无痕标签、书签、历史、Cookie、下载管理与电脑模式；标签按会话分别保存。文件页与浏览器只要还留有标签，会话主页顶栏对应入口就持续显示，重启应用后仍在；标签关闭按钮位于标签最右端。
- **网页操作**：模型可打开网页、取得页面快照、点击与输入、提取内容、滚动与等待，并可使用搜索引擎。
- **文件下载**：支持多连接下载；待处理的下载可在浏览器的下载列表中查询，下载文件可保存到公共下载目录或工作区内。
- **唤起外部应用**：网页中的自定义协议链接可交给设备上已安装的应用打开，例如哔哩哔哩视频页的「打开 App」。
- **隐私控制**：浏览数据、Cookie、网页存储与无痕配置按 Web 作用域归属，子智能体归入所属主会话。

### 绘图与公式

- **图示**：模型可在回复中绘制函数图、几何图与示意图，图示随消息保存并在正文中渲染。
- **图片生成**：可生成图片并通过产物入口预览、保存或分享。
- **公式渲染**：正文支持行内与块级 LaTeX 公式；代码块与行内代码中的公式不渲染，非法或未闭合公式回退原文。朗读时跳过公式。

### 终端、任务与记忆

- **内置终端**：以 PRoot 运行 Ubuntu 24.04（arm64），与 Agent 共用同一环境。
- **模型接入**：支持 OpenAI 兼容与 Anthropic 兼容接口；可同时配置多个提供商，同一厂商可并存多份独立配置。
- **工具调用**：文件、终端、网页、绘图、记忆、子智能体与定时任务等 60 余个内置工具，并支持 MCP 服务与 Skill。
- **子智能体**：可把独立任务交给子智能体执行；子智能体使用单独上下文，主会话可接收结论。
- **任务编排**：长会话自动摘要与上下文压缩；任务可拆分为待办或计划，计划须由用户在专门页面授权后执行；定时任务按计划时刻以闹钟方式排期，周期不漂移。
- **上下文管理**：三线水位提示与压缩（含手动压缩）、压缩胶囊与原文召回、按需清空、DeepSeek 真实用量水位校正、上下文洞察与长会话分页。
- **长期记忆**：独立内核 `mingmem`，跨会话保存用户偏好与项目约定，按工作区隔离，可随备份导出。详见下节。

### 会话与阅读

- **会话列表**：抽屉内会话按最近活动时间排列，置顶优先；后台唤醒的旧会话会及时回到前面，抽屉打开时以位移动画呈现顺序变化；新建会话时新条目平滑淡入，已有条目让位后各自归位。切换会话时先显示「载入历史…」，与真正空会话的占位提示区分。
- **过程与提问**：助手执行过程中的工具调用按类别显示不同图标；提问工具以问号图标、固定标题「提问」与等待回答状态单独标识，并在折叠的过程组中按「提问」单独计数。
- **长消息阅读**：用户发送的长消息按轮次折叠——最近三轮整段平铺，更早内容按整块截断并以渐隐压边，右下角提供箭头用于展开、收起；气泡内代码块整段展开，不设块内滚动，横向滑动至边界时即就地截断。悬浮小窗与主页共用相同的渲染逻辑。
- **复制与选择文本**：气泡复制按钮复制纯文本；同一剪贴板项同时携带富文本，粘贴到 Word、WPS、飞书文档等保留标题、列表与表格。选择文本页用 `[ TXT | MD ]` 开关在纯文本与 Markdown 源码间切换，选择在全 APP 内沿用。

### 交互与系统

- **手势与输入**：滚动容器在一次手势内只执行横向或纵向之一；输入框内横向滑动到文字首尾后继续滑动不会拉出抽屉。
- **字号调节**：设置内以数值加减调节全局字号（12–16sp，步长 1sp），文字平滑缩放，卡片、图标、按钮与间距尺寸固定；系统字体大小不影响界面，网页浏览页仅缩放网页文字。
- **系统分享**：其他应用的文本、图片与文件可直接分享到 Mingent，选定工作区与会话后发送；图片按体积与透明度选择编码，文件在发送时复制进目标工作区。
- **数据迁移**：会话、工作区、终端环境与设置可整体导出与导入；记忆数据需在导出时选中「包含记忆数据」，一并写入备份包（内核程序不纳入打包），导入时整体替换。
- **悬浮窗**：可在任意界面唤起对话。

## 界面

<table>
<tr>
<td align="center"><img src="docs/images/chat.png" width="230" alt="主页"><br>主页</td>
<td align="center"><img src="docs/images/trace.png" width="230" alt="轨迹页"><br>轨迹页</td>
</tr>
<tr>
<td align="center"><img src="docs/images/drawer.png" width="230" alt="抽屉"><br>抽屉</td>
<td align="center"><img src="docs/images/preview.png" width="230" alt="预览页"><br>预览页</td>
</tr>
</table>

> 四张图是按现行界面绘制的示意图，会话名、消息正文、文件名与路径均为占位内容，不含任何真实数据。

## 长期记忆：mingmem

长期记忆由独立内核 `mingmem` 承担，内核随安装包内置，并可在应用自带的 Ubuntu 终端中独立运行。

| 项 | 内容 |
| --- | --- |
| 形态 | 核心与默认检索仅使用 Python 标准库（≥3.10），无第三方依赖；共 22 个子命令，均支持 `--json` |
| 位置 | 随 APK 打包于 `assets/mingmem/`，首次使用时部署到应用私有目录 `files/mingmem/` |
| 运行环境 | 应用自带的 Ubuntu（PRoot），可直接在终端中调用 |
| 数据 | `files/mingmem/_Data`，按工作区命名空间隔离，不进入用户可见目录；可在「数据 → 导出用户数据」中勾选打包 |
| 检索 | 默认 BM25 加图扩散；可在记忆页开启「启用稠密检索」，应用会检测并安装 onnxruntime 与 numpy，安装失败或运行时缺失时降级为 BM25 加图扩散，并在体检结果中写明原因 |
| 维护 | `cycle` 周期扫描与巩固、`forget`/`bin`/`restore`/`purge` 回收站、`verify` 事件链校验、`export` 导出视图，均可脚本化 |

设计上有三条取舍：

1. **内核与界面解耦**。界面只负责展示与触发，所有读写均经命令行与 JSON 回传，因此可直接在终端中复现、验证与排障，不依赖应用内部状态。
2. **降级状态告知**。稠密通道缺少 `onnxruntime` 或 `numpy` 时退回 BM25 加图扩散，并在体检结果中写明原因。
3. **数据保留在私有目录**。记忆不写入用户可见存储，但可以随备份导出（需勾选），也可用 `export` 导出可读视图。

稠密通道内置的模型权重来自 `BAAI/bge-small-zh-v1.5`（MIT），按上游许可原样内置、未作修改，详见[模型目录内的 NOTICE](app/src/main/assets/mingmem/mingmem/dense/model/NOTICE.md) 与 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。

可在终端中直接使用：

```bash
export PYTHONPATH=/data/user/0/io.github.mingmaple.mingent/files/mingmem
export MINGMEM_DATA=/data/user/0/io.github.mingmaple.mingent/files/mingmem/_Data
python3 -X utf8 -m mingmem status --json
python3 -X utf8 -m mingmem recall --query 检索词 --json
```

## 安装

应用不通过应用商店分发，安装包由本仓库自行构建并签名。

1. 到 [Releases](https://github.com/MingMaple/Mingent/releases) 下载最新的 `Mingent-<版本>.apk`。
2. 在手机上直接点击安装，或经数据线安装：

   ```bash
   adb install -r Mingent-1.4.0.apk
   ```

3. 打开应用，进入「设置 → 模型」，填写服务商与 API Key。

安装包为自签名，系统会提示「未知来源应用」，允许后即可安装。覆盖安装前请确认新包的 `versionCode` 更高，否则系统会直接拒绝；卸载会连同会话、密钥与终端根文件系统一并清除，升级请用覆盖安装。

## 构建

环境要求：JDK 21、Android SDK 37（compileSdk 37，minSdk 26）。

```bash
# Linux / macOS
./gradlew :app:assembleRelease

# Windows
gradlew.bat :app:assembleRelease
```

产物位于 `app/build/outputs/apk/release/`。发布版 APK 见 [Releases](https://github.com/MingMaple/Mingent/releases)。

`applicationId` 为 `io.github.mingmaple.mingent`；开发期可另构建 `.dev` 后缀的共存变体（`:app:assembleCoexist`），与正式包同时安装。

> `targetSdk` 固定为 28，是内置终端（PRoot）的硬性依赖，不作为兼容性疏漏处理。

### 签名

签名配置不纳入仓库。自行构建时请补全 `signing/` 下的参数（见 [signing/README.md](signing/README.md)），或改用自有密钥。未提供参数时构建会回落到调试签名，产物不可用于发布。

## 隐私

- 会话记录、模型 API Key、记忆数据、日志与附件仅存于本机应用私有目录，不上传至任何服务器。
- 模型能力由用户自备的 API Key 提供，请求直接发往用户所配置的服务商；其数据处理方式请自行评估。
- 稠密检索的向量推理在本机完成，不产生网络请求。
- 备份导出产物仅写入用户指定的本地目录，请自行妥善保管。

## 权限

- 通知：用于前台任务与悬浮窗状态提示。
- 存储访问（SAF）：仅在用户主动选择备份目录或工作区目录时使用。
- 系统接口：需调用系统级接口的功能通过 Shizuku 实现，由用户自行授权，无需 Root。

## 已知限制

- **内置终端与记忆内核仅支持 arm64 设备**。APK 本身是通用包（含 arm64-v8a / armeabi-v7a / x86 / x86_64），但 PRoot 实现与 Ubuntu 根文件系统均为 arm64 预编译，其他架构可以安装，但仅有界面与网络类功能可用。
- 应用内预览有体积上限：docx 8 MB、图片 24 MB、PDF 40 MB，超过时提示用其他应用打开。

## 致谢

本项目的实现受益于以下项目与作者，谨此致谢。

**Operit AI**（[github.com/AAswordman/Operit](https://github.com/AAswordman/Operit)）
Mingent 的内置终端直接采用了 Operit AI 的 PRoot Ubuntu 环境实现（`terminal/` 模块及其二进制资源），该部分依 GNU LGPL-3.0 授权使用；对应源码随本仓库公开，详见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。

**SaltUI**（[github.com/Moriafly/SaltUI](https://github.com/Moriafly/SaltUI)）
界面组件库，以其 Apache-2.0 授权的 Compose 组件引入。Mingent 的配色与交互节奏沿用 Salt Player 的风格取向，未使用 Salt Player 主程序的任何代码。

**Shizuku**（[github.com/RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku)）
提供免 Root 调用系统接口的方案。

**BAAI / FlagEmbedding**（[github.com/FlagOpen/FlagEmbedding](https://github.com/FlagOpen/FlagEmbedding)）
稠密检索内置的 `bge-small-zh-v1.5` 模型权重以其 MIT 授权原样内置，未作修改。

**mammoth.js**（[github.com/mwilliamson/mammoth.js](https://github.com/mwilliamson/mammoth.js)）
应用内 docx 预览用它把文档转换为可读 HTML，以其 BSD 2-Clause 授权原样内置，未作修改，许可全文见 [LICENSE-mammoth.txt](app/src/main/assets/docx/LICENSE-mammoth.txt)。

**DeepSeek Harness**（[github.com/deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness)）与 **dsh-context**（[github.com/bowenliang123/dsh-context](https://github.com/bowenliang123/dsh-context)）
两者在 Agent 循环、上下文滚动压缩与工具分层等方面提供了设计与实现思路的参考。本仓库未包含两者的代码。

记忆内核 `mingmem`、Agent 内核与全部界面代码为 Mingent 原创部分，随本仓库以 MIT 授权。

各第三方组件的版本、许可证与适用范围见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。

## 参与

- 缺陷与功能建议请提 [Issue](https://github.com/MingMaple/Mingent/issues)，并附机型、Android 版本与复现步骤。
- 本项目由个人维护，响应时间不承诺；改动面较大的提交请先开 Issue 讨论方向，以免做完之后被退回。
- 分层边界由 `:app:checkArchitecture` 在构建期强制，越界即构建失败。

## 许可证

[MIT](LICENSE)
