# 设计：ingestion

## 落盘
上传**不整读进内存**：用 `MultipartFile.getInputStream()` 直接 `Files.copy` 到 `${ragkb.storage.dir}/<docId>.<ext>`，边写边算 SHA-256（`DigestInputStream`），得到 `content_hash` 后再决定去重。

## 状态机
```
pending -> processing -> ready
                     \-> failed（重试耗尽）
```
- 上传只写 `pending` 并入队，接口立即返回；
- worker 用 `UPDATE ... WHERE status='pending'` 抢占（单实例下足够；多实例需 `SKIP LOCKED`）；
- `failed` 保留原因，可人工重试（后续变更）。

## 切块
按字符切，500 字/块、重叠 50，与 ADR §10.5 定稿一致；块序号从 0 连续，供引用 `[doc#seq]` 使用。

## 嵌入
批量 10 条/请求（`text-embedding-v4` 上限实测 10），失败退避重试 2 次（1s、2s）；仍失败则整篇 `failed`，**不允许写入半篇的块**（避免"看起来 ready 但缺块"）。

## SLA
10 分钟是"提交后可被检索"的上限；测试用短轮询 + 手动触发 `processOne()` 验证状态推进，不依赖真实睡眠十分钟。

## 删除级联
`DELETE /documents/{docId}`：先删 chunks（外键 ON DELETE CASCADE 或显式 DELETE），再删 acl（CASCADE），最后删文件；任一步失败回滚，文件删除失败只记审计不回滚（孤儿文件可清理）。
