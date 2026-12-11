# 任务清单：retrieval-answering

- [ ] `V5__qa_log.sql`：qa_log(answer_id, question, answer, citations jsonb, model, ttft_ms, total_ms, citation_check)
- [ ] 检索：ACL 前置过滤 top20（SQL 内过滤）+ 重排 top3
- [ ] 生成：qwen-plus + enable_thinking=false / max_tokens=1024 / temp=0.2
- [ ] SSE 四事件（token/citations/correction/refusal/done），首字不缓冲
- [ ] CitationGuard Java 移植（抽取/白名单/重答/拒答）+ 单测
- [ ] 反馈接口（幂等：同账号同回答只记一次）
- [ ] qa_log 落库 + 审计 query
- [ ] 测试：ACL 隔离、recall 报告、越界拦截、重答仍越界→拒答、无答案拒答、反馈幂等、SSE 首字、审计
- [ ] CI 覆盖 openspec validate + mvn verify（已具备）
