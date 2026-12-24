# RikkaHub Context Engineering

**上下文完全由你掌控，下一步由你決定。**

基於 [RikkaHub](https://github.com/rikkahub/rikkahub) 的原生 Android 上下文工程工作台。自由編輯訊息、Thinking、工具呼叫與結果，跨對話組合資訊，選擇本次攜帶的內容，並在傳送前檢查、修改真正的請求正文。

編輯、選擇、執行與繼續各自獨立，由你調度。歷史訊息、新插入訊息及助手預填充共用完整內容編輯器，支援新增思考、刪除、排序、復原與全文編輯。

在聊天的「分支樹」中切換路徑和回覆版本。使用「備份與還原 → 匯入匯出 → DeepSeek」，可把匯出 ZIP 的所有分支、推理和可用附件增量匯入同一個「DeepSeek 聊天記錄」助理。

## 從請求建立上下文

由聊天選單匯入 JSON，選取訊息與插入位置，再切換到結構檢視。送出前可以編輯完整請求，送出後可在請求紀錄核對。模式注入可直接選取工具與結果，聊天中也能切換圖片或影片模型。核心助手可按需啟用，協助整理其他對話。

[操作指南與六份範例（簡體中文）](docs/context/README.md) · [下載 JSON 範例](https://github.com/LiweiDonVee/rikkahub-context/releases/download/v3.4.1-context.25/RikkaHub-Context-JSON-examples.zip)

## 下載與文件

- [下載 3.4.1-context.25 APK](https://github.com/LiweiDonVee/rikkahub-context/releases/tag/v3.4.1-context.25)：Android 8.0 / API 26 以上，提供 ARM64 與通用版本，使用 Debug 簽章。
- [完整介紹（簡體中文）](README.md) · [English](README_EN.md)
- [使用指南（簡體中文）](docs/context-engineering/user-guide.zh-CN.md)
- [建置指南](docs/context-engineering/build.md) · [Provider 說明](docs/context-engineering/provider-compatibility.md)
- [驗證記錄](docs/context-engineering/testing.md)：涵蓋匯入、分支、增量儲存、預填與請求傳輸。
- [更新記錄](CHANGELOG.md) · [問題回報](https://github.com/LiweiDonVee/rikkahub-context/issues)

獨立套件可與官方 RikkaHub 並存；沿用原有助手預設聊天訊息與新對話初始化機制，保留角色、順序及未修改內容。

## 上游與授權

感謝 [rikkahub/rikkahub](https://github.com/rikkahub/rikkahub) 的原作者與貢獻者。本 Fork 從 `9bc0fd65` 接入改造，沿用 [GNU AGPL-3.0](LICENSE)，保留上游及第三方歸屬。
