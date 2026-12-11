# 变更提案：retrieval-answering

## Why
ingestion 之后库里有块了，但还不能回答问题。这一环同时决定三件对外可见的事：首字是否真的 3 秒内、每条结论能否核对、答不出来时会不会编。

## What Changes
- 检索：ACL 前置过滤的 top20（过滤在 SQL 内），重排取 top3；
- 生成：`qwen-plus`、`enable_thinking=false`、`max_tokens=1024`、`temperature=0.2`；
- **流式（SSE）**：`token / citations / correction / refusal` 四类事件，**不缓冲后整段下发**；
- 引用：结构化 `citations`；生成完成后跑 CitationGuard（Python 规则移植 Java），越界则 `correction` 替换或 `refusal`；
- 反馈：`POST /api/v1/feedback`，同一账号对同一回答只记一次；
- `qa_log`：记录问题、回答、引用、模型、耗时，供评测与审计。

## 顺序（本变更的关键决定）
```
token... -> citations -> done            （通过）
token... -> citations -> correction ...   （越界，重答并替换已显示回答）
token... -> refusal                       （无答案 / 重答仍越界）
```
先流式保证首字，再校验保证可核对；**不用"校验完再发"**，否则首字等于生成完成，3.1 不成立。

## 规格影响
- `retrieval`：ACL 前置过滤；
- `answering`：SSE 四事件与不缓冲；
- `citation-integrity`：流式后校验、correction/refusal 的可替换语义。

## 不做什么
- 不做多轮对话记忆；
- 不做语义蕴含判定（"引用真实但不支持结论"仍靠抽检）；
- 不做对外门户（B9 关闭）。
