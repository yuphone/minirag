## MODIFIED Requirements

### Requirement: 无依据不回答
系统 SHALL 在资料不覆盖时拒答，不得用推测补位；拒答 SHALL 通过 `refusal` 事件表达，且 SHALL NOT 下发 citations 或启用反馈。判定 SHALL 由三层组成：检索门（top1 重排分数低于阈值）、结构化标记（`[[NO_ANSWER]]`）、生成后措辞兜底。

#### Scenario: 无答案题
- **WHEN** 问题超出资料范围且 top1 重排分数低于阈值
- **THEN** 直接返回 `refusal`，不调用 LLM，也不出现具体数字或结论

#### Scenario: 模型返回标记
- **WHEN** 模型输出 `[[NO_ANSWER]]`
- **THEN** 服务端按拒答处理，不下发 citations，反馈不可用

#### Scenario: 自然语言拒答
- **WHEN** 模型未给标记但答案开头说“无法回答/没有依据”
- **THEN** 服务端仍按拒答处理，不把该回答当正常答案展示

#### Scenario: 可答题不被误拒
- **WHEN** top1 分数高于阈值且答案有合规引用
- **THEN** 正常返回答案与 citations
