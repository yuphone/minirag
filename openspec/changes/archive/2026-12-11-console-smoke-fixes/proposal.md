# 变更提案：console-smoke-fixes

## Why
2026-12-11 用真实模型做浏览器冒烟时发现：SSE 帧解析整条失效（页面答案与引用永远空白）、生产 Flyway 配置在 `public` 有遗留表时启动即失败、jar 内静态资源被浏览器长期缓存、模型 Markdown 原样显示、客户看到不可用的上传入口。这些问题单测覆盖不到，必须先修复再进入 auth-hardening。

## What Changes
- `console.js` 的 SSE 解析兼容 `event:`/`data:` 冒号后无空格（Spring `SseEmitter` 的实际输出）；
- 生产配置把 Flyway 历史表与业务对象统一放 `ragkb`，并在 `public` 非空时仍能启动；
- 静态资源配置 `no-store`，避免部署后仍跑旧 JS/CSS；
- 系统提示词要求纯文本回答，不输出 Markdown 标记；
- 客户角色不渲染上传表单，改为提示联系管理员；
- 记录冒烟步骤、截图与已知限制。

## 规格影响
- `openspec/specs/web-console/spec.md`：补充 SSE 帧容错、静态资源新鲜度、纯文本输出，以及上传入口的角色约束。

## 不做什么
- 不改 SSE 协议本身（`event:`/`data:` 均为合法帧格式）；
- 不引入前端构建链或 Markdown 渲染器（ADR-0002）；
- 不改模型、不改检索参数，本节观测不作为 TTFT 或容量结论。

## 验收
1. `mvn -B verify` 全绿（37 条）；
2. 浏览器中 internal 提问能看到答案、引用与反馈；客户提问外部资料同样可用；
3. 下线后客户列表为空，提问走拒答且不显示反馈；
4. 浏览器控制台无 error/warn，无 CSP 违规。
