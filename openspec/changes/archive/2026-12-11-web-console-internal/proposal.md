# 变更提案：web-console-internal

## Why
后端能力齐了，但内部成员还没有可用的界面；而且"done 前禁用反馈、correction 替换、XSS 防护"这些要求如果只写在后端，用户看不到。

## What Changes
- 登录页（`/login`）与工作台（`/console`）：资料列表、上传、回执、状态轮询；
- 提问走 **POST + fetch ReadableStream** 解析 SSE（EventSource 不支持 POST 与 CSRF 头）；
- `done` 前显示"引用校验中"并禁用复制/反馈/导出；`correction`/`refusal` 整段替换；
- 答案与引用一律 `textContent` 写入，页面无 `innerHTML`；响应加 CSP 头；
- 发布/下线入口仅管理员页面渲染，接口仍二次校验并返回 403；未登录访问工作台 302 到登录页。

## 规格影响
- `openspec/specs/web-console`：新增"流式交互""输出编码与 CSP""按角色的操作入口"三条需求。

## 不做什么
- 不改后端契约（沿用 `api/openapi.yaml` v1.0 + SSE 事件）；
- 不做客户门户；
- 不引入前端构建链（ADR-0002）。
