# 内部试点计划（2026-12-11）

> 状态：ADR 已 Accepted，**仅内部试点**；**B9 关闭，不对外**。
> 周期：2–4 周（第 2 周末做一次继续/收敛判断）；用户：10–20 名内部成员。
> 目标：用真实文档与真实问题验证可用性、引用与拒答，并为 `real-corpus-eval` 积累 50 个真实问题。试点结果不作为 B9 证据，也不作为并发/容量结论。

## 1. 边界（不做什么）

- B9 保持关闭；不创建客户账号，不做对外入口；`external` 资料只入库、**暂不发布**。
- 不验证 2C2G、20 并发、5,000 份规模；不写“已满足 20 并发首字 3 秒”。
- 当前摄取只支持 UTF-8 `.txt` / `.md`、单文件 ≤2MB；PDF/Office 不在本试点内。
- `customer-portal`、TLS/HTTPS、DB+文件备份恢复演练、`ops-db-roles` 不在本试点内完成；其中 TLS 与备份演练列入 B9 前置。
- 不把试点中的单次延迟、个别回答当成质量结论；问题与指标口径以周报为准。

## 2. 语料与上传

- 已就位：`data/real-corpus/` 下 **400 份**真实文档（200 `.txt` / 200 `.md`，6 个部门，全部 UTF-8，最大约 8.4KB，均小于 2MB）。
- 种子只取 **50–100 份**：按人力资源部、行政部、财务部、采购部、销售部、总裁办分层；优先选能覆盖 `docs/pilot/questions-50.md` 的制度，确保**每题至少 1 篇 gold 文档在种子里**，再补 10–50 篇做干扰与泛化。
- 可见性：默认 `internal`；另选 5–10 份标 `external` 但 `published=false`，用于验证发布/下线流程，不对外可见。
- 上传：工作台顶部“资料”页（`/documents`），或直接 `POST /api/v1/documents`；上传后确认 `ready`，抽查 10 篇引用能回到原文。
- 批量入库：用 `eval/upload_corpus.py`（上传 → 等 `ready` → 授权 → 写 manifest）；例如按部门分批：
  `PILOT_ADMIN_PASSWORD='…' python3 eval/upload_corpus.py --match 人力资源部 --grant pilot_admin,pilot_internal`。
  单份上传也可在页面“授权给”里填用户名，上传成功后自动授权。
- 授权：仅 admin；页面“发布 / 授权”可查看/授权/取消授权；API 为
  `GET /api/v1/documents/{docId}/acl`、`POST …/acl/grant`、`POST …/acl/revoke`。
- 原始文件留在 `data/`（已被 `.gitignore` 忽略）；`upload_corpus.py` 会写本地 `data/real-corpus/manifest.csv`，记录文件名、部门、docId、可见性、是否 gold，**不提交**。
- 周报不粘贴文档正文、客户名称或截图；只写问题 ID、指标与失败类型。

## 3. 用户与账号

- 10–20 名内部成员，覆盖 6 个部门；1 名 admin 负责上传与发布/下线，其余为 `internal`。
- 不建 customer 账号；客户视角不参与本试点。
- 开始前完成登录、改密、权限与停用即时失效的冒烟；账号清单由试点负责人维护。

## 4. 节奏

| 阶段 | 动作 | 产出 |
| --- | --- | --- |
| Week 0 | 建账号；按 50 题选 50–100 份文档；上传至 `ready`；做 10 题基线（含 TTFT 重放）；确认引用/反馈可用 | 基线记录、manifest |
| Week 1–4 | 每周 10–20 个真实问题；用户自然提问；周内可随时反馈；周五汇总 | `docs/pilot/week-N.md` |
| 第 2 周末 | 看参与度与数据质量，决定继续到 4 周还是收敛 | 阶段判断 |
| 结束 | 汇总指标、失败与拒答案例；把 50 题交给 `real-corpus-eval` | `docs/pilot/summary.md` |

- 问题来源：`docs/pilot/questions-50.md` 轮换 + 用户新增；同一用户不重复问同一题。
- 每周另加 5–10 个 **no_answer 探针**（种子里确无答案），用于计算拒答正确率；不要把探针混进“有用率”分母。
- 反馈按钮三档：有用 / 没用 / 引用错误（对应 `useful` / `not_useful` / `wrong_citation`）。

## 5. 每周记录字段

每个问题一行，周报中聚合：

