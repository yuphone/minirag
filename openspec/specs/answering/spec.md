# answering 规格

## Purpose

基于检索到的片段生成可核对的成文回答；资料不覆盖时明确说"没有"，部分覆盖时说清缺哪一块，不允许用推测补位。

## Requirements

### Requirement: 成文回答
系统 SHALL 返回一段成文回答，而不是链接或标题列表。

#### Scenario: 单跳问题
- **WHEN** 用户提问且资料覆盖
- **THEN** 返回结论 + 引用，字数控制在可读范围

### Requirement: 无依据不回答
系统 SHALL 在资料不覆盖时明确说明"现有资料没有这方面内容"，不得用推测补位。

#### Scenario: 无答案题
- **WHEN** 问题超出资料范围
- **THEN** 回答拒答，且不出现具体数字或结论

### Requirement: 答不全要说明
系统 SHALL 在仅部分覆盖时说明已覆盖与缺失部分。

#### Scenario: 部分覆盖
- **WHEN** 资料只回答了问题的一半
- **THEN** 回答指出缺哪一部分

### Requirement: 流式回答
系统 SHALL 以 SSE 逐 token 下发回答，SHALL NOT 在生成完成后再整段发送。

#### Scenario: 首字
- **WHEN** 用户发起提问
- **THEN** 首个 `token` 事件在生成开始时即到达，不等全文完成

#### Scenario: 引用事件
- **WHEN** 生成完成
- **THEN** 下发 `citations` 事件，包含本次引用的块与标题

### Requirement: 无答案拒答
系统 SHALL 在资料不覆盖时下发 `refusal` 事件，且不得输出具体数字或承诺。

#### Scenario: 超范围问题
- **WHEN** 问题在库内无依据
- **THEN** 收到 `refusal`，`reason=no_answer`
