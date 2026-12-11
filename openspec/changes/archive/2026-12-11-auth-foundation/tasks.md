# 任务清单：auth-foundation

- [x] `V2__auth_foundation.sql`：`app_user` / `sess` / `doc` / `doc_acl` / `audit_log`
- [x] 审计只追加（触发器拦截 UPDATE/DELETE）
- [x] 自定义会话表 + 空闲 30 分钟 / 绝对 12 小时
- [x] 登录 / 登出（Cookie：HttpOnly、SameSite=Lax、生产 Secure）
- [x] 写操作 CSRF（双提交）
- [x] 失败 5 次 / 锁定 15 分钟，错误不区分账号与口令
- [x] 资料可见性（ACL 默认拒绝；内部不看发布状态；客户需 external + published）
- [x] 发布 / 下线（当前 admin）+ 审计
- [x] 导出清单（仅 admin）+ 审计
- [x] 六条验收测试：客户查内部 0 命中、未登录 401、内部发布 403、锁定、超时、登出失效
- [x] CI 使用真实 PostgreSQL 16 服务容器（pgvector 镜像），不用 H2
- [x] MFA 明确移出本变更（留给 `auth-hardening`），此处不实现
