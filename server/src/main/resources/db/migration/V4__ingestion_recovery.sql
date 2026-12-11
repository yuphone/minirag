-- V4：worker 崩溃恢复与去重键修正。
-- 1) attempts / processing_started_at：用于"重启扫描 + processing 超时重置 + 失败上限（死信）"；
-- 2) 去重键由 content_hash 单列改为 (content_hash, visibility)：同内容不同可见性不能复用，
--    否则内部资料会被当成"已存在的对外文档"。
ALTER TABLE ragkb.doc ADD COLUMN IF NOT EXISTS attempts int NOT NULL DEFAULT 0;
ALTER TABLE ragkb.doc ADD COLUMN IF NOT EXISTS processing_started_at timestamptz;

DROP INDEX IF EXISTS doc_content_hash_uniq;
CREATE UNIQUE INDEX IF NOT EXISTS doc_content_hash_vis_uniq
  ON ragkb.doc(content_hash, visibility) WHERE content_hash IS NOT NULL;

-- 便于 worker 与清理任务扫描
CREATE INDEX IF NOT EXISTS doc_status_idx ON ragkb.doc(status, created_at);
