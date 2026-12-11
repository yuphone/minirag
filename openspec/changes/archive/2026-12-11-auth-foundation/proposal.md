# 变更提案：auth-foundation

## Why
bootstrap 只有空壳；没有账号、角色、分级与审计，后续上传/检索都无法安全落地。

## 范围
- 表：`app_user`、`sess`、`doc`（可见性/发布状态在此先建，内容字段留到 ingestion）、`doc_acl`、`audit_log`；
- 登录、会话、角色判定、内容分级、按人授权、六类审计写入；
- 迁移：`V2__auth_foundation.sql`（bootstrap 的 V1 只建 schema）。

## 不做
- 失败锁定、会话上限、MFA、TLS（属 auth-hardening）；
- 任何检索与生成逻辑。

## 验收
- 六项能力有接口级证据；
- 越权三例（未登录、客户查内部、客户发布）全部被拒且留痕；
- 单测覆盖"内部角色可见内部文档、客户不可见"这一分支。
