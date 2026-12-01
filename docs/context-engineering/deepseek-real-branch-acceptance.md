# DeepSeek 真实分支验收

## JVM

指定本机 DeepSeek v3 ZIP。可选的 `RIKKA_REAL_DEEPSEEK_SLICE` 会生成用于 Android 验收的临时 ZIP，其中包含选中的原始消息和所需附件。把它放在源码树外的本机临时目录。

```powershell
$env:RIKKA_REAL_DEEPSEEK_ARCHIVE = 'C:\test-data\deepseek-fixture.zip'
$env:RIKKA_REAL_DEEPSEEK_SLICE = Join-Path $env:TEMP 'rikkahub-deepseek-branch-slice.zip'
.\gradlew.bat :app:testGithubDebugUnitTest --rerun --tests '*DeepSeekRealArchiveAcceptanceTest'
```

测试先从导出结构独立计算期望，再用正式导入器读取全包。选取最小、最小分叉、多层分叉、最深和最宽五类会话，核对节点、父链接、当前端点和各端点的完整消息顺序。再用生产的消息模型做删除、独立复制、保存修改及序列化读取。日志只记录规模和阶段。

| 选样 | 节点数 | 叶端点数 | 最大路径长度 | 同一路径最多分叉数 |
|---|---:|---:|---:|---:|
| 最小 | 2 | 1 | 2 | 0 |
| 最小分叉 | 3 | 2 | 2 | 1 |
| 多层分叉 | 7 | 3 | 4 | 2 |
| 最深 | 806 | 194 | 304 | 66 |
| 最宽 | 472 | 235 | 16 | 6 |

本次全包有 4,443 个会话和 60,109 条消息。ZIP 包含 221 个可读取的附件文件。578 条附件引用在导出里没有文件路径，导入时保留缺失提示。

## Android

在任务专用模拟器安装 `assembleGithubDebug` 和 `assembleGithubDebugAndroidTest` 产物。把上述切片放进应用的 `cache`，运行以下用例。切片会重新分配会话标识，原始消息父子结构保持一致。

```powershell
adb -P 5041 -s emulator-5580 emu avd name
adb -P 5041 -s emulator-5580 shell am instrument -w -r `
  -e class me.rerere.rikkahub.data.ai.DeepSeekRealBranchAcceptanceTest `
  -e realBranchSlice selected.zip `
  me.rerere.rikkahub.context.debug.test/androidx.test.runner.AndroidJUnitRunner
```

`realBranchSlice` 是应用缓存中的文件名。可用 `adb push` 放入模拟器的临时目录，再用 `adb shell run-as me.rerere.rikkahub.context.debug cp /data/local/tmp/selected.zip cache/selected.zip` 复制到应用缓存并移除临时副本。只在核对过的任务模拟器中运行。测试清理由其创建的会话及应用缓存中的切片。

设备用例使用正式迁移器和 Room，核对重复导入、从非当前分支复制、删除共享节点后其他分支的历史、切换和回读。用例还在实际聊天页切换到旧分支，保存编辑后关闭并重开会话。请求计数器用一条中性的回环请求作对照，随后观察真实选样的保存和其他操作。

本次在 RikkaContextTest 模拟器通过设备用例。对照请求记录为 1 次，导入、切枝、删除、复制、保存与重开均未增加请求。

## APK 对照

原交付 APK 与原构建目录中的 APK 的 SHA-256 相同。用 `28ef6003` 和原工作目录的 47 项未提交源码变更在隔离副本复建。1,275 个 APK 条目中有 1,272 个逐字节一致。两个 DEX 的规范化反汇编一致，另一个原生库的差异仅在 GNU Build ID。导入器、迁移器、会话仓库、聊天服务和分支视图所在的 DEX 均逐字节一致。复建的 ARM64 和模拟器 x86_64 APK 使用同一份 DEX。
