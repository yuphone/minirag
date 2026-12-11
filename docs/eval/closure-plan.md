# eval-harness 收口计划（冻结）
HEAD: ea72294
变更: eval-harness（未归档）
冻结: 不再改行为；仅允许为完成五项所必需的修复，单独提交并说明原因。

## 五项
1) FakeChatModel + half-open 测试：正常/慢/失败三模式；open→30s 试探→恢复/再 open。
2) holdout 30–50 题，≥10–15 no_answer；独立改写；只验证不调参；报告分布/AUC/重叠。
3) 0.10 三次运行：时间戳、availability、正常/降级 TTFT、5/5 拒答、0 误拒、中位数；unavailable 单列。
4) CI 3–5 题 HTTP 冒烟：随机端口、登录+CSRF+SSE、假模型、无百炼 key、失败阻断。
5) 勾 4.3/7.1/7.4/7.5/7.7 → openspec validate --all --strict → mvn -B verify → 归档 eval-harness。

## 验收
- 5/5 必须来自 0.10 新报告，不得用 0.177 旧数据；
- 0.10 掉 5/5：修 [[NO_ANSWER]]/后置校验，不回调 0.177；
- holdout AUC 接近 0.5：阈值只做极低分早退，主防线转哨兵+后置；
- 任何一项不过，不归档。

## 边界
B9 关闭；2C2G/20/5000 未验证；ops-db-roles 未实施；customer-portal 等。

## 收口确认（2026-12-11，归档 HEAD 3e784a7）

五项交付、59 个测试、12 个 spec、eval-harness 归档均已完成，并经确认认可以下口径。

### 三处不宣称

1. **holdout 不能外推**：43 题中 no_answer 14/15、AUC 1.000，只说明合成语料上 top1 分数可分，不能外推到真实语料，也不能写成“拒答已达 15/15”。`hn08`“无法确认……”属于拒答语义漏检（措辞表未含“无法确认”，且有合法引用时后置校验放行），记入 `refusal-hardening` 待办（待开，B9 前修）；不重开 eval-harness。
2. **0.10 只代表单用户本机**：三次运行 no_answer 5/5、误拒 0、availability 50/50 均成立；run1 单次 user TTFT P95=3228ms **保留在 run1 报告**，按 7.5 用三次中位数 2418ms 判定通过，但不得据此写“已满足并发首字 3 秒”。2C2G、20 并发、5,000 份规模仍未验证（ADR §6.4 禁止性表述继续有效）。
3. **CI 未验证**：`.github/workflows/ci.yml` 已加 http smoke 步骤但**未推送**，GitHub Actions **未触发**；本地 `HttpSmokeTest`（5 题，exit 0）通过不等于 CI 通过。状态记为“未验证”，待推送后以 Actions 结果为准。

### 任务下落

- **1.3 + 6.2 → `real-corpus-eval`（待开）**：用内部试点收集的 200–500 份真实文档 + 50 个真实问题替换合成题集，重跑 recall@3 / AUC / 拒答，并重新标注阈值；B9 前完成。不在 eval-harness 内重开。
- **7.6 未做，原因写明**：本次五项未包含 7.6，故未勾。服务端 `unavailable(partial=true)`、qa_log=`unavailable`、审计已由 `QaPipelineTest.failureAfterFirstTokenIsUnavailableNotRefusal` 覆盖；`console.js` 也会追加“回答未完成”并隐藏反馈。缺的是**浏览器级/HTTP 端到端验证**“禁用反馈 + 未完成标记”，因此保持未勾，归入 `customer-portal` 的对外 UI 验收（B9 阻塞项）。
- 归档记录改为 **23/23**：1.3/6.2/7.6 已从归档 `tasks.md` 移除，不勾选；三条去向与理由写在 `openspec/changes/archive/2026-12-11-eval-harness/ARCHIVE-NOTES.md`（1.3/6.2 → `real-corpus-eval`，7.6 → `customer-portal`）。
- 归档 lint：`openspec validate --archived` **10 passed, 0 failed**。另修正历史归档 `2026-12-11-web-console-internal` 的 9/10：其浏览器实测已完成（`docs/evidence/smoke-2026-12-11/README.md`，6 张截图），按证据勾选并注明来源，非本次 eval-harness 范围。

### refusal-hardening 待办（B9 前，另开）

- 触发：`hn08`“根据现有资料，无法确认……”未被判拒答（措辞表缺“无法确认”，且有合法引用时后置校验放行）。
- 修法：把“无法确认 / 无法核实 / 未能找到”等语义纳入拒答判定（优先看开头，保留“资料没有 X，但 Y 是 42”这类部分可答），并补一条“有合法引用但语义拒答”的回归测试。
- 验收：holdout no_answer 15/15；可答题误拒仍为 0；不回调 0.177；不改 eval-harness 归档。

### real-corpus-eval 范围（1.3 + 6.2）

- 当前已收集 400 份真实文档（`data/real-corpus/`，本地不入库）；试点先种子 50–100 份，结束后按 200–500 份 + 50 个真实问题跑全量；
- 重跑 recall@3 / AUC / 拒答 / 三段耗时，报告标“真实语料”；
- 在真实语料上重标阈值；`recall@3 ≥ 0.7` 才可作为 B9 召回证据。

### B9 阻塞项（ADR §6.5 + 本次收口）

1. 真实对外语料 `recall@3 ≥ 0.7`：未做（1.3/6.2 → `real-corpus-eval`）。
2. 性能复测：升配后 20 并发首字 P95 ≤ 3s，且 5,000 份规模召回重跑达标：未做（当前仅单用户本机、12 篇合成语料）。
3. auth/audit 六项可演示 + 20 例越权对抗全过：六项已有实现与部分测试，未做面向演示的验收；20 例对抗脚本仍缺（auth-hardening 提案明确留到后续变更）。
4. oncall 演练就绪：名单已有；首轮“非工作时间误发布”演练记录仍为“待填”，未证明 ≤5 分钟下线。
5. `ops-db-roles` 未实施：应用账号仍是超级用户，审计只靠触发器，生产审计不可信。
6. `refusal-hardening` 未做：`hn08` 类“无法确认”语义拒答漏检。
7. `customer-portal` 未建：对外入口不存在，含 7.6 的浏览器级验证未做。
8. 合规五项已书面确认并归档（该项已满足）；真实语料重标阈值前，0.10 只作极低分早退，不得当质量门槛。
9. 生产 TLS/HTTPS 未落地：当前纯 HTTP 本机，`COOKIE_SECURE` 默认 false；需 Nginx/证书、Secure Cookie、HSTS 与验收（ADR §10 缺口 5）。
10. 备份与恢复演练（DB + 文件）未做：无生产备份策略与恢复演练记录；需覆盖 PostgreSQL 与上传文件、明确 RPO/RTO 并留演练证据。

### 下一步顺序

内部试点启动（ADR 已 Accepted，仅内部）：10–20 名用户、2–4 周；先种子 50–100 份（现有 400 份在 `data/real-corpus/`），每周 10–20 题，产出 `docs/pilot/week-N.md`，计划见 `docs/pilot/plan.md`；并行 `ops-db-roles` 实施。试点后 `real-corpus-eval`（1.3/6.2，200–500 份 + 50 题）→ 2C2G/20 并发（含 5,000 份）→ `customer-portal`；`refusal-hardening`、7.6 端到端、TLS/HTTPS、备份恢复演练作为 B9 前置补齐。
**B9 仍关闭；2C2G/20/5000 未验证。**

