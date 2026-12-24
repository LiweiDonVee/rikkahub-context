# 维护与上游同步

[公开 Fork](https://github.com/LiweiDonVee/rikkahub-context) 的维护分支为 `main`。本次合并 [RikkaHub 3.4.1](https://github.com/rikkahub/rikkahub/releases/tag/3.4.1)，包含上游主线至 [920ad00c](https://github.com/rikkahub/rikkahub/commit/920ad00cbb027a7281da6341f6d776ff9b19d3b4)。

## 同步

```sh
git remote add upstream https://github.com/rikkahub/rikkahub.git
git fetch upstream
git switch main
git switch -c sync/upstream
git merge upstream/master
```

完成测试后通过 PR 合并回 `main`，保留共享历史。Spotless 基线为根 `build.gradle.kts` 中的固定上游提交。

## 重点集成点

- `ChatRequestFactory`：选择在原有条数/检查点后作用于副本，继续使用现有提示、记忆、工具与输入转换。
- 五套 Provider：`prepareRequest` 保持在最终正文和自定义合并之后，确认字符串直接用于 HTTP。
- `AgentLoop`：上下文请求使用新的输出槽，历史调用作为数据；人工工具继续由显式 Run/Continue 调度。
- `UIMessage` / `ContextPartDraft`：新增部件和重排保留来源身份，恢复与排除正确映射，旧编辑标记读取为当前人工文本。
- `ConversationSession`：所有加载中会话的写入仍经过 Session/ChatService。
- 原生预填充：保持 `presetMessages → newConversation → updateCurrentMessages`、ID/时间和字面内容；只为本地文件建立独立会话所有权。
- Room schema 35 同时接收旧 Fork 33 和上游 33/34。保留请求归档，添加分支表和上游消息索引、工作区挂载字段。
- 本地 schema 36 新增角色扮演头。37 将上游 3.4.0 的会话摘要接入当前分支。上游 schema 35 自带摘要，恢复时需补齐本项目的请求与分支表。
- 附件：可见内容、原件、工具记录和回复归档的引用参与生命周期。

同步后优先复验确认字节、历史工具不执行、当前授权、并行工具结果、预填充初始化、分支和附件归属、DeepSeek 重复导入与 Room 迁移。

## 发布

1. 在同一源代码提交上运行[构建和测试](build.md)。
2. 更新版本及 [CHANGELOG](../../CHANGELOG.md)，创建 `v<version>` 标签。
3. 在本仓库 Releases 上传 APK 和 SHA-256，写明签名类型与对应源代码版本。
4. 读回公开 release 与下载文件，核对版本、大小和摘要。

当前发布沿用已验证的 Debug 签名 APK，下载入口指向本 Fork。上游的定时 nightly 发布、私有签名/Firebase 配置和自动关闭 Issue 流程不参与本仓库发布。

保留 [LICENSE](../../LICENSE)、上游提交关系和第三方归属。
