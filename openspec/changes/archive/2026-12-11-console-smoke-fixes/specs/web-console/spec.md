## MODIFIED Requirements

### Requirement: 流式交互
工作台 SHALL 用 POST + fetch 读取 SSE（不接受 EventSource 的 GET 限制），并在 `done` 之前显示"引用校验中"、禁用复制与反馈。解析 SHALL 兼容 `event:`/`data:` 冒号后带或不带空格，因为 Spring `SseEmitter` 输出的是无空格形式。

#### Scenario: 首字即显示
- **WHEN** 用户提交问题
- **THEN** 第一个 `token` 到达即追加显示，不等全文

#### Scenario: 校验中状态
- **WHEN** 流仍在进行且未收到 `done`
- **THEN** 页面显示"引用校验中"，反馈按钮不可用

#### Scenario: 更正替换
- **WHEN** 收到 `correction`
- **THEN** 用完整新答案替换已显示内容，并保留新 citations

#### Scenario: 无空格帧
- **WHEN** 服务端发出 `event:token` 与 `data:{...}`（冒号后无空格）
- **THEN** 页面仍能追加答案、渲染引用，并在 `done` 后启用反馈

## ADDED Requirements

### Requirement: 静态资源新鲜度
工作台静态资源 SHALL 不被浏览器长期缓存，避免部署后仍执行旧脚本。

#### Scenario: 部署后刷新
- **WHEN** 服务端更新 `console.js` 后用户刷新页面
- **THEN** 浏览器取到新脚本，而不是 jar 内固定 `Last-Modified` 对应的旧缓存

### Requirement: 纯文本回答
工作台 SHALL 按纯文本展示回答，因此生成侧 SHALL 被要求不输出 Markdown 标记。

#### Scenario: 模型输出带星号
- **WHEN** 模型本会输出 `**重点**`
- **THEN** 页面不出现裸露的 Markdown 标记

### Requirement: 上传入口的角色约束
上传表单 SHALL 只对 admin 与 internal 渲染；客户角色 SHALL 只看到说明文案。

#### Scenario: 客户登录
- **WHEN** 客户打开工作台
- **THEN** 页面没有上传表单，服务端对客户上传仍返回 403
