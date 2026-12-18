# 验证记录

## 3.4.0-context.11

- GitHub Debug 的 ARM64、通用包构建与 Spotless 检查通过。两个包的签名沿用此前版本，39 个 DEX 和 32 个内置网页文件的内容逐一一致。
- AI、应用、公共网络层、媒体生成和搜索模块共通过 1,059 项 JVM 测试。需要本机真实 DeepSeek 归档的可选测试跳过。
- Android 15 x86_64 隔离模拟器安装通用包，设备上的 APK 与发布文件哈希相同。共通过 69 个不同用例，涵盖 52 个数据与会话测试、9 个工作台和角色扮演场景、8 个媒体创作场景。两个旧测试依赖过时或错误语言的按钮文本，改为读取界面资源后复测通过。
- 数据库迁移覆盖上游和 Fork 的两种版本 35，以及带角色扮演资料的版本 36。检查切换分支后的会话摘要、孤立 UTF-16 代理字符、请求归档和备份恢复。
- `ContextWorkbenchUiTest` 验证非当前分支拼接、Responses 断流后手动继续、历史提问重选、预填充编辑，另核对切换开场白、分支切换后世界书命中与请求归档。
- `MediaModelDiscoveryUiTest.gatewayStatusAndProviderCodesStayDistinctUntilManualUrlRetry` 在同一创作会话分别呈现 HTTP 502、HTTP 200 中的业务码 502 和截断响应。手动点「改用链接重试」才发送指定 URL 格式的新请求，随后下载 JPEG，原设置保持不变。
- `largeImageGenerationPreviewSaveAndReopen` 通过本地 HTTP 服务返回 9600 × 5600 的 PNG，原图 161,333,280 字节。生成只提交一次，记录、相册与重开后的 SHA-256 均与源文件一致。
- 以上网络测试使用合成数据和本地服务，未验证真实中转限制或厂商是否支持链接格式，未在实体手机上运行。

## 3.3.2-context.6

- 925 项 JVM 测试通过，1 项可选真实数据测试跳过。GitHub Debug 构建与 Spotless 检查通过。
- Android API 35 x86_64 同一应用 APK 上有 74 项不同 Android 测试通过。全量运行通过 71 项，3 项可选测试跳过，两个经修正的测试夹具定向复测通过，另有 1 项会话搜索隔离用例通过。
- 覆盖从 context.5 覆盖安装、Fork 33 和上游 34 迁移至 35、Fork 35 的旁支与请求归档恢复、Safe Mode 导出所用的只读快照回退、会话草稿重开、后台压缩和长工具步骤中间落库。
- 在 Android API 28 和 29 复验了 DeepSeek 已归档分支中的带井号附件。文件内容可读取，重复导入不改变路径。
- 从真实工作台复制分支上下文后，非流式与流式 Responses 均通过本地端点验收，保留工具配对和旁支。流式首段在放行完成事件前已显示，完整回复只归档一次。

发布资产包含 ARM64 和通用 Debug APK。运行验收使用合成数据和本地端点。真实 Provider、ARM64 真机和断流后的主动重试未做本版运行验收。

## 3.3.0-context.5

在同一套 GitHub Debug 构建上验证 Android API 35 x86_64。APK 最低支持 API 26，ARM64 和通用包使用上一版的 Debug 签名。

| 检查 | 验证结果 |
|---|---|
| JVM | common 8、ai 343、app 550，共 901 项通过 |
| Android | 58 项常规集成和界面测试通过，另行通过较新导出增补与完整 ZIP 导入复测 |
| 数据库升级 | 保留旧 Fork 33 的请求与回复归档，升级上游 33/34，验证 Room schema 35 |
| 分支与导入 | 打开当前路径、其他路径与最大消息；验证原历史、增补、重复导入、附件和回复版本 |
| 长会话保存 | 1,000 个历史节点后追加一个节点，SQLite 记录 1 次节点插入。之前的写法删除 1,000 行并重插 1,001 行 |
| 流式预览 | 合并快速更新，验证最终消息包含所有分块，取消时保留收到但尚未显示的文本 |

