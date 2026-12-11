# 项目约定（OpenSpec）

- 上游单一事实源：`docs/requirements.md`（v0.2.4）与 `docs/adr/0001-tencent-cloud-plus-bailian-api.md`（v2.1）、`docs/adr/0002-frontend-thymeleaf.md`。
- 接口契约以 `api/openapi.yaml` 为准（已冻结）；改契约必须走 change。
- 规格（specs/）描述"系统必须做什么"，不写实现；实现选择写进 ADR 或 design。
- 每个变更（changes/）必须回答：为什么改、改哪些规格、怎么验收、回滚方式。
- 不得在规格里写具体框架/类名；不得把未验证的指标写成事实（2C2G、20 并发、5,000 份）。
- Spike 代码在 `spikes/`，不合并 `main`；生产代码在 `server/`。

## 生产序列（每个都是一次 change）

1. `bootstrap-ragkb`：骨架、配置、Flyway、`/healthz`、占位页、CI（不写业务）
2. `auth-foundation`：登录、角色、内容分级、按人授权、审计骨架
3. `ingestion`：上传、解析、切块（500/50）、入库
4. `retrieval-answering`：检索 top20 → 重排 top3 → 生成 + 引用
5. `web-console-internal`：内部工作台（两套前端之一）
6. `customer-portal`：客户门户（只读、已发布内容）
7. `auth-hardening` / `ops` / `eval`：7 项缺口、值班与演练、评测集

## 前端
两套前端，不是一套：`web-console`（内部）与 `customer-portal`（外部）。v1 用 Thymeleaf + 原生 JS，见 ADR-0002。
