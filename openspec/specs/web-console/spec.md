# web-console 规格（内部工作台）

## Purpose

给内部成员一个浏览器工作台：登录、查看可见范围、上传资料、提问、看引用、给反馈，并按权限提供发布与下线操作。

## Requirements

### Requirement: 账号登录
工作台 SHALL 只允许已登录的内部成员访问，未登录一律跳转登录页。

#### Scenario: 未登录访问
- **WHEN** 未登录直接访问工作台任意页面
- **THEN** 跳转登录页，且不返回任何资料内容

### Requirement: 可见范围
工作台 SHALL 展示当前账号可见的资料清单（含可见性、发布状态、最近更新时间），不展示其无权查看的资料。

#### Scenario: 内部成员
- **WHEN** 内部成员打开资料列表
- **THEN** 只看到 ACL 内的资料，且能看到"内部/可对外"标记

### Requirement: 提问与引用
工作台 SHALL 提供提问框，回答区 SHALL 显示结论与可点开的引用片段。

#### Scenario: 带引用回答
- **WHEN** 成员提交问题
- **THEN** 显示回答，每条结论可点开到原文片段

### Requirement: 反馈
工作台 SHALL 允许成员对回答标注"有用/没用/引用错了"，并附一句话说明。

#### Scenario: 标注引用错误
- **WHEN** 成员标注"引用错了"并提交
- **THEN** 记录该反馈，且不回显给其他成员

### Requirement: 发布与下线
工作台 SHALL 仅向有权限的账号显示发布/下线操作，且每次操作需二次确认。

#### Scenario: 无权限账号
- **WHEN** 无发布权限的账号查看详情页
- **THEN** 不显示发布按钮，直接调用接口返回 403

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
