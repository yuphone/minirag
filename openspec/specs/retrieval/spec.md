# retrieval 规格

## Purpose

给定问题找出能支撑回答的片段：先向量检索取 top-20，再重排取 top-3，且权限过滤必须发生在检索条件内部，而不是取回之后再删。

## Requirements

### Requirement: 双阶段召回
系统 SHALL 先按向量检索取 top-20，再用重排取 top-3 作为生成上下文。

#### Scenario: 正常提问
- **WHEN** 用户提出一个资料内有答案的问题
- **THEN** 期望片段出现在 top-20，并在 top-3 中至少命中一次

### Requirement: 召回门槛
系统 SHALL 在对外发布前用 20–30 题 golden set 验证 `recall@3 ≥ 0.7`；未达标不得开放对外。

#### Scenario: 未达标
- **WHEN** 评测结果低于 0.7
- **THEN** 阻止对外发布，且不得以"延迟达标"替代

### Requirement: 前置过滤
系统 SHALL 在检索条件中直接带上权限与可见性约束，禁止"先取回再过滤"。

#### Scenario: 越权内容
- **WHEN** 客户检索
- **THEN** 内部块不进入候选集，也不出现在生成的上下文中

### Requirement: ACL 前置过滤
系统 SHALL 在检索 SQL 中完成 ACL 与可见性过滤，SHALL NOT 先取回再删除。

#### Scenario: 客户检索
- **WHEN** 客户账号提问
- **THEN** 候选集只含其 ACL 内、已发布的外部内容

#### Scenario: 内部检索
- **WHEN** 内部成员提问
- **THEN** 候选集含其 ACL 内的内部内容（不看发布状态）
