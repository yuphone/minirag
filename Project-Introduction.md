# RAG 团队知识库（ragkb）：一个"反 Agent"的 AI 工程样本

> 文档定位：不要为了Agent，而Agent，而是要通过实践解决企业落地过程中的具体问题。
> 写作原则：结论先行，证据随后；每条判断都尽量落到仓库里的具体文件与行号，方便复核。
> 对应仓库状态：内部试点阶段（B9 对外发布关闭），模型为阿里云百炼 `qwen4-max` / `text-embedding-v4` / `gte-rerank-v2`。

---

## 0. 一句话结论

**它不是 AI Agent 项目，而是一条被工程约束死的 RAG 问答流水线。**

但它把 Agent 工程里真正有价值、且能验证的部分拆出来单独做好了——上下文工程、护栏、可观测性、评测闭环、技能化开发流程；而 Agent 里最容易失控的部分——自主规划、自由工具调用、开放式自我反思、跨会话记忆——被**明确写进了"不做"清单**。

| 维度 | 判断 | 一句话依据 |
| --- | --- | --- |
| 是否 Agent | **否**，是 L1 级"固定链式 LLM 应用" | 只有一条硬编码流水线，无规划器、无工具选择、无自主循环 |
| Agent 理念 | **部分借用**，且都做了"降维"处理 | 上下文工程、护栏、受限反思、可观测性、降级韧性 |
| Skills | **有，但在开发侧** | `.agents/skills/`、`.codebuddy/skills/` 是给写代码的 AI 用的，运行时不加载 |
| Context Engineering | **有，且是系统核心** | 检索选上下文、切块实验、邻块扩展、预算控制、权限前置、引用白名单 |
| Harness Engineering | **有，且是本项目最扎实的部分** | SSE 契约、假模型测试、独立库评测、熔断降级、CI 门禁 |
| Loop Engineering | **运行时没有 Agent 循环**；有数据面循环与研发闭环 | 入库状态机轮询；spike→spec→change→eval→archive |
| 短期记忆 | **明确不做** | 每次提问只发 system+user，无 history 字段 |
| 长期记忆 | **有，但记的是"知识"不是"对话"** | pgvector 语料库 + 只写不读的 qa_log/audit_log/feedback |

---

## 1. 项目本体：它到底在做什么

面向团队内部与已签约客户的**带引用知识问答系统**：资料上传入库 → 语义检索 + 重排 → 流式生成回答 → 引用校验与拒答护栏 → 反馈与审计留痕。

| 项 | 内容 |
| --- | --- |
| 形态 | Spring Boot 3.3.5 单体 + Thymeleaf + 原生 JS，服务端渲染，无独立前端工程 |
| 存储 | 单库 PostgreSQL 16 + pgvector，向量列 `vector(1024)`，无独立向量数据库 |
| 模型 | 百炼兼容接口：生成 `qwen4-max`（备用 `qwen-plus`）、嵌入 `text-embedding-v4`、重排 `gte-rerank-v2` |
| 依赖观 | 无 Spring AI、无 LangChain、无 Node；LLM 调用是手写 `java.net.http` 客户端 |
| 规模 | 单机 2C2G 目标（未验证），当前语料 26 篇 / 56 块，评测为合成语料 50 题 |
| 阶段 | 内部试点；对外发布、客户门户、真实语料评测均未开放 |

代码地图（读代码从这几处入手就够）：

| 包 / 目录 | 职责 | 关键类 |
| --- | --- | --- |
| `server/.../qa` | 问答编排、检索、生成、引用校验 | `QaService`、`RetrievalService`、`CitationGuard`、`DashScopeLlmClient` |
| `server/.../ingest` | 上传、切块、嵌入、状态机 | `IngestionService`、`IngestionWorker`、`Chunking` |
| `server/.../auth` | 登录、会话、角色、ACL、审计 | `AuthService`、`SessionService`、`DocService`、`AuditService` |
| `openspec/` | 规格与变更（单一事实源） | `specs/*/spec.md`、`changes/*/proposal.md` |
| `eval/` | 独立库评测台 | `run_eval.py` |
| `spikes/` | 一次性验证实验，不合并主分支 | D1–D4c、`citation-guard` |
| `docs/adr/` | 架构决策记录 | ADR-0001、ADR-0002 |

