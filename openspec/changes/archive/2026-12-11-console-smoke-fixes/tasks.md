# 任务清单：console-smoke-fixes

## 1. 缺陷修复
- [x] 1.1 `console.js` SSE 解析兼容 `event:`/`data:` 无空格形式
- [x] 1.2 生产 Flyway 配置指向 `ragkb`（`schemas` / `default-schema` / `create-schemas`）
- [x] 1.3 静态资源 `Cache-Control: no-store`
- [x] 1.4 系统提示词要求纯文本回答
- [x] 1.5 客户角色隐藏上传表单并给出说明

## 2. 验证
- [x] 2.1 `mvn -B verify`：37 条测试全绿
- [x] 2.2 真实模型浏览器冒烟：登录、上传、提问、引用、反馈、发布/下线、客户视角
- [x] 2.3 越权检查：随机 docId 引用接口返回 404
- [x] 2.4 浏览器控制台无 error/warn，无 CSP 违规
- [x] 2.5 证据与限制记录到 `docs/evidence/smoke-2026-12-11/README.md`
