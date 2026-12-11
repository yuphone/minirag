# 任务清单：eval-harness

## 1. 评测集
- [x] 1.1 50 题合成语料 + 每题 gold 文档与类型（single 35 / cross 10 / no_answer 5）
- [x] 1.2 题目与语料分开存放，报告标注"合成 / 非 B9 证据"
- [ ] 1.3 B9 前替换为真实语料题（另开变更）

## 2. 指标
- [x] 2.1 recall@20 / recall@3 / MRR@3（文档级）
- [x] 2.2 拒答准确率（no_answer 题必须拒答，其余不得误拒）
- [x] 2.3 citation_check 分布（passed/retried/refused）
- [x] 2.4 correction 率（retried / 全部回答）

## 3. 耗时
- [x] 3.1 读取 `done.timings`：retrievalMs / rerankMs / firstTokenMs
- [x] 3.2 三段分别算 P50/P95，报告不混用总耗时
- [x] 3.3 单用户口径先测，注明样本量与模型

## 4. 执行方式
- [x] 4.1 HTTP 打真实 API：登录 + CSRF + SSE
- [x] 4.2 顺序执行；单条失败不中断，原始结果落 `*.raw.json`
- [ ] 4.3 CI 3–5 题冒烟脚本（当前 CI 仍只跑 `mvn verify`）

## 5. 报告与阈值
- [x] 5.1 `docs/eval/2026-12-11.md` 首份报告
- [x] 5.2 recall@3 ≥ 0.7 判通过（本轮 1.000）
- [x] 5.3 correction > 5% 标"需复核"（本轮 0.000）
- [x] 5.4 user TTFT P95 ≤ 3s 判通过（本轮 2573ms）

## 6. 本轮发现（另开变更）
- [x] 6.1 无答案题未触发 `refusal`：已由 `refusal-layers` 修复（检索门 + 标记 + 措辞兜底），5/5 通过
- [ ] 6.2 合成语料 12 篇且关键词密集，recall 偏乐观；需真实语料重跑

## 7. 阈值与稳定性（待补）
- [ ] 7.1 独立 holdout 30–50 题，报告分布/AUC/重叠；0.177 只作实验值
- [x] 7.2 代码默认阈值降为 0.10（仅极低分早退），灰区交给标记与后置校验
- [ ] 7.3 超时分层（连接 2s / 首字 8s / 总 60s）+ 重试 + 熔断 + half-open（代码已改，half-open 测试待补）
- [ ] 7.4 正常/降级上游分组，报告 availability 与两组 TTFT
- [ ] 7.5 至少 3 次运行取中位数后再判 TTFT
- [ ] 7.6 流中断：已发 token 后失败必须发 unavailable 事件、标记未完成、禁用反馈、留审计
- [ ] 7.7 CI FakeChatModel 覆盖拒答/超时/熔断/流中断