---

## 2. 是不是 Agent：用五个判据核对

业界对"Agent"没有统一定义，但通常包含五项能力：**自主规划、工具调用、环境交互、循环反思、记忆**。逐条对照：

| 判据 | 典型 Agent | 本项目 | 证据 |
| --- | --- | --- | --- |
| 自主规划 | 把目标拆成子任务，动态决定下一步 | 无。顺序写死在 `QaService.stream()` 里 | `server/src/main/java/com/ragkb/qa/QaService.java:141` |
| 工具调用 | 模型输出 tool_call，运行时路由执行 | 无 tool/function calling；`pom.xml` 与源码中无相关代码 | 全仓 `grep -ri "tool_call\|function_call"` 为空 |
| 环境交互 | 可读写文件、调 API、操作浏览器 | 只读检索结果，唯一"动作"是返回文本 | `RetrievalService` 仅执行 SELECT |
| 循环反思 | 观察结果→评估→重试/改计划，直到收敛 | 仅一次**受限重答**（引用越界时带白名单重生成一次），非开放循环 | `QaService.java:461-495` |
| 记忆 | 短期会话记忆 + 长期偏好/画像 | 短期无；长期只有语料库与审计日志 | `QaController.AskRequest` 只有 `question`/`thinking` |

### 2.1 定级：L1 固定链式编排

按常见的 LLM 应用自主性分级：

```
L0 单次调用        → 本项目不是（它要多步）
L1 固定链式（DAG） → 本项目在这里：检索 → 重排 → 生成 → 校验 → 落库
L2 路由            → 没有按意图分流到不同链路
L3 工具调用        → 没有
L4 自主规划循环    → 没有
```

那条链路是**代码写死的**，不由模型决定。模型在整条链路里只负责一件事：拿到固定上下文，生成文本。

### 2.2 为什么"不做 Agent"是刻意选择，而不是能力不足

这是本项目最值得注意的地方——它在需求阶段就把 Agent 的常见能力写成了**非目标**，且每一条都给了"做了会怎样"：

| 非目标 | 原文理由（`docs/requirements.md`） |
| --- | --- |
| N4：不做跨会话的个人记忆与画像 | 会引入额外隐私与权限问题，且与范围隔离要求冲突（第 212 行） |
| N7：不做自动冲突裁决、自动质量降权、自动对外发布 | 自动裁决会给出错误权威；自动发布会让未确认内容直达客户（第 215 行） |
| N11：不做开放注册、公开分享、匿名访问 | 免登录分享等于把已发布内容变成可无限转发的外部资源包（第 219 行） |

变更提案里也写得更直接：

> `openspec/changes/archive/2026-12-11-retrieval-answering/proposal.md`：「不做多轮对话记忆；不做语义蕴含判定；不做对外门户。」

换句话说：**它砍掉的不是"高级功能"，而是"不可验收、不可控、不可回滚"的那部分自主性。** 这是一个很成熟的取舍——在带权限分级、带合规约束、要对外承诺 SLA 的场景里，Agent 的自由度会直接变成风险和运维负担。

---

## 3. 借用了哪些 Agent 理念（以及怎么落地）

虽然产品形态不是 Agent，但实现里大量使用了 Agent 工程的方法论，只是把每个方法都"降维"成确定性、可测试的形态。

### 3.1 上下文工程（Context Engineering）——系统真正的核心

这个项目里"模型能力"只占很小一部分，绝大部分工程量花在**决定模型看到什么**上。

