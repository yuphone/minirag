-- V3 ingestion：上传、去重、切块、异步状态。
-- 说明：向量列只建类型，不建索引（小语料顺序扫描；上万块后再评估 HNSW/IVFFlat）。
CREATE EXTENSION IF NOT EXISTS vector;

ALTER TABLE ragkb.doc ADD COLUMN IF NOT EXISTS content_hash  text;
ALTER TABLE ragkb.doc ADD COLUMN IF NOT EXISTS status        text NOT NULL DEFAULT 'pending';
ALTER TABLE ragkb.doc ADD COLUMN IF NOT EXISTS size_bytes    bigint;
ALTER TABLE ragkb.doc ADD COLUMN IF NOT EXISTS original_name text;
ALTER TABLE ragkb.doc ADD COLUMN IF NOT EXISTS storage_path  text;
ALTER TABLE ragkb.doc ADD COLUMN IF NOT EXISTS failed_reason text;
ALTER TABLE ragkb.doc ADD COLUMN IF NOT EXISTS created_at    timestamptz NOT NULL DEFAULT now();

ALTER TABLE ragkb.doc DROP CONSTRAINT IF EXISTS doc_status_check;
ALTER TABLE ragkb.doc ADD CONSTRAINT doc_status_check
  CHECK (status IN ('pending','processing','ready','failed'));

-- 同一内容只留一篇：空哈希（历史数据）不参与唯一性
CREATE UNIQUE INDEX IF NOT EXISTS doc_content_hash_uniq
  ON ragkb.doc(content_hash) WHERE content_hash IS NOT NULL;

CREATE TABLE IF NOT EXISTS ragkb.chunks (
  doc_id    text    NOT NULL REFERENCES ragkb.doc(doc_id) ON DELETE CASCADE,
  seq       int     NOT NULL,
  content   text    NOT NULL,
  embedding vector(1024) NOT NULL,
  PRIMARY KEY (doc_id, seq)
);
COMMENT ON TABLE ragkb.chunks IS '切块与向量；doc 删除时级联清理，避免孤儿块';
