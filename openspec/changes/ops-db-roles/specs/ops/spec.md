## ADDED Requirements

### Requirement: 数据库角色分离
生产数据库 SHALL 使用三个独立角色：`ragkb_migrator`（DDL 与函数/触发器）、`ragkb_app`（仅 DML，非超级用户）、`ragkb_audit_owner`（审计表与触发器函数所有者）。应用连接 SHALL NOT 使用超级用户；迁移连接 SHALL NOT 被应用复用。

#### Scenario: 应用账号改审计
- **WHEN** `ragkb_app` 对 `ragkb.audit_log` 执行 UPDATE 或 DELETE
- **THEN** 数据库返回 permission denied，记录不变

#### Scenario: 应用账号删审计结构
- **WHEN** `ragkb_app` 尝试 TRUNCATE 审计表或 DROP 触发器
- **THEN** 操作被拒绝

#### Scenario: 迁移与运行分离
- **WHEN** 应用启动并执行 Flyway
- **THEN** 使用 `ragkb_migrator` 连接；业务请求始终使用 `ragkb_app`