| 技术点 | 实现 | 位置 | 解决什么问题 |
| --- | --- | --- | --- |
| 上下文选择（召回） | 向量检索 top20 | `RetrievalService.java:38-53` | 从全库筛出候选 |
| 上下文精排 | 重排模型取 top3 | `QaService.java:168-190` | 20 条里挑真正相关的 3 条 |
| 上下文切分 | 500 字 / 重叠 50 | `Chunking.java:10-12` | 块太大浪费预算，太小丢语义 |
| 上下文补全 | 流程类问题取同文档 ±3 邻块 | `QaService.java:203-220` | 切块把"流程环节"列表切断 |
| 上下文标注 | 每块前加 `[docId#seq]` | `QaService.java:222-224` | 让模型能产出可核对引用 |
| 上下文预算 | 普通 1024 token，思考模式 3072 | `QaService.java:45-47` | 推理也占预算，1024 会被思考吃光 |
| 上下文角色隔离 | 思考内容走独立 `thinking` 事件，不计入答案 | `QaService.java:233-239` | 避免"思考"污染"回答"与 TTFT 统计 |
| 上下文权限 | ACL 写进 SQL，不做事后过滤 | `RetrievalService.java:41-52` | 越权内容根本不进上下文 |
| 上下文可信度 | 引用白名单 + 越界重答 | `CitationGuard.java:37-51` | 防止模型自造来源 |

**其中最有"工程味"的是切块策略——它不是拍脑袋，而是实验结论。**

`docs/design/ragkb-design.md` 记录了 500/50 与 250/25 的对比：跨段题 recall@3 为 0.75 vs 0.60，单句题两者相同（0.933），块数 27 vs 53，入库耗时 2.45s vs 4.14s。结论是 500/50 定稿，250/25 保留为"短视频料/预算紧张"时的备选。这就是典型的**用评测数据替代直觉**。

另一点值得学习：**流程类问题有"确定性兜底"**。当模型对多块上下文整体拒答时，`extractProcess()` 直接从同文档流程块里抽取"流程环节"条目，并按"办理阶段"（发起→审核→核定→审批→执行→归档…）重排，而不是按制度编号排。理由写在注释里：合成制度里"流程环节 1"可能是异议处理、"环节 4"才是需求发起，按编号输出会文不对题（`QaService.java:71-89`）。这是把"模型不稳"的部分换成了规则，代价是规则要跟着语料维护。

**没有用到的上下文技术**（说明边界，避免过度解读）：

- 无 query 改写 / HyDE / 多查询扩展——直接把原问题拿去嵌入（`RetrievalService.java:39`）；
- 无 metadata 结构化过滤（时间、版本、部门）——只有权限与发布态过滤；
- 无长上下文压缩 / 摘要 / 滑动窗口；
- 无 few-shot 示例注入，全靠 system prompt 三条硬约束（`QaService.java:48-50`）。

### 3.2 工具使用：没有 tool calling，"工具"被编译进了流水线

Agent 里的工具是**模型可选的**；这里的"工具"（嵌入、检索、重排）是**编排器固定调用的**。

| 对比项 | Agent 工具调用 | 本项目 |
| --- | --- | --- |
| 谁决定调用 | 模型 | 代码 |
| 参数怎么来 | 模型生成 | 代码组装（question / top-k / 白名单） |
| 失败怎么办 | 模型看错误再试 | 降级或转 `unavailable` 事件 |
| 可测试性 | 难（依赖模型决策） | 高（可注入假实现） |

代价是灵活性：模型无法"发现库里没有，就换个关键词再搜一次"。收益是确定性与可验收性——这正是这个项目愿意付的代价。

### 3.3 反思（Reflection）：只有一次，且被关在笼子里

`QaService.finish()` 里有一段真正的"自我修正"：

1. 生成完成 → `CitationGuard` 抽取所有 `[doc#seq]`；
2. 与本次上下文白名单比对；
3. 越界 → 用「只允许引用以下片段」的 system prompt **重答一次**；
4. 仍越界 → 拒答（`refusal`），不下发伪造引用。

这和 Agent 的 ReAct 反思在形式上相似，但有四个硬限制：**只重试一次、只针对引用格式、有明确白名单、失败即终止**。它不会去反思"答案对不对"，因为那不可判定。设计文档甚至专门写了能力边界：

> 能拦：不存在的 id、格式错乱、跨题复用旧 id。
> 不能拦：**引用真实存在但片段并不支持结论**。
> 所以「不得把"引用校验通过"表述为"答案已验证"」。

这句话是整份文档里最诚实、也最专业的一句，后面第 5 节还会回到它。

### 3.4 护栏（Guardrails）：三层拒答 + 三态语义

Agent 系统常讲"宪法/策略约束"，这里落地成可判定的三层防线：

