# 设计：auth-foundation

## 会话模型：自定义 sess 表（不引入 Spring Session）

| 方案 | 结论 |
| --- | --- |
| Spring Session JDBC | 需要额外 starter 与自己的表结构，超时策略要通过配置绕；两套机制并存时容易"哪套生效说不清" |
| **自定义 sess 表（采用）** | 一张表、两条 SQL 就能说清空闲/绝对超时；登出即删行，旧 cookie 立刻失效；实现与验收口径一一对应 |

表结构见 `server/src/main/resources/db/migration/V2__auth_foundation.sql`；`sess` 存 `token / user_id / csrf / created_at / last_seen`。

## 超时与锁定

- 空闲 30 分钟：`last_seen` 超过阈值即删会话（每次访问滑动更新）；
- 绝对 12 小时：`created_at` 超过阈值即删会话，**不因活跃延长**；
- 登录失败 5 次锁 15 分钟：计数在 `app_user.failed_count`，锁定时间在 `locked_until`；
- 锁定期内即使口令正确也拒绝，且返回与口令错误相同的 401 文案。

## Cookie 与 CSRF

- `SID`：HttpOnly、Path=/、SameSite=Lax，生产加 Secure；
- `XSRF-TOKEN`：可被 JS 读取，双提交模式；写操作要求 `X-XSRF-TOKEN` 与 `sess.csrf` 相等；
- 登录接口本身免 CSRF（此时还没有会话）。

## ACL 语义

`doc_acl` 默认拒绝；内部角色在 ACL 内**不看发布状态**（发布只管对外）；客户必须同时满足 ACL + `visibility='external'` + `published=true`。

## 审计

只提供 append；数据库侧用触发器拦住 `UPDATE/DELETE`（SQLSTATE 触发异常），应用层不暴露改删接口。

## 不在本变更

MFA（见 `auth-hardening`）、名单细化（当前 admin 即可发布）、TLS 与限流（ops）。
