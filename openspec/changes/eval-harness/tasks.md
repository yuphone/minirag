# 任务清单：eval-harness

## 1. 评测集
- [ ] 1.1 50 题合成语料 + 每题 gold 文档与类型（single/cross/no_answer）
- [ ] 1.2 题目与语料分开存放，报告标注"合成"
- [ ] 1.3 B9 前替换为真实语料题（另开变更）

## 2. 指标
- [ ] 2.1 recall@20 / recall@3 / MRR@3（文档级）
- [ ] 2.2 拒答准确率（no_answer 题必须拒答，其余不得误拒）
- [ ] 2.3 citation_check 分布（passed/retried/refused）
- [ ] 2.4 correction 率（retried / 全部回答）

## 3. 耗时
- [ ] 3.1 读取 `done.timings`：retrievalMs / rerankMs / firstTokenMs
- [ ] 3.2 三段分别算 P50/P95，报告不混用总耗时
- [ ] 3.3 单用户口径先测，注明样本量与模型

## 4. 执行方式
- [ ] 4.1 HTTP 打生产 API：登录、上传、提问、读 SSE
- [ ] 4.2 失败可重试一次并记录，不吞掉错误样本
- [ ] 4.3 CI 3–5 题冒烟脚本

## 5. 报告与阈值
- [ ] 5.1 `docs/eval/YYYY-MM-DD.md` 模板与首份报告
- [ ] 5.2 recall@3 ≥ 0.7 判通过
- [ ] 5.3 correction > 5% 标"需复核"
- [ ] 5.4 TTFT P95 ≤ 3s 判通过（单用户）
