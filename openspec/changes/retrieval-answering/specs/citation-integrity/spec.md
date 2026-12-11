## ADDED Requirements

### Requirement: 流式后的引用校验
系统 SHALL 在生成完成后校验引用，越界时以 `correction` 事件替换已显示回答；重答仍越界或重答失败时以 `refusal` 事件终止。

#### Scenario: 越界后更正
- **WHEN** 回答引用了不在 top-k 内的 id
- **THEN** 下发 `correction`，前端替换原回答

#### Scenario: 重答仍越界
- **WHEN** 重答仍含越界 id
- **THEN** 下发 `refusal`，不返回伪造 id

### Requirement: 前端替换语义
系统 SHALL 在契约中声明 `correction` 与 `refusal` 为"替换"而非"追加"，且前端 SHALL 按此实现。

#### Scenario: 契约检查
- **WHEN** 前端接入 SSE
- **THEN** `correction` 到达时替换回答区内容，并提示"已更正"