| 层 | 触发条件 | 行为 | 位置 |
| --- | --- | --- | --- |
| 第一层：检索门 | 重排 top1 分数 < `0.10` | 直接拒答，**不调 LLM**（省钱且不给模型编造机会） | `QaService.java:192-198` |
| 第二层：结构化标记 | 模型输出 `[[NO_ANSWER]]` | 按拒答处理，不下发 citations | `QaService.java:256-268` |
| 第三层：措辞兜底 | 开头 120 字出现"无法回答/没有依据/未提及"等 | 按拒答处理（但保留"资料没有 X，但 Y 是 42"这类部分可答） | `QaService.java:504-510` |

更关键的是它把"失败"拆成了三种语义，而不是笼统的"答不出来"：

| 情况 | 事件 | 是否算拒答 | 是否计 TTFT |
| --- | --- | --- | --- |
| 检索为空 / 极低分 / 模型拒答 | `refusal` | 是 | 否 |
| 嵌入、生成、断流等基础设施失败 | `unavailable`（可带 `partial`） | **否**，单列 | 否 |
| 引用越界且重答成功 | `correction` + `done.citationCheck=retried` | 否 | 是 |

这个三态划分直接影响运维判断：`unavailable` 高说明上游/网络有问题，`refusal` 高说明语料覆盖不足。混在一起就什么都看不出来。

### 3.5 可观测性：Agent tracing 的简化版

| 能力 | 实现 |
| --- | --- |
| 过程可见 | SSE 事件：`thinking / token / citations / correction / refusal / unavailable / done` |
| 分段耗时 | `retrievalMs / rerankMs / firstTokenMs / totalMs`，且明确"用户 TTFT = 三段之和" |
| 问答留痕 | `qa_log`（问题、答案、引用、模型、耗时、citation_check） |
| 操作审计 | `audit_log` 仅追加，登录/上传/发布/授权/问答/拒答/反馈全覆盖 |
| 用户反馈 | `feedback`（useful / not_useful / wrong_citation），同账号同回答只记一次 |
| 评测回传 | `expose-candidates` 开关，仅评测环境回传候选与重排 id |

### 3.6 韧性（Resilience）：把"上游会挂"当成前提

| 机制 | 细节 |
| --- | --- |
| 超时分层 | 连接 2s，等响应头 8s，总时长 60s（`DashScopeLlmClient.java:40-42`） |
| 重试有边界 | 最多 2 次；**已下发 token 后不重试**，避免重复文本（`:43-44`） |
| 熔断 | 连续失败 3 次开 30s；到期后 half-open 试探，成功则恢复（`:45-48`、`:90-131`） |
| 降级 | 重排失败 → 退化为"已过滤的向量序"，绝不无过滤（`QaService.java:185-190`） |
| 取消传播 | SSE 断开 → `cancelled=true` → 生成端逐段检查并停止读上游（`QaController.java:64-70`） |
| 崩溃恢复 | `processing` 超 10 分钟视为崩溃遗留，重置回 `pending`（`IngestionWorker`） |

这部分是"agent harness"思路的直接体现：**不假设模型或上游可靠，而是在外层把失败变成可枚举的状态。**

---

## 4. Skills：有，但在"开发侧"而非"运行侧"

这是最容易误判的一点。仓库里确实有 Skills：

```
.agents/skills/                     .codebuddy/skills/
  openspec/SKILL.md                   （同一套技能的镜像，7 个目录一致）
  openspec-explore/SKILL.md
  openspec-propose/SKILL.md
  openspec-apply-change/SKILL.md
  openspec-update-change/SKILL.md
  openspec-archive-change/SKILL.md
  openspec-sync-specs/SKILL.md
```

打开 `SKILL.md` 能看到标准的技能结构：YAML frontmatter（`name` / `description` / `allowed-tools` / `license` / `metadata`）+ 正文工作流 + 引用文件（`references/answers.md`、`where-things-stand.md`）。

但要分清两件事：

