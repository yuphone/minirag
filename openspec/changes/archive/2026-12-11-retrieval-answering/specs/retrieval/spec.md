## ADDED Requirements

### Requirement: ACL 前置过滤
系统 SHALL 在检索 SQL 中完成 ACL 与可见性过滤，SHALL NOT 先取回再删除。

#### Scenario: 客户检索
- **WHEN** 客户账号提问
- **THEN** 候选集只含其 ACL 内、已发布的外部内容

#### Scenario: 内部检索
- **WHEN** 内部成员提问
- **THEN** 候选集含其 ACL 内的内部内容（不看发布状态）
