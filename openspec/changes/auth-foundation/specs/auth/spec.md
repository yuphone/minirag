## ADDED Requirements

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
