<div align="center">
  <img src="docs/icon.png" alt="RikkaHub Context Engineering" width="88" />
  <h1>RikkaHub Context Engineering</h1>
  <p><strong>上下文完全由你掌控，下一步由你决定。</strong></p>
  <p>原生 Android 上下文工程工作台</p>
  <p><a href="https://github.com/LiweiDonVee/rikkahub-context/releases/tag/v3.4.1-context.25">下载 APK</a> · <a href="docs/context-engineering/user-guide.zh-CN.md">使用指南</a> · <a href="README_EN.md">English</a> · <a href="README_ZH_TW.md">繁體中文</a></p>
</div>

基于 [RikkaHub](https://github.com/rikkahub/rikkahub) 的独立 Fork，让你自主组织模型看到的内容，并直接干预交互过程。

消息、Thinking、工具调用、工具结果和助手预填充都可以编辑。你可以跨会话组合信息，选择本次携带的历史、Skills 和工具记录，检查并修改真实请求正文，再决定发送、运行工具或从某个位置继续。

**编辑、选择、执行和继续，各自独立，由你调度。** 直接修改是默认路径，回复版本和会话分支随时可用。

编辑后的 Thinking 按当前 Provider 发送。客户端保留你的修改和原始 metadata，接口成功就正常渲染，失败就报告实际错误。

## 从一份请求开始

把一轮模型交互保存为 JSON，下一次可以换模型、换分支，或只保留其中几条消息。

1. 在聊天右上角点「⋮ → 导入原始请求」，打开这份 [Responses 示例](docs/context/examples/history-responses.json)。选中前三条，指定插入位置，点「查看插入后请求」。两个工具的结果故意按相反顺序排列，导入时按调用编号配对。
2. 点「插入所选消息」保存。输入下一条问题，在「⋮ → 查看对话请求」检查草稿。切换「结构视图」可以逐层展开消息、参数和工具结果。
3. 要修改这一轮发出的完整 JSON，点「保存并预览」。确认后发送，从「请求记录」可以检查已发送的正文，也可以再选取其中的消息。

[编排指南与六份示例](docs/context/README.md) · [下载示例合集](https://github.com/LiweiDonVee/rikkahub-context/releases/download/v3.4.1-context.25/RikkaHub-Context-JSON-examples.zip) · [更新记录](CHANGELOG.md)

<table>
  <tr><th>选择消息和插入位置</th><th>核对模式里的思考与并行调用</th><th>查看媒体请求参数</th></tr>
  <tr>
    <td><img src="docs/images/request-history.png" width="250" alt="按调用编号配对工具结果，选择三条消息插入当前分支" /></td>
    <td><img src="docs/images/mode-parallel.png" width="250" alt="最新用户消息之后注入思考和两组调用及结果" /></td>
    <td><img src="docs/images/chat-media-json.png" width="250" alt="展开图像生成请求，检查提示词、张数与画质" /></td>
  </tr>
</table>

## 你可以怎样使用

| 想做什么 | 在客户端里完成 |
|---|---|
| 复用一段工具上下文 | 在「模式注入」直接选工具、填写参数和结果，把思考与并行调用放在最近一条用户消息之后 |
| 请核心助手帮忙 | 按需开启跨会话查找、整理、委托和定时提问，或在工作台选中一段内容，请它提出修改建议 |
| 制作 Skills | 引用已启用的说明和参考文件，审阅助手起草的新技能，再决定是否注册 |
| 在对话中创作 | 切换图像或视频模型，选相册素材、画质和接口，查看生成参数再提交 |
| 给已有回复补充思考 | 添加第一段 Thinking，修改全文，调整部件顺序，再选择是否携带 |
| 设计助手的初始上下文 | 在原有「预设聊天消息」中组合用户消息、助手正文和 Thinking |
| 精确选择下一次请求 | 选择消息和顺序，控制历史 Thinking、Skills、工具调用与结果 |
| 改写工具交互 | 编辑名称、参数和结果；单独重跑一个工具，或从保存的结果继续 |
| 自由组合不同会话 | 按助手筛选、搜索和排序会话，查找并选择消息，在任意位置新建或导入 |
| 浏览或迁移分支历史 | 在同一棵树中切换原生分支，或把 DeepSeek 全部聊天导入同一个助理 |
| 比较上下文实验 | 查看实际请求、JSON 路径差异，以及每轮归档回复 |

## 原生界面，直接编辑

历史消息、插入消息和助手预填充共用完整内容编辑器。添加、删除、排序、撤销和全文编辑在同一处完成，修改正文会保留其他部件。

<table>
  <tr><th>完整内容编辑</th><th>本次请求</th><th>助手预填充</th></tr>
  <tr>
    <td><img src="docs/images/message-editor.png" width="250" alt="正文和新增 Thinking 的完整编辑器" /></td>
    <td><img src="docs/images/request-controls.png" width="250" alt="选择本次携带的历史和分支" /></td>
    <td><img src="docs/images/presets.png" width="250" alt="保留正文和 Thinking 的助手预填充" /></td>
  </tr>
</table>

<table>
  <tr><th>筛选、搜索和排序会话</th><th>指定位置导入</th><th>任意消息前后插入</th></tr>
  <tr>
    <td><img src="docs/images/conversation-picker.png" width="250" alt="按助手筛选并搜索目标会话" /></td>
    <td><img src="docs/images/context-import.png" width="250" alt="来源与目标插入位置" /></td>
    <td><img src="docs/images/context-position.png" width="250" alt="按消息摘要查找任意插入位置" /></td>
  </tr>
</table>

## 从编辑到模型请求

1. 打开消息「更多 → 上下文工作台 / Inspector」，或直接选择「编辑」。
2. 添加和改写内容，保存历史。
3. 在「本次请求」选择消息、顺序及携带内容，点击「预览重新生成」或「预览继续」。
4. 检查实际 Provider 序列化正文，按需修改消息、系统指令和参数，确认发送。
5. 在「请求记录」查看来源、排除项、正文及归档回复，比较下一次实验。

聊天顶部菜单的「插入上下文」和消息菜单的「在此之前 / 之后插入上下文」，可直接新建或从其他会话导入。

输入框的「保存并预览」也能直接进入这条流程。工具的「重新执行工具」和「从结果继续」分别控制执行与生成。

## 分支树与 DeepSeek 迁移

打开「设置 → IM 模式」可在同一首页查看不同助手的会话。列表摘要跟随当前分支，切换助手不会合并会话或改变归属。

在任意消息上选择「创建分支」，从该位置走一条新的后续路径。聊天顶部的「分支树」和消息概览里的分支图标都能切换路径、定位消息和选择回复版本。跨会话导入可直接挑选来源分支。

在「设置 → 备份与恢复 → 导入导出 → DeepSeek」打开导出 ZIP。原会话各自保留，归入同一个「DeepSeek 聊天记录」助理。分支、Thinking 和 ZIP 内的附件保存在本机。再次导入补充新记录，保留本地历史与编辑。

## 媒体创作与图像模型

聊天输入区点「图像/视频」可以直接在本会话创作。媒体请求只带本次提示词和所选素材。要检查质量、数量和参考图等参数，点「媒体请求 JSON」。文件上传使用表单摘要预览。

也可以从侧栏进入「媒体创作」，新建或打开会话，点输入区的模型按钮。已启用的 OpenAI 兼容提供商和 Google 提供商下，能输出图像的模型会和独立媒体模型一起列出。可以限定提供商，也可以搜索别名或模型 ID。

- 点某一家旁边的「获取模型」可查询它的目录，原搜索词会保留在筛选框中，点「添加并使用」只保存选中项。浏览后退出不会添加模型。点「生成」才会提交创作请求。
- 只支持看图的聊天模型默认不列入生图结果。中转站只返回自定义 ID 时，可点「显示全部」再选「添加为图像模型」。如果接口不提供目录，也可以在通用提供商里手动添加 ID。
- 自定义别名可在该模型的「高级设置 → 媒体创作的生图接口」指定 Images 或 Chat。Google 使用 Gemini。此选项只影响媒体创作，保留原聊天配置和默认模型。
- 在「参数」里调整画幅、分辨率等，点「保存」应用。直接返回会保留修改前的参数。可用选项取决于所选模型和接口。
- 同一批图片可以点缩略图切换，也可以点开大图左右滑。回到卡片时会保留刚看到的那张。保存到相册和「用作参考」都针对当前图片，选好参考图后可以切换模型继续创作。
- 大图边接收边写入文件，预览按屏幕尺寸采样，保存到相册时保留原始文件。一批图片里有链接失效时，已收到的图片仍可使用。独立媒体提供商与视频创作仍可使用。

如果服务提示「回复过大」，先看错误开头。`HTTP 502` 表示服务端返回了这个 HTTP 状态，`HTTP 200 / provider 502` 表示接口在成功响应里报告了业务错误，`read/decode` 表示读取或解析没有完成。仅凭 502 无法判断大小。使用兼容 OpenAI Images 的服务时，可点「改用链接重试」。这个选项仅对本次请求生效，重新生成可能再次计费。如果服务支持链接格式，也可在模型的自定义请求体加入 `"response_format": "url"`。网关只需返回链接，应用随后下载原图。

## 原生角色扮演

在「助手详情 → 角色扮演」导入 Tavern 角色卡，编辑开场白、玩家身份、世界书及生成预设。角色卡可用 V2/V3 JSON、PNG 或 CHARX。原有助手预填充仍可独立编辑，新会话的多条开场白用现有回复版本按钮切换。

在同一个聊天页切换分支、插入上下文，然后主动发送。生成按当前路径匹配世界书。打开「上下文工作台 → 请求记录」可核对命中的条目与已发送的正文。

- 聊天顶部「更多 → Tavern 聊天文件」可用 JSONL 和原版 Tavern 交换当前路径，保留候选回复以及结构化工具记录。
- Rikka 分支归档保留整棵树。项目 ZIP 还带上角色资料、所引用的本地文件和这条会话已有的请求归档。导入会创建新助手与聊天。
- 「作者注记」与聊天一起保存，可设插入位置、角色和间隔。设置和历史编辑可独立保存，主动发送时才使用这些内容。

当前以 TauriTavern 2.5.1 的角色卡、聊天格式和 Chat Completions 编排为对照。Tavern 群聊轮转、Agent 会话和依赖网页界面的第三方扩展仍需移植。

## 安装

**3.4.1-context.25** 支持 Android 8.0 / API 26 及以上。

- [ARM64 APK](https://github.com/LiweiDonVee/rikkahub-context/releases/download/v3.4.1-context.25/RikkaHub-Context-3.4.1-context.25-arm64-v8a-debug.apk)，适用于常见 ARM64 手机。
- [通用 APK](https://github.com/LiweiDonVee/rikkahub-context/releases/download/v3.4.1-context.25/RikkaHub-Context-3.4.1-context.25-universal-debug.apk)，包含 ARM64 和 x86_64。
- [版本与更新记录](https://github.com/LiweiDonVee/rikkahub-context/releases) · [校验文件](https://github.com/LiweiDonVee/rikkahub-context/releases/download/v3.4.1-context.25/SHA256SUMS.txt)

本次合并 [RikkaHub 3.4.1](https://github.com/rikkahub/rikkahub/releases/tag/3.4.1) 及之后的 [两次提交](https://github.com/rikkahub/rikkahub/compare/52656fa1...920ad00c)，沿用此前公开包的 Debug 签名，可以覆盖安装。升级前可先在本机备份，备份可能含服务凭据，请勿公开分享。

应用包名为 `me.rerere.rikkahub.context.debug`，可与官方 RikkaHub 并存。安装后在原有设置中配置自己的 Provider、端点和模型；模型、API 和上下文组织方式由你选择。

## 保留 RikkaHub 的完整底座

保留原生 Material 3 Expressive 界面、多 Provider、MCP、Skills、工作区、多模态、Markdown、搜索、记忆和角色卡导入，并扩展原有消息、预填充和会话分支机制。

Thinking 是客户端可访问或由你编写的思考文本。不同协议使用自己的字段；签名和密文随原有 metadata 保留，修改后可直接预览和发送。是否接受由实际端点决定，详见 [Provider 说明](docs/context-engineering/provider-compatibility.md)。

## 文档与开发

- [使用指南](docs/context-engineering/user-guide.zh-CN.md)：完整操作流程、分支树与原生预填充。
- [构建指南](docs/context-engineering/build.md)：环境、构建、测试和签名。
- [架构](docs/context-engineering/architecture.md)：历史、上下文编译、真实请求和回复归档。
- [验证记录](docs/context-engineering/testing.md)：覆盖完整导入、增量保存、会话分支、预填充和请求传输。
- [上游同步](docs/context-engineering/upstream-maintenance.md) · [更新记录](CHANGELOG.md) · [参与贡献](CONTRIBUTING.md)

```sh
git clone https://github.com/LiweiDonVee/rikkahub-context.git
cd rikkahub-context
pnpm --dir web-ui install --frozen-lockfile
./gradlew assembleGithubDebug
```

## 上游与许可证

本项目基于 [rikkahub/rikkahub](https://github.com/rikkahub/rikkahub)，从 `9bc0fd65` 接入 Fork 改造。感谢原作者及所有贡献者提供原生客户端、Provider 适配与工具生态。

沿用 [GNU AGPL-3.0](LICENSE)，保留上游和第三方归属。这个 Fork 的反馈与改进请提交到 [本仓库 Issues](https://github.com/LiweiDonVee/rikkahub-context/issues) 或 Pull Requests。
