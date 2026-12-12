-- V5 retrieval-answering：问答留痕与反馈。
-- qa_log 一次问答一行；feedback 与 qa_log 关联，同一账号对同一回答只记一次。
CREATE TABLE IF NOT EXISTS ragkb.qa_log (
  answer_id      text PRIMARY KEY,
  user_id        bigint      NOT NULL,
  question       text        NOT NULL,
  answer         text,
  citations      jsonb,
  model          text,
  ttft_ms        int,
  total_ms       int,
  citation_check text,
  created_at     timestamptz NOT NULL DEFAULT now()
);
COMMENT ON COLUMN ragkb.qa_log.citation_check IS 'passed / retried / refused；passed 不代表内容已验证';

CREATE TABLE IF NOT EXISTS ragkb.feedback (
  id         bigserial PRIMARY KEY,
  answer_id  text        NOT NULL REFERENCES ragkb.qa_log(answer_id) ON DELETE CASCADE,
  user_id    bigint      NOT NULL,
  verdict    text        NOT NULL CHECK (verdict IN ('useful','not_useful','wrong_citation')),
  note       text,
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (user_id, answer_id)
);

CREATE INDEX IF NOT EXISTS qa_log_user_idx ON ragkb.qa_log(user_id, created_at DESC);
