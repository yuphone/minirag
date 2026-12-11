# 内部工作台浏览器冒烟记录（2026-12-11）

## 环境

- 服务：`server/target/ragkb-server-0.1.0-SNAPSHOT.jar`，`http://127.0.0.1:8080`
- 数据库：Docker `pg-rag`（PostgreSQL 16.16 + pgvector 1.0.0），库 `ragkb`，Flyway 历史表在 `ragkb` schema
- 模型：`.env` 中的真实百炼配置（`qwen4-max` / `text-embedding-v4` / `gte-rerank-v2`），未使用假模型
- 浏览器：IDE 内置 Chrome（Chromium 142）
- 账号（冒烟专用，仅存在于本地库；冒烟结束后已删除，启动自检会拦截同名账号）：
  - `admin_smoke` / admin
  - `internal_smoke` / internal
  - `customer_smoke` / customer

## 步骤与结果

| 步骤 | 结果 | 证据 |
| --- | --- | --- |
| 打开 `/login` | 登录卡片正常渲染 | `01-login.png` |
| internal 登录 | 跳转 `/console`，顶部显示 `internal_smoke（internal）` | — |
| 上传 `星火知识库运维手册.md`（1331 B） | 回执“已收下，处理中…”，列表出现 `internal · 未发布 · ready` | `02-console-uploaded.png` |
| 提问“检索接口 P95 延迟超过多少会触发 P2 告警？” | 答案正确（1500 毫秒 / 5 分钟），引用链接 `[docId#0]`，`done` 后反馈按钮可用 | `03-answer-citations-feedback.png` |
| 点开引用接口 | 本人资料 200 且返回片段；随机 docId 返回 404 `{"code":"not_found"}`（不泄露存在性） | — |
| 反馈 | 首次“已记录，谢谢”，重复点击“已反馈过”（409） | 同上 |
| admin 登录 | 出现“发布 / 下线（管理员）”区，无客户可见性旁路 | `04-admin-publish.png` |
| admin 发布 external 资料 | 提示“已发布”，`doc.published=true`，审计 `publish ... ok` | 同上 |
| customer 登录 | 仅看到已授权且已发布的 external 资料；无发布区；提问正确回答“2C2G” | `05-customer-answer.png` |
| admin 下线后 customer 刷新 | 资料列表为空；提问返回“资料中没有可支撑该问题的内容。”且无引用、反馈隐藏 | — |
| customer 页面最终态 | 上传表单不再渲染，显示“客户账号只能查看已授权且已发布的资料” | `06-customer-no-upload.png` |
| 控制台 | 无 error / warn，无 CSP 违规 | — |

## 冒烟中发现并修复的缺陷

1. **SSE 帧解析整条失效（严重）**：Spring `SseEmitter` 输出 `event:token` / `data:{...}`（冒号后无空格），`console.js` 只匹配 `event: ` / `data: `，导致答案与引用永远空白，`done` 也不触发、反馈一直禁用。已改为兼容有无空格，并只剥一个前导空格。
2. **启动即失败（部署阻塞）**：生产配置未把 Flyway 历史表指向 `ragkb`，而 `public` 有 Spike 遗留表，启动报 `Found non-empty schema(s) "public" but no schema history table`。测试配置早已有 `schemas: ragkb`，生产漏配。已补齐 `schemas/default-schema/create-schemas`。
3. **静态资源长期陈旧**：jar 内静态资源 `Last-Modified` 固定为 1980，浏览器复用旧 `console.js`，修复后页面仍跑旧逻辑。已加 `spring.web.resources.cache.cachecontrol.no-store: true`。
4. **Markdown 原样显示**：模型输出 `**1500 毫秒**`，页面只用 `textContent`，星号直接可见。已在系统提示词要求纯文本回答。
5. **客户看到不可用的上传入口**：服务端对客户上传返回 403，页面却渲染上传表单。已按角色隐藏并给出提示。

## 未验证 / 不可声称

- 首字延迟单次观测约 1.2–3.8 s（含检索与重排），**不是** TTFT 的 P50/P95，也没有跑 20–30 题评测集。
- 2C2G / 20 并发 / 5000 份资料的容量口径仍未压测。
- 客户门户（B9）未开启；本次客户视角仅用于对照内部工作台的角色渲染。
- 上传进浏览器时文件通过页面内 `DataTransfer` 注入（自动化工具不允许直接设置 file input），表单提交、`FormData`、服务端校验与入库均为真实链路。

## 复现命令

```bash
# 1) 数据库与迁移：启动服务即执行（需 .env）
cd server && mvn -B verify

# 2) 本机启动（真实模型）
set -a && . ../.env && set +a
/Users/xuyupeng/Dev/Envs/java/jdk-18.0.2.1.jdk/Contents/Home/bin/java -jar target/ragkb-server-0.1.0-SNAPSHOT.jar

# 3) 冒烟账号（BCrypt，口令 Smoke2026!ragkb）
#    见本文“环境”一节；生产环境不应保留这些账号
```