| 问题 | 答案 |
| --- | --- |
| 这些 Skills 服务于谁 | **服务于写代码的 AI Agent**（CodeBuddy / Claude 类工具），不是服务于问答用户 |
| 运行时会加载吗 | **不会**。`server/` 里没有任何 skill 注册、加载、选择机制 |
| 它们解决了什么 | 把"提变更→写 delta 规格→实现→归档"的流程固化成可复用指令，减少每次对话的上下文开销与跑偏 |
| 证据 | `.agents/skills/openspec-apply-change/SKILL.md` 要求先跑 `openspec status`、再 `openspec instructions apply`，按返回的 `contextFiles` 逐步实现 |

**评价**：这是"用 Agent 开发软件"而不是"软件里跑 Agent"。它带来的直接收益是流程一致性——每个变更都必须有 proposal、delta spec、tasks、验收与回滚说明，AI 不能跳过。CI 里的 `openspec validate --all --strict` 就是这条约束的强制执行点（`.github/workflows/ci.yml`）。

---

## 5. Harness Engineering（驾驭工程）：项目最像"工程"的部分

如果把 harness 理解为"模型之外、保证输出可用的确定性外壳"，那这个项目的 harness 分五层，且每层都有实物：

| 层 | 内容 | 实物 |
| --- | --- | --- |
| 输入契约 | 接口冻结，SSE 事件语义写死（`correction` 是替换不是追加） | `api/openapi.yaml`、`openspec/specs/citation-integrity/spec.md` |
| 输出校验 | 引用白名单、拒答标记、措辞兜底、空答案检测 | `CitationGuard`、`QaService.java:248-268` |
| 测试替身 | `FakeChatModel` 覆盖正常/慢/失败/断流/熔断；HTTP 冒烟覆盖登录+CSRF+SSE | `src/test/.../FakeChatModel.java`、`HttpSmokeTest`、`ChatModelBreakerTest` |
| 评测台 | 独立库 `ragkb_eval` + 真实 HTTP + SSE + 三段耗时 + 50 题 | `eval/run_eval.py` |
| 发布门 | recall@3 ≥ 0.7、TTFT P95 ≤ 3s、correction ≤ 5%、CI 双门禁 | `docs/eval/closure-plan.md`、CI |

几个值得单独说的设计：

**（1）把模型的"不确定"翻译成"可判定断言"。**
`[[NO_ANSWER]]` 是一个很聪明的设计——它把"模型认为答不了"这种模糊状态，变成一个**字符串匹配**，从而能被服务端稳定处理、被评测统计、被回归测试覆盖。同理，`citation_check ∈ {passed, retried, refused, unavailable}` 把回答质量拆成可聚合的枚举。

**（2）测试用真库，不用 H2。**
CI 起 `pgvector/pgvector:pg16` 服务容器，测试连真实 PG（`.github/workflows/ci.yml`）。理由是权限过滤、向量检索、Flyway 迁移都强依赖 PG 语义，H2 测了等于没测。

**（3）评测报告自带"口径声明"。**
`docs/eval/2026-12-11.md` 开头就写"已被取代，不得引用其 5/5 或 TTFT 结论"；最新 `2026-12-11-0.10.md` 写"单用户本机，2C2G/20 并发/5000 份未验证，不得写成已满足"。这种**给数据标注适用边界**的做法，比多加十个指标更有价值。

**（4）harness 的边界被明确承认。**
引用校验只能保证"id 合法"，保证不了"内容支持结论"。文档没有掩饰，而是把它写成对外话术约束，并留了未来的蕴含判定方向。**知道自己测不出什么，是 harness 成熟的标志。**

**一处文档与代码的漂移**（作为开发者互评记一笔）：ADR-0001 的应用栈里写了 Spring AI，但 `server/pom.xml` 实际没有引入任何 `spring-ai` 依赖，LLM 调用是手写 `HttpClient`。这不影响功能（反而更轻），但 ADR 作为"决策事实源"应当同步，否则后来者会按 ADR 去找不存在的抽象层。

---

## 6. Loop Engineering（循环工程）：两层，不能混为一谈

### 6.1 运行时：没有 Agent 循环，只有数据面循环

问答链路是**单向**的：

```
检索 → 重排 → 生成 → 校验 → 落库
        ↑________|（仅引用越界时回退一次）
```

唯一像"循环"的是入库 worker：

