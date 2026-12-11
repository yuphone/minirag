# eval-harness 归档说明（2026-12-11）

归档时任务清单共 26 项，实际完成 23 项。归档命令使用了 `-y`，跳过了“3 项未完成”的提示，这是流程错误；现更正如下，**未勾选任何未完成任务**。

## 移出归档的任务（moved to）

| 原编号 | 任务 | moved to | 说明 |
| --- | --- | --- | --- |
| 1.3 | B9 前替换为真实语料题 | `real-corpus-eval`（待开） | 真实语料尚未收集，不在本变更内完成 |
| 6.2 | 合成语料 12 篇且关键词密集，recall 偏乐观；需真实语料重跑 | `real-corpus-eval`（待开） | 与 1.3 同一件事：用真实语料重跑 recall@3 / AUC / 拒答 |
| 7.6 | 流中断：已发 token 后失败必须发 unavailable、标记未完成、禁用反馈、留审计 | `customer-portal`（含浏览器级端到端验收） | 服务端 `unavailable(partial)`、qa_log、审计已有 `QaPipelineTest` 覆盖，`console.js` 已实现“未完成 + 禁用反馈”；缺浏览器级验证，故未勾 |

上述三项已从 `tasks.md` 移除，本说明为唯一登记处；归档任务现为 **23/23**。`openspec validate --archived` 应以本变更为通过；后续如发现失败，修任务清单或补验证，不得把未完成项直接勾上。

口径、holdout 漏拒（`hn08` → `refusal-hardening`）与 B9 阻塞项见 `docs/eval/closure-plan.md` 的“收口确认”一节。
