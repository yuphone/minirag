# 任务清单：console-chat-pages

## 1. 页面拆分
- [x] 1.1 `PageController` 增加 `/documents`、`/admin/docs`，统一登录/改密/角色判断
- [x] 1.2 新增 `documents.html`、`admin-docs.html`；`console.html` 只留对话与导航
- [x] 1.3 三页顶部导航：对话 / 资料 / 发布授权（admin）；均可返回 `/console`

## 2. 聊天与思考
- [x] 2.1 `/console` 改消息气泡、多轮、自动滚动、Enter 发送
- [x] 2.2 `AskRequest` 增加 `thinking`；`LlmClient`/`DashScopeLlmClient` 支持 `enable_thinking` 与 `reasoning_content`
- [x] 2.3 新增 `thinking` SSE 事件，前端折叠展示；`firstTokenMs` 仍只算正式回答
- [x] 2.4 反馈按钮按每条助手消息独立；拒答/不可用不显示

## 3. 资料页
- [x] 3.1 资料列表与上传迁到 `/documents`，增加标题/docId 筛选
- [x] 3.2 管理员上传“授权给”与授权区保留

## 4. 契约与测试
- [x] 4.1 更新 `api/openapi.yaml`（AskRequest.thinking、thinking 事件）
- [x] 4.2 `PageAccessTest`：三页跳转、未登录、客户访问 admin 页
- [x] 4.3 `mvn -B verify`、`openspec validate --all --strict` 通过
- [x] 4.4 浏览器实测：导航、聊天一轮、思考模式