```
每 2s 扫 pending → 抢占 → 切块 → 批量嵌入(10/批, 退避重试2次) → 事务写块
                   ↑                                      ↓
              stale 10min 回收 ←—— processing ——→ ready / failed(3 次后死信)
```

这是典型的**任务队列状态机**，不是 Agent 的"观察-思考-行动"循环（`IngestionWorker.java`）。

### 6.2 研发侧：一个真正闭合的工程环

```
spike（验证可行性，失败即停）
  → ADR（记录决策与否决理由）
    → spec（系统必须做什么，不写实现）
      → change（为什么改/改哪些规格/怎么验收/怎么回滚）
        → tasks（可勾选清单）
          → 实现 + 单测 + HTTP 冒烟
            → eval（独立库、真实 HTTP、指标报告）
              → archive（归档，未达标不归档）
```

这个环有几个"反熵"细节，很少见：

- **spike 代码不进主分支**（`docs/spike-plan.md` §0），避免实验代码污染生产；
- **硬约束失败即停**，不许"先做后面再看"；
- **阈值不许回调**：0.10 阈值下掉 5/5，要求修 `[[NO_ANSWER]]` 与后置校验，而不是把阈值调回 0.177（`docs/eval/closure-plan.md`）；
- **未完成的任务不许假勾**：归档记录从 23/23 改为 23/23 但把 1.3/6.2/7.6 移出并写明去向，而不是打勾了事。

### 6.3 缺了哪些 loop（有意为之）

| 常见 Agent loop | 本项目 | 原因 |
| --- | --- | --- |
| 自动重规划 | 无 | 任务固定，规划无收益 |
| 自动调 prompt / 自动调参 | 无 | 不可复现，无法归因 |
| feedback → prompt/模型闭环 | 无 | 反馈只落库统计，不回灌；避免污染与权限问题 |
| 在线学习 / 持续训练 | 无 | 合规明确"客户数据不用于训练" |
| 自动发布 | 无 | N7 明确禁止 |

**结论**：loop 被放在"人 + CI + 评测"这一侧，而不是"模型"这一侧。这是成本、可控性、合规三者共同决定的，不是技术保守。

---

## 7. 记忆管理：短期没有，长期记的是"知识"不是"对话"

| 记忆类型 | 是否存在 | 载体 | 是否回灌 prompt |
| --- | --- | --- | --- |
| 短期会话记忆（多轮上下文） | **无** | — | — |
| 长期知识记忆（语料/向量） | **有** | `doc` / `chunks.embedding` | 是（检索结果进上下文） |
| 情节记忆（历史问答） | **有，但只写不读** | `qa_log` | 否 |
| 操作审计 | **有，只写不读** | `audit_log` | 否 |
| 用户偏好/画像 | **无** | — | — |

### 7.1 短期记忆：明确不做

- `QaController.AskRequest` 只有 `question` 和 `thinking` 两个字段（`QaController.java:47`）；
- `QaService` 组装 messages 时只有 `system` + 一条 `user`（`QaService.java:225-227`）；
- 变更提案原文：「**不做多轮对话记忆**」；
- 需求文档 N4：「不做跨会话的个人记忆与画像，不记住"上次你问过什么"」。

注意 README 里写的"支持多轮对话"指的是**界面上可以连续提问多条**（气泡列表），不是"追问能继承上文"。这两件事在实现上是天壤之别：前者是 UI 状态，后者是上下文管理。README 那句话容易让读者误解，建议改成"支持连续提问（无对话记忆）"。

### 7.2 长期记忆：本质是"组织知识库"，不是"模型记忆"

`doc` + `chunks` + `embedding vector(1024)` 构成的是一个**可检索的外部知识存储**。它不是模型参数化的记忆，也不是对话历史，而是"企业事实"的持久化。好处是：

- 可更新、可下线、可审计（撤回一条资料，后续回答立刻不再引用）；
- 权限可前置（ACL 进 SQL，越权内容根本不进候选集）；
- 不依赖模型上下文窗口，容量由库决定。

### 7.3 为什么刻意不做对话记忆

这不是偷懒，而是和权限模型冲突：

