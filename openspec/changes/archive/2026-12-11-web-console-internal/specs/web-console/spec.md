## ADDED Requirements

### Requirement: 流式交互
工作台 SHALL 用 POST + fetch 读取 SSE（不接受 EventSource 的 GET 限制），并在 `done` 之前显示"引用校验中"、禁用复制与反馈。

#### Scenario: 首字即显示
- **WHEN** 用户提交问题
- **THEN** 第一个 `token` 到达即追加显示，不等全文

#### Scenario: 校验中状态
- **WHEN** 流仍在进行且未收到 `done`
- **THEN** 页面显示"引用校验中"，反馈按钮不可用

#### Scenario: 更正替换
- **WHEN** 收到 `correction`
- **THEN** 用完整新答案替换已显示内容，并保留新 citations

### Requirement: 输出编码与 CSP
页面 SHALL 用 `textContent` 写入一切服务端文本，SHALL NOT 使用 `innerHTML`；响应 SHALL 带 CSP 与 `nosniff`。

#### Scenario: 恶意内容
- **WHEN** 回答中出现 `<script>` 片段
- **THEN** 页面按纯文本显示，不执行

### Requirement: 按角色的操作入口
发布/下线入口 SHALL 只在管理员页面渲染；服务端 SHALL 对非管理员返回 403。

#### Scenario: 客户访问
- **WHEN** 客户登录工作台
- **THEN** 页面不渲染发布区，直接调接口也返回 403
