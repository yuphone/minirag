# 变更提案：bootstrap-ragkb

## Why
需要一个可编译、可部署、可观测的空壳，后续所有变更（引用校验、权限硬化）都挂在它上面；现在只有 Spike 代码，没有生产骨架。

## What Changes
- 新建 `server/` Maven 模块（Spring Boot 3.x、Java 18）；
- 配置外置（环境变量），不提交任何密钥；
- Flyway 建立基线（仅 schema，不建业务表）；
- `/healthz` 存活探针（不探数据库，避免无库时误报）；
- CI：`mvn -B verify`（不连数据库）。

## 规格影响
- `openspec/specs/web-console/spec.md`、`openspec/specs/customer-portal/spec.md`：两套前端分别立规格（本变更只做占位页）
- `api/openapi.yaml`：冻结 v1.0 契约，后续改动必须走 change
- `openspec/specs/ops/spec.md`：新增"存活探针"约束（见 change 内 delta）。

## 不做什么
- 不写业务逻辑（检索、生成、权限判定都不在此变更）；
- 不建业务表（表结构随各自能力变更引入）；
- 不改 `requirements.md` 与 ADR 的硬约束。

## 验收
1. `mvn -B verify` 通过；
2. 启动后 `GET /healthz` 返回 200 与 `status=UP`；
3. 无数据库时启动不崩（Flyway 允许跳过或报告清晰错误）；
4. CI 在无密钥环境可跑通。

## 回滚
删除 `server/` 与 CI 文件即可，无数据变更。
