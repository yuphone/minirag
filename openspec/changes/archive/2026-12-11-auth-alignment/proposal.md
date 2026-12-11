# 变更提案：auth-alignment

## Why
auth-hardening 落地后有三处与需求或运维口径不一致：
1. 审计保留默认 180 天，而 requirements 3.4 要求操作审计与反馈留痕 ≥ 12 个月；
2. 首个管理员只靠一次性 SQL，口令容易写进文档/聊天记录，且没有首次改密；
3. 生产三角色（migrator / app / audit owner）只在代码注释里提过，缺独立变更承载。

## What Changes
- 审计保留默认改 365 天；配置小于 365 会被抬回并告警（`AuditRetentionJob.MIN_RETENTION_DAYS`）。
- 首个管理员由启动引导创建：`RAGKB_INITIAL_ADMIN_PASSWORD` 或随机口令，`must_change_pw=true`；
  首次登录除改密/登出外一律 403 `password_change_required`；改密后轮换全部会话。
- 启动自检在冒烟账号之外，再拒绝使用已知默认口令的账号。
- 生产三角色分离列入独立 `ops-db-roles` 变更（本变更只负责应用侧）。

## 规格影响
- `openspec/specs/auth/spec.md`：审计保留期写明 ≥365 天；新增"首个管理员与强制改密"；演示账号隔离扩到默认口令。

## 不做什么
- 不做 MFA、网关限流/TLS；
- 不改 requirements 与 ADR 的硬约束；
- 不引入前端构建链。

## 验收
1. `mvn -B verify` 全绿（新增 4 条用例）；
2. 配置 `AUDIT_RETENTION_DAYS=180` 时启动告警并使用 365；
3. 空库启动自动创建管理员，日志只打印一次随机口令；
4. 首次登录只能改密；改密后旧会话 401；
5. 库中存在 `Passw0rd!` 等默认口令时启动被拒。
