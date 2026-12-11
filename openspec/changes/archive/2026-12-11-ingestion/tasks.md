# 任务清单：ingestion

- [x] `V3__ingestion.sql`：doc 增字段 + chunks 表 + 外键级联
- [x] 上传：流式落盘、SHA-256、去重、写 pending，不同步等嵌入
- [x] 仅内部角色可上传（客户 403），审计留痕
- [x] worker：抢占 pending、切块 500/50、批量嵌入 10/条 + 退避重试
- [x] 状态流转 pending/processing/ready/failed，失败原因可查
- [x] 删除：chunks + acl + 文件级联，审计
- [x] 8 条测试（回执/去重/空超限/块数/SLA 模拟/删除级联/customer 403/嵌入重试）
- [x] CI：`openspec validate --all --strict` + `mvn verify`（真实 PG service container）
