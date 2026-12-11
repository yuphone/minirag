# 变更提案：ops-db-roles

## Why
`REVOKE UPDATE/DELETE` 对超级用户无效；本机与 CI 的 PostgreSQL 用户是超级用户，所以"审计只能 INSERT"目前只靠触发器，应用账号仍可 DROP 触发器或 TRUNCATE。生产必须做三角色分离，否则审计不可信。

## What Changes
- 新增三个数据库角色：
  - `ragkb_migrator`：执行 Flyway DDL、创建/替换函数与触发器；
  - `ragkb_app`：仅 DML（`SELECT/INSERT/UPDATE/DELETE` 业务表，审计表仅 `SELECT/INSERT`），非超级用户；
  - `ragkb_audit_owner`：审计表与触发器函数所有者（已存在）。
- Flyway 使用 `ragkb_migrator` 连接（新增 `DB_MIGRATION_USER/PASSWORD` 配置）；应用使用 `ragkb_app`。
- 权限矩阵写入 ops 规格；部署检查项加入"应用账号不是超级用户"。

## 规格影响
- `openspec/specs/ops/spec.md`：新增"数据库角色分离"要求与验收口径。

## 不做什么
- 不在本变更里改 TLS/网关限流（另项）；
- 不迁移现有数据；只在部署文档给出建角色与授权的 SQL 模板。

## 验收
1. `ragkb_app` 对 `ragkb.audit_log` 的 UPDATE/DELETE 返回 permission denied；
2. `ragkb_app` 无法 DROP 触发器或 TRUNCATE 审计表；
3. `ragkb_migrator` 可执行迁移，但默认不被应用使用；
4. 权限矩阵与回滚步骤写入 ops 规格与部署文档。
