## ADDED Requirements

### Requirement: 失败锁定与会话上限
系统 SHALL 在连续 5 次登录失败后锁定账号 15 分钟；会话 SHALL 在空闲 30 分钟后失效，且 SHALL 存在 12 小时的绝对上限。

#### Scenario: 连续失败
- **WHEN** 同一账号连续 5 次口令错误
- **THEN** 后续登录在 15 分钟内被拒绝

#### Scenario: 绝对上限
- **WHEN** 会话持续活跃但已满 12 小时
- **THEN** 强制重新登录

### Requirement: 高危账号多因素认证
系统 SHALL 要求拥有对外发布与下线权限的 2–3 个账号启用多因素认证。

#### Scenario: 未启用 MFA
- **WHEN** 名单内账号未完成 MFA 验证
- **THEN** 不允许执行发布或下线

### Requirement: 审计只追加
系统 SHALL 保证审计记录不可被应用账号修改或删除。

#### Scenario: 尝试删除审计
- **WHEN** 应用账号尝试删除审计行
- **THEN** 数据库拒绝该操作
