# 任务清单：ingestion-hardening

- [x] 生产上限 2MB（application.yml），测试仍用小值构造超限
- [x] 去重键改 `content_hash + visibility`（V4 迁移 + 查询条件）
- [x] V4：`attempts`、`processing_started_at`、状态索引
- [x] worker：超时 processing 重置；失败按尝试次数回 pending，3 次后 failed
- [x] 孤儿文件清理任务（保留时长可配，清理留审计）
- [x] 三条新增测试：同内容不同可见性、崩溃恢复/死信、孤儿清理（共 11 条）