- 需求明确禁止"跨权限拼装"（`docs/requirements.md:122`）——如果会话里混入上一轮更高权限的片段，再答给低权限用户，就是泄露；
- 对话记忆会引入"这段历史属于谁、保留多久、能否删除"的合规问题；
- 产品定位是"查制度/查流程"，单轮问清即可，追问收益低于风险。

### 7.4 如果要做，最小改造点

不改权限模型的前提下，最小路径是：

1. 前端传 `conversationId`，后端存"最近 N 轮问答"（只存问题+答案摘要，不存原始上下文块）；
2. 组装 prompt 时拼接最近 1–2 轮，并**重新按当前用户权限检索**，不复用历史片段；
3. 在 `qa_log` 增加 `conversation_id`，便于审计；
4. 加一条回归测试：低权限用户追问时，历史里高权限内容不得出现在回答中。

这四步都不难，难的是第 4 步的验收——所以项目选择先不做。

---

## 8. 开发思想与理念（八条）

### 1）先证伪，再开工

`docs/spike-plan.md` 把验证拆成 D1–D4 四天，每项都有"通过标准"和"失败时怎么办"，并规定"任一项硬约束失败即停"。spike 代码不进主分支。这不是形式主义——它避免了"写了三周才发现模型不支持"的沉没成本。

### 2）规格是可执行契约，不是文档

OpenSpec 的 spec 必须含 `## Purpose` + `### Requirement:` + `#### Scenario:`；change 必须有 delta；CI 跑 `openspec validate --all --strict`，不通过不许合并。**规格从"给人看的"变成了"给 CI 校验的"**，这是它能长期不腐烂的原因。

### 3）用数据说话，并给数据标口径

- 切块 500/50 是两轮实验的结果，不是默认值；
- 阈值 0.10 是 holdout 分布推出来的，不是拍的；
- 每份评测报告都写"合成语料 / 单用户本机 / 不得外推"；
- 明确区分"冒烟数字"与"质量数字"：recall 3/3 只是"管线能跑通"，不是"召回达标"。

### 4）"明确不做"与"做了会怎样"同样重要

`docs/requirements.md` §6 的非目标表，每条都写了"做了会怎样"。这比只列"要做什么"更能防止范围蔓延，也让后来者知道边界是**决策**而不是**遗漏**。

### 5）不确定性要显式化，不能糊成一个"失败"

`refusal` / `unavailable` / `correction` 三态，加上 `citation_check` 枚举，把"答不出来"拆成可归因的几类。工程上，**能分类的失败才是可运维的失败**。

### 6）护栏优先于能力

先保证"不编、不越权、可核对"，再谈"答得好"。所以有 ACL 前置、引用白名单、三层拒答、空答案检测，却没有 query 改写、没有多轮、没有自动裁决。

### 7）约束驱动架构，而不是技术驱动架构

选 pgvector 不选 Milvus：不是效果问题，是 2C2G 装不下 etcd+MinIO；选单库不选双存储：是为了让权限过滤与删除落在同一条 SQL/同一事务里，"可证明性更强"；不用 Spring AI：少一层抽象，少一个版本坑。**每一条"不用"都有明确理由，且允许未来翻案（Elasticsearch 列为 v2 候选，用同一套评测再比）。**

### 8）诚实工程：把"未验证"写进仓库

README 开头就写"2C2G / 20 并发 / 5,000 份规模未验证，仓库内一切性能与效果数字仅代表单用户本机 + 合成语料"；设计文档列"未验证项"表；评测报告写"已被取代，不得引用"；归档说明写"CI 未推送、未触发，状态记为未验证"。

这在 AI 项目里尤其稀缺——大部分项目会把 demo 数字当结论。**敢于在文档里承认"不知道"，是这套工程体系能立住的前提。**

---

## 9. 开发者互评：值得借鉴与可以改进

### 值得借鉴

1. **三态失败语义**（refusal / unavailable / correction）——直接可复用到任何 LLM 应用；
2. **引用白名单 + 一次受限重答**——用最小成本拦住最常见的一类幻觉（伪造来源）；
3. **确定性兜底**（流程抽取按"办理阶段"排序）——承认模型不稳，用规则补最后一段；
4. **独立库评测 + 真实 HTTP + SSE**——评测走生产同款链路，不用 mock 自欺；
5. **口径表**——"这个数字实际是什么、不能怎么说"，建议每个 AI 项目都写一份。

