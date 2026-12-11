## ADDED Requirements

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
