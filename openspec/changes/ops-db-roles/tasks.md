# 任务清单：ops-db-roles

- [ ] 建角色 SQL 模板：`ragkb_migrator` / `ragkb_app` / `ragkb_audit_owner`
- [ ] 权限矩阵：业务表 DML、审计表仅 SELECT/INSERT、schema USAGE
- [ ] Flyway 改用 `DB_MIGRATION_USER/PASSWORD`（应用账号只跑 DML）
- [ ] 启动自检：应用账号是超级用户时告警（生产建议直接拒绝）
- [ ] 部署文档与 ops 规格更新
- [ ] 用非超级用户实测 UPDATE/DELETE/TRUNCATE 被拒
