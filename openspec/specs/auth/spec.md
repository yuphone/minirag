# auth 规格

## Purpose

所有访问者（内部成员与外部客户）一律账号授权，按"人 + 角色/分组 + 内容分级"判定可见范围，并为登录、检索、发布、下线、授权与导出留下可追溯的审计记录。

## Requirements

### Requirement: 一律登录
系统 SHALL 要求所有访问者登录，不提供匿名访问、公开分享链接或免登录查看。

#### Scenario: 未登录访问
- **WHEN** 未携带有效会话访问任何内容接口
- **THEN** 返回 401，并记录一条 `query denied-unauthenticated` 审计

### Requirement: 可见性判定
系统 SHALL 在检索层（而非取回后过滤）执行权限判定：内部角色在 ACL 内可见全部内容；外部客户 SHALL 同时满足 ACL、内容分级为"可对外"、且已发布。

#### Scenario: 客户问到内部文档
- **WHEN** 客户提问，其答案只存在于内部文档
- **THEN** 返回结果中 internal 文档命中数为 0，且不透露该文档存在

### Requirement: 账号生命周期
系统 SHALL 支持开通、停用、删除三种操作，停用或删除后其可见范围与会话即时失效。

#### Scenario: 客户离场
- **WHEN** 管理员停用某客户账号
- **THEN** 该账号现有会话立即失效，后续请求返回 401

### Requirement: 审计
系统 SHALL 记录登录、检索、发布、下线、授权变更、导出六类操作，字段包含操作者、动作、对象、结果、时间。

#### Scenario: 拒绝也要留痕
- **WHEN** 非管理员尝试发布
- **THEN** 返回 403，且审计中存在 `publish denied-role`

### Requirement: 登录与登出
系统 SHALL 提供登录与登出；登录失败与账号不存在 SHALL 返回同一 401，不区分原因。

#### Scenario: 口令错误
- **WHEN** 提交错误口令
- **THEN** 返回 401，审计记 `login denied`，响应不透露账号是否存在

#### Scenario: 登出
- **WHEN** 已登录用户登出
- **THEN** 当前会话立即失效，后续请求返回 401

### Requirement: 内容分级与按人授权
系统 SHALL 为每份资料记录可见性（内部 / 可对外），并按人授权；客户账号 SHALL 只命中"已对外发布"的内容。

#### Scenario: 客户命中内部文档
- **WHEN** 客户提问，答案只存在于内部资料
- **THEN** 命中数为 0，且不透露该资料存在

### Requirement: 发布与下线
系统 SHALL 仅允许名单内账号执行发布与下线，并记录操作人、时间与对象。

#### Scenario: 错误角色
- **WHEN** 内部普通成员调用发布接口
- **THEN** 返回 403，并记录 `publish denied-role`
