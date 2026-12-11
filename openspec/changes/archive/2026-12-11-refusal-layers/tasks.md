# 任务清单：refusal-layers

- [x] 1.1 重排接口返回分数（Scored），DashScope 解析 relevance_score
- [x] 1.2 检索门：top1 < `ragkb.qa.min-rerank-score` 直接拒答，不调 LLM
- [x] 1.3 阈值 0.177 由 50 题合成集标定；报告给出分布
- [x] 2.1 system prompt 要求资料不足只输出 `[[NO_ANSWER]]`
- [x] 2.2 服务端命中标记即拒答，无引用、无反馈
- [x] 3.1 生成后措辞兜底（前 120 字）
- [x] 3.2 单测：标记拒答、自然语言拒答、原有越界重答不回归
- [x] 4.1 评测重跑：no_answer 5/5、可答题无误拒（服务不可用单列）
- [x] 4.2 报告写清阈值余量仅约 0.003，换语料需重标