实际导出 ZIP 通过可选 Android 测试在本机运行。公开测试和截图使用示例数据。SQLite 写入次数和预览更新次数是受控测试结果，手机上的电量与温度尚待实测。外部 Provider 用例按显式的测试端点参数运行。

## 3.1.2-context.4

`3.1.2-context.4` 的已执行结果，日期：2026-11-10。

| 检查 | 结果 |
|---|---|
| common JVM | 8 通过 |
| ai JVM | 320 通过 |
| app JVM | 513 通过 |
| JVM 合计 | **841 通过**，零失败、错误和跳过 |
| Android 集成/UI | **23 通过** |
| GitHub Debug | arm64-v8a、x86_64、universal APK 与测试 APK 构建成功 |
| 格式与签名 | Spotless、diff whitespace、APK 签名验证通过 |

Android 测试运行在 API 35 x86_64 模拟器。截图使用应用原生主题，当前发布 APK 使用 Debug 签名。

## 测试覆盖

| 测试类 | 核心行为 |
|---|---|
| `ContextDraftTest` / `ContextEngineeringTest` | 首段思考、全文/换行、恢复、身份、排除映射、旧签名编辑标记读取、工具配对 |
| `ChatCompletionsRequestMessageTest` | 多段思考、原生 details 当前全文替换与密文 metadata 保留 |
| `RequestControlTest` / `RequestReviewGateTest` | 正文校验、确认与取消、OCR/聊天阶段、敏感字段遮蔽和 JSON 差异 |
| `RequestCancellationTest` | 请求头前及阻塞正文读取中的取消 |
| `ContextWireIntegrationTest`（5 项） | 五个生产序列化器、本地 HTTP/SSE、签名/密文/模型编辑后的确认字节、3 MiB 分块、Interactions 无签名思考、20 组实际 HTTP 错误 |
| `ContextHistoryIntegrationTest`（6 项） | 静态保存不执行、跨协议原样复制、QuickJS 独立重跑、未知工具待执行、结果清空后独立审批、回复归档与文件 |
| `ContextPresetIntegrationTest`（2 项） | 原预填充初始化、普通首发、模板修改隔离、多个 Thinking 的传输、附件 A/B 删除隔离 |
| `ContextOcrIntegrationTest`（1 项） | 改写 OCR 请求与普通附件缓存隔离 |
| `Migration_32_33_Test`（1 项） | 旧消息 JSON 保留及新表迁移 |
| `ContextInsertionTest`（JVM） | 任意节点前后、开头/结尾、空会话、选择期间追加历史、切换回复版本和锚点删除 |
| `ContextConversationPickerIntegrationTest`（1 项） | 75 条真实 Room 数据跨页、助手筛选、标题搜索、排序、排除自身及文件夹内会话 |
| `ContextWorkbenchUiTest`（7 项） | 编辑和原生预填充、助手/标题筛选排序、目标发起导入、来源发起复制、搜索位置后新建、空会话及保存无请求 |

这些测试与既有上游回归一起执行。工具测试实际运行本地 QuickJS，协议测试使用生产适配器和本地 HTTP 服务。

五种协议分别覆盖流式/非流式与 JSON/纯文本 HTTP 400 返回，共 20 组实际传输与错误报告。成功用例同时修改 Thinking、原生签名/密文和请求模型，核对确认正文与网络读回一致。

## 复现

```sh
./gradlew :common:testDebugUnitTest :ai:testDebugUnitTest :app:testGithubDebugUnitTest   :app:assembleGithubDebug :app:assembleGithubDebugAndroidTest spotlessCheck
./gradlew :app:connectedGithubDebugAndroidTest
```

`ContextRealProviderTest` 提供外部端点的显式测试入口，检查正文、网关摘要、快照和回复。它从测试中继读取模型配置，认证可留在主机；测试参数名为 `contextRealProvider`。

外部接口用例按配置的端点和模型运行；协议字段与手工 Thinking 的表示见 [Provider 说明](provider-compatibility.md)。
