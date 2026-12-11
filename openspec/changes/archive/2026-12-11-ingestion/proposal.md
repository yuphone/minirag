# 变更提案：ingestion

## Why
auth-foundation 之后系统能认人了，但还没有"资料怎么进来"。没有入库，检索与生成都无米下锅；且入库必须自带去重、异步状态与删除级联，否则后期补代价更大。

## What Changes
- 新增 `V3__ingestion.sql`：`doc` 补 `content_hash / status / size_bytes / original_name / storage_path / created_at`，新增 `chunks(doc_id, seq, content, embedding vector(1024))`；
- 上传接口（multipart，先支持 txt/md）：流式落盘、计算 content_hash、去重、写库并置 `pending`，**不同步等嵌入**；
- 后台 worker（定时）领取 `pending` → `processing` → 切块 500/50 → 批量嵌入（10/批，退避重试）→ `ready`；失败置 `failed` 并记审计；
- 删除接口：级联清理 chunks、acl、落盘文件，记审计；
- 仅内部角色可上传；客户上传返回 403。

## 规格影响
- `openspec/specs/ingestion`：新增上传回执、去重、切块、异步状态、SLA、删除级联、权限与审计七条需求（见 delta）。

## 不做什么
- 不做 PDF/Office 解析（下一变更）；
- 不做向量索引（小语料顺序扫描）；
- 不做 citation-guard（并入 retrieval-answering）；
- 不实现 auth-hardening 的四项待办。

## 验收
8 条测试：回执、去重、空/超限、块数、SLA 模拟、删除级联、customer 403、嵌入失败重试。
