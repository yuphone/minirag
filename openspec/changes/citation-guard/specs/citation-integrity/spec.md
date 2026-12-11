## ADDED Requirements

### Requirement: 重答仍越界必须拒答
系统 SHALL 在首次引用越界时以"只允许引用以下片段"重答一次；若重答仍越界，SHALL 返回拒答话术与白名单片段，SHALL NOT 将越界 id 返回给用户。

#### Scenario: 重答仍越界
- **WHEN** 第二次回答仍包含不在白名单的 `[doc#seq]`
- **THEN** 返回拒答，且响应中不出现该越界 id

#### Scenario: 重答失败
- **WHEN** 重答请求超时或返回空
- **THEN** 按拒答处理，并记录一次失败

### Requirement: 校验指标
系统 SHALL 记录拦截率、重答率、拒答率与额外延迟，指标仅用于质量改进，不对外展示。

#### Scenario: 指标可查
- **WHEN** 运维查询最近的校验指标
- **THEN** 能获得四个指标及统计区间
