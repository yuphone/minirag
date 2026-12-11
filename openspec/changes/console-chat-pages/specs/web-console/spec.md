## ADDED Requirements

### Requirement: 页面拆分与导航
工作台 SHALL 分为对话 `/console`、资料 `/documents`、发布授权 `/admin/docs` 三个页面；三页 SHALL 提供互相跳转与返回对话的导航。`/admin/docs` SHALL 仅管理员可访问，其他角色 SHALL 被重定向回 `/console`；未登录访问任一页面 SHALL 跳转登录页。

#### Scenario: 从对话进资料并返回
- **WHEN** 已登录用户点击“资料”
- **THEN** 打开 `/documents`，页面上有返回 `/console` 的入口

#### Scenario: 客户访问发布授权
- **WHEN** 客户账号访问 `/admin/docs`
- **THEN** 重定向回 `/console`，不渲染发布/授权表单

### Requirement: 聊天式对话
`/console` SHALL 以消息气泡展示多轮问答，用户消息与助手回答按轮次追加；发送后 SHALL 自动滚动到底部。每轮 SHALL 独立检索，SHALL NOT 把历史对话拼进检索问题。拒答、不可用、更正 SHALL 在对应助手气泡内替换或标记，SHALL NOT 清空其他轮次。

#### Scenario: 连续两轮
- **WHEN** 用户连续提交两个问题
- **THEN** 两轮消息都保留在对话区，第二轮不覆盖第一轮

#### Scenario: 本轮不可用
- **WHEN** 某轮返回 `unavailable`
- **THEN** 该轮显示“回答未完成”，其他轮次不受影响，且该轮不显示反馈按钮

### Requirement: 思考模式
对话页 SHALL 提供“思考模式”开关。开启时请求 SHALL 带 `thinking=true`，服务端 SHALL 向模型传递 `enable_thinking=true`，并把 `reasoning_content` 作为独立 `thinking` 事件流式下发；前端 SHALL 折叠展示思考过程。`firstTokenMs` SHALL 仍只统计正式回答（`content`）的首个 token，不把思考内容算入 TTFT。

#### Scenario: 开启思考
- **WHEN** 用户勾选思考模式并提问
- **THEN** 页面收到 `thinking` 事件并可展开查看，正式回答仍单独展示

#### Scenario: 关闭思考
- **WHEN** 用户不勾选思考模式
- **THEN** 请求 `thinking=false`，不产生 `thinking` 事件，行为与旧版一致
