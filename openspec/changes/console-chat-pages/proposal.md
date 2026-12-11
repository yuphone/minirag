# 变更提案：console-chat-pages

## Why
`/console` 现在把资料列表、上传、提问、发布/授权堆在一页：真实语料入库后列表有 400+ 条，页面很长；提问仍是一次性表单，不像对话；发布/授权也只有管理员用，却和日常提问混在一起。模型支持 `enable_thinking`，但客户端把开关写死为 false，思考过程无法查看。

## What Changes
- 页面拆分：
  - `/console` 只保留对话；
  - `/documents` 放资料列表、筛选与上传；
  - `/admin/docs` 放发布/授权（仅 admin）。
  - 三个页面用顶部导航互相跳转，均可回 `/console`；未登录仍跳 `/login`，客户访问 `/admin/docs` 回 `/console`。
- `/console` 改为聊天式：用户/助手消息气泡、连续多轮展示、自动滚动、Enter 发送（Shift+Enter 换行）；每轮仍独立检索，不把历史拼进检索问题。
- 思考模式：对话页增加开关；请求体 `thinking=true` 时服务端向百炼传 `enable_thinking=true`，把 `reasoning_content` 作为独立 `thinking` SSE 事件下发，前端折叠展示；`firstTokenMs` 仍只算正式回答首字。
- 资料页增加标题/docId 筛选；上传与授权保持原能力。
- 更新 `api/openapi.yaml` 的 AskRequest 与 SSE 事件说明。

## 规格影响
- `openspec/specs/web-console/spec.md` 新增“页面拆分与导航”“聊天式对话”“思考模式”要求；原提问/引用/反馈/发布要求继续有效。

## 不做什么
- 不做服务端会话记忆（多轮只是界面历史，每轮独立检索）；
- 不做流式思考的持久化或审计内容留存；
- 不改检索、拒答、引用校验与发布规则。

## 验收
1. `/console`、`/documents`、`/admin/docs` 登录后可互相跳转并返回；未登录跳登录页；客户打不开 `/admin/docs`。
2. `/console` 可连续提问，消息按轮次展示；拒答/不可用/更正仍在对应气泡内正确替换。
3. 勾选“思考模式”时收到 `thinking` 事件并折叠展示；不勾选时行为与现在一致。
4. `mvn -B verify` 与 `openspec validate --all --strict` 通过；浏览器实测三页导航与一轮问答。
