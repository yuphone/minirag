## ADDED Requirements

### Requirement: 资料授权管理
系统 SHALL 提供仅管理员可用的资料授权接口，按用户名对 `doc_acl` 批量授予或撤销访问权，并在响应中区分已变更、已存在/未授权与未知用户；授权与取消授权 SHALL 写入审计，未知用户名 SHALL NOT 被静默忽略。

#### Scenario: 授权后内部用户可见
- **WHEN** 管理员对某份 `internal` 资料授权 `pilot_internal`
- **THEN** 该用户下一次资料列表与检索立即包含这份资料，无需重新上传

#### Scenario: 客户仍受发布门约束
- **WHEN** 管理员对某份 `external` 但未发布的资料授权客户账号
- **THEN** 客户列表仍不显示该资料，直到它被发布

#### Scenario: 非管理员调用
- **WHEN** 非管理员调用授权或取消授权接口
- **THEN** 返回 403，并记录一条 `acl.grant`/`acl.revoke` 的 `denied-role` 审计

#### Scenario: 未知用户名
- **WHEN** 授权请求包含不存在的用户名
- **THEN** 已存在的用户正常授权，未知用户名出现在 `unknown` 数组中返回，不返回 500

#### Scenario: 文档不存在
- **WHEN** 对不存在的 `docId` 调用授权接口
- **THEN** 返回 404，且不写入任何 `doc_acl` 行