| 字段 | 口径 |
| --- | --- |
| 问题 ID / 用户 / 时间 | 用户用内部编号（U01…），不写姓名 |
| 类型 | `answerable` 或 `no_answer` 探针 |
| 有用性 | `useful` / `not_useful` / `wrong_citation` / 未反馈 |
| 引用点击 | 有 / 无；按回答聚合（采集方式见 §6） |
| 拒答 | 是否 refusal、reason（`no_answer` / `guard_failed`） |
| correction | `citation_check=retried` 记 1，否则 0 |
| user TTFT | 该题在当周重放中的 `retrievalMs + rerankMs + firstTokenMs`（ms） |

## 6. 指标与采集口径

| 指标 | 定义 | 数据源 | 状态 |
| --- | --- | --- | --- |
| WAU | 本周至少提过 1 个问题的内部用户数 | `audit_log`（`action='query'`，按 actor 去重） | 可用 |
| 问题/人/周 | 本周问题数 ÷ WAU | `qa_log` | 可用；同时报总问题数 |
| 有用率 | `useful` ÷（`useful` + `not_useful` + `wrong_citation`） | `feedback` | 可用；另报**反馈覆盖率**（有反馈回答 ÷ 全部回答） |
| 引用点击率 | 有引用且点击 ≥1 次的回答 ÷ 有引用的回答 | 需埋点 | **当前未埋点**：Week 0 补审计事件 `citation_view`（或网关日志），否则周报明确写“未采集”，不得估算 |
| 拒答正确率 | 正确拒答的 no_answer 探针 ÷ 全部探针；另报可答题误拒数 | 标注 + `qa_log` / `audit_log` | 可用（需探针） |
| correction 率 | `citation_check=retried` 的回答 ÷ 全部回答 | `qa_log` | 可用 |
| user TTFT P95 | 每周用评测客户端对当周同题集重放，取 `done.timings` 的 P50/P95 | `eval/run_eval.py` 同口径 | 可用；**单用户本机**，不代表并发 |

- 分母必须写清；未反馈不等于“没用”。
- TTFT 不用 `qa_log.total_ms` 代替（该字段是整段耗时，不是首字）。
- `passed` 只代表引用 id 合法，不代表内容支持结论；周报要单列“引用合法但答非所问”的抽检案例。

## 7. 产出

- `docs/pilot/week-1.md` … `week-4.md`：本周指标、问题明细、拒答/误拒/correction、失败与下周动作。
- `docs/pilot/summary.md`：2–4 周汇总，给出“是否进入 real-corpus-eval”的结论；B9 不因试点通过而开放。
- `docs/pilot/questions-50.md`：已收录 50 个真实问题；试点中新增的问题追加，结束后转成 `real-corpus-eval` 题集（gold 用本地 manifest 的 docId）。
- 周报模板：

```markdown
# 内部试点周报（第 N 周，YYYY-MM-DD ~ YYYY-MM-DD）

- 参与用户：X / Y（WAU）
- 问题数：N；问题/人/周：N/X
- 有用率：a/b（覆盖率 c/d）
- 引用点击率：—（未采集 / x/y）
- 拒答：no_answer 探针 x/y；可答题误拒 z
- correction 率：r/t
- user TTFT P50/P95：… / … ms（单用户本机，n=…）
- 失败/异常：…
- 下周动作：…
```

## 8. 并行与 B9 前置

- 并行：`ops-db-roles` 实施（应用账号非超级用户、审计只 INSERT）。
- B9 前置，不因试点完成而自动满足：
  - 真实语料 recall@3 ≥ 0.7（`real-corpus-eval`）；
  - 2C2G / 20 并发 / 5,000 份规模复测；
  - TLS/HTTPS 落地；
  - DB + 文件备份与恢复演练；
  - `refusal-hardening`（`hn08` 类“无法确认”漏拒）；
  - 7.6 流中断的浏览器级端到端验证；
  - auth/audit 六项演示 + 20 例越权对抗；
  - oncall 首轮演练 ≤5 分钟；
  - `customer-portal` 对外入口。
- **B9 仍关闭；2C2G/20/5000 未验证；customer-portal 未建。**

## 9. 停止与升级条件

- 出现越权/数据泄露迹象：立即停止试点，按 `docs/oncall.md` 升级。
- 文档格式或编码导致入库失败：先离线转换，不改上传白名单硬扛。
- 拒答语义漏检（如“无法确认”被放行）：记入 `refusal-hardening`，不在试点中临时调阈值。
- 系统不可用或明显退化：保留失败样本，计入 availability，不删记录。
- 任何对外宣称、客户演示或 B9 开关操作：一律禁止。
