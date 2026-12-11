# citation-integrity 规格

## Purpose

保证每条引用都能被核对：引用格式统一为 [doc#seq]，且必须属于本次检索的 top-k；同时明确"引用合法"不等于"结论已验证"。

## Requirements

### Requirement: 引用格式
系统 SHALL 只输出 `[doc_id#seq]` 形式，且该 id SHALL 属于本次检索的 top-k。

#### Scenario: 越界引用
- **WHEN** 回答中出现不在白名单的 id
- **THEN** 判定为不通过，进入重答流程

### Requirement: 重答与拒答
系统 SHALL 在首次越界时用"只允许引用以下片段"重答一次；仍越界则拒答或只返回引用列表。

#### Scenario: 重答仍越界
- **WHEN** 第二次回答仍包含越界 id
- **THEN** 返回拒答话术 + 白名单片段，不输出伪造 id

### Requirement: 能力边界声明
系统 SHALL NOT 将"引用校验通过"表述为"答案已验证"；后者需抽检或蕴含判定。

#### Scenario: 对外话术
- **WHEN** 对外说明质量保障
- **THEN** 只声明"引用可核对"，不声明"内容已验证"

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
