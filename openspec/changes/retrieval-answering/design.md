# 设计：retrieval-answering

## SSE 契约（与 api/openapi.yaml 同步）

`POST /api/v1/ask/stream`，`Accept: text/event-stream`，鉴权同其他接口（SID cookie + CSRF）。

| 事件 | data | 前端行为 |
| --- | --- | --- |
| `token` | `{"text":"片段"}` | 追加到回答区 |
| `citations` | `{"items":[{"docId","seq","title","url"}]}` | 渲染引用列表（可点开） |
| `correction` | `{"reason":"citation_out_of_scope","answer":"新回答","citations":[...]}` | **替换**已显示回答，不追加 |
| `refusal` | `{"reason":"no_answer|guard_failed","citations":[...]}` | 替换为拒答文案，禁用反馈 |
| `done` | `{"answerId","model","citationCheck":"passed|retried|refused"}` | 结束；允许反馈 |

约束：
- 首个 `token` 必须在生成开始后立刻发出，**服务端不得聚合成完整文本再发**；
- `citations` 在生成完成后一次性给出（此时才知道引用了哪些块）；
- 越界时先发 `correction`（新回答流式）或 `refusal`，前端必须以"替换"而非"追加"处理；
- 连接中断不重放；重试由前端发起新请求。

## 服务端流程

1. 鉴权 + 限流（按账号）；
2. 检索：ACL 前置过滤的 top20 → 重排 top3；
3. 先发 `citations`（top3 的白名单）供前端占位；
4. 流式生成：逐 token 转发；同时累积全文；
5. 生成结束：抽取 `[doc#seq]` → 白名单校验；
6. 越界：带"只允许引用以下片段"重答一次，流式发 `correction`；仍越界则 `refusal`；
7. 落 `qa_log`（问题、回答、引用、模型、耗时、校验结果）+ 审计 `query`。

## 与 CitationGuard 的关系

Python Spike 的规则原样移植：抽取 → 白名单 → 重答一次 → 拒答；但**校验在流式之后**，因此守卫的产出以 `correction`/`refusal` 表达，而不是"先校验再发"。

## 风险

- 越界发生在生成后，用户会先看到错误回答再被替换；`correction` 必须显著提示"已更正"；
- 首字受百炼网络抖动影响，需在客户端记录 TTFB 与服务端 `token` 时间双口径；
- 暂无向量索引，20 路并发下检索会退化（见 `docs/design/load-test-design.md`）。