### 可以改进（按优先级）

| # | 问题 | 建议 |
| --- | --- | --- |
| 1 | 关键词规则硬编码（`PROCEDURE_HINTS`、`STAGE_ORDER`、`REFUSAL_HINTS`） | 外置为配置或资源文件，纳入评测；语料一换就要重标，硬编码会悄悄漂移 |
| 2 | 无 query 改写，跨段题 recall@3 只有 0.75 | 加一次"问题→检索式"的轻量改写并 A/B，用同一套 50 题验证净收益 |
| 3 | 引用"合法 ≠ 支持结论" | 引入小模型做蕴含判定（NLI）作为抽检辅助，先离线评估再上线 |
| 4 | 对话记忆缺失，README 表述易误解 | 要么补最小记忆（见 §7.4），要么把"多轮对话"改成"连续提问（无记忆）" |
| 5 | ADR 写 Spring AI，pom 未引入 | 同步 ADR 或补依赖，避免文档-代码漂移 |
| 6 | 单机 8 线程池、2C2G 未验证 | B9 前必须按 `docs/design/load-test-design.md` 实跑并发，否则 3s 承诺无依据 |

---

## 10. 速查表

| 概念 | 本项目 | 证据 |
| --- | --- | --- |
| AI Agent（自主智能体） | 否 | 无规划器、无工具选择、无开放循环 |
| 链式 LLM 应用（L1） | 是 | `QaService.stream()` 固定五步 |
| RAG | 是（核心） | top20 → rerank top3 → 生成 |
| Context Engineering | 是（核心） | 切块实验、邻块扩展、预算、ACL 前置、引用白名单 |
| Harness Engineering | 是（扎实） | 契约、假模型、真库集成测试、评测台、CI 门禁 |
| Loop Engineering（运行时） | 否 | 单向流水线；仅数据面状态机循环 |
| Loop Engineering（研发侧） | 是 | spike→ADR→spec→change→eval→archive |
| Skills | 开发侧有，运行侧无 | `.agents/skills/*/SKILL.md` |
| 短期记忆 | 无（明确不做） | `AskRequest` 无 history；proposal 明示 |
| 长期记忆 | 知识库式 | `doc` / `chunks` / `embedding` |
| 情节/审计记录 | 有，只写不读 | `qa_log` / `audit_log` / `feedback` |
| 用户画像 | 无 | requirements N4 |
| 工具调用 / function calling | 无 | 全仓无相关代码 |
| 多智能体协作 | 无 | 单体单链路 |
| 熔断/降级/取消传播 | 有 | `DashScopeLlmClient`、`QaController` |
| 评测闭环 | 有 | `eval/run_eval.py` + `docs/eval/*.md` |

---

## 附：如何自行验证本文结论

```bash
# 1) 确认没有 tool calling / agent 编排
grep -rin "tool_call\|function_call" server/src/main/java

# 2) 确认提问不带历史
grep -n "record AskRequest" -A2 server/src/main/java/com/ragkb/qa/QaController.java

# 3) 确认链路顺序与护栏
sed -n '140,280p' server/src/main/java/com/ragkb/qa/QaService.java

# 4) 确认技能只在开发侧
ls .agents/skills .codebuddy/skills

# 5) 跑规格校验（需要 openspec CLI）
openspec validate --all --strict

# 6) 跑测试（需要一个可用的 PG16+pgvector）
cd server && mvn -B -q verify
```

---

## 结语

这个项目最值得考虑的，不是"怎么做一个 Agent"，而是**"怎么判断一个场景不该做 Agent"**——然后把省下来的自由度，全部换成可验证、可回滚、可解释的工程量。

它没有让模型自己决定去查什么、查几次、信不信；它只是把"该看哪些资料"这件事做到极致，再用三层护栏保证模型不越界。结果是：回答可能不够聪明，但**每一条结论都能点回原文，每一次失败都有明确归因**。

在一个要对外承诺、要过合规、要值班的系统里，这个交换是划算的。
