# 变更提案：refusal-layers

## Why
首轮评测中 5/5 无答案题都没有触发 `refusal`：系统只在“检索结果为空”时拒答，召回总能返回不相关文档；模型文字上写了“无法回答”，前端却按正常回答展示并挂引用。这是 B5 违约。

## What Changes
1. 检索门：`ragkb.qa.min-rerank-score`（默认 0.177，0 关闭），top1 重排分数低于阈值直接拒答，不调 LLM；
2. 结构化拒答：system prompt 要求资料不足时只输出 `[[NO_ANSWER]]`，命中即拒绝，不发引用、不回传反馈；
3. 生成后兜底：答案开头 120 字含“无法回答/没有依据”等措辞时按拒答处理；引用越界仍走原有 correction/重答路径；
4. 拒答统一发 `refusal` + `done(citationCheck=refused)`，qa_log 记 `refused`；`unavailable` 与 `no_answer` 分开，便于评测区分。

## 规格影响
- `openspec/specs/answering/spec.md`：收紧“无依据不回答”，明确三层与事件行为。

## 不做什么
- 不做语义蕴含自动判定（只抽检），不宣称“引用支持结论”；
- 阈值只由 50 题合成集标定，换语料/模型必须重标；
- 不改前端渲染逻辑（refusal 已会清空答案并隐藏反馈）。

## 验收
1. 5/5 无答案题触发 `refusal`，无 citations；
2. 45/45 可答题不因阈值误拒（服务不可用单列，不算误拒）；
3. `[[NO_ANSWER]]` 与措辞兜底均有单测；
4. 报告给出 answerable / no_answer 的 top1 分数分布与阈值。
