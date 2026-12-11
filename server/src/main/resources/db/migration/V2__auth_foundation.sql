-- V2 auth-foundation：账号、会话、资料与授权、审计。
-- 约定：
--   * 所有对象放在 ragkb schema，避免与 Spike 的 public 表混用；
--   * ACL 默认拒绝：没有 doc_acl 行就看不到；
--   * 审计只追加：用触发器拦住 UPDATE/DELETE，应用账号改不动。
CREATE TABLE ragkb.app_user (
  id            bigserial PRIMARY KEY,
  username      text      NOT NULL UNIQUE,
  pw_hash       text      NOT NULL,
  role          text      NOT NULL CHECK (role IN ('admin','internal','customer')),
  failed_count  int       NOT NULL DEFAULT 0,
  locked_until  timestamptz,
  created_at    timestamptz NOT NULL DEFAULT now()
);
COMMENT ON COLUMN ragkb.app_user.failed_count IS '连续失败次数，登录成功后清零';
COMMENT ON COLUMN ragkb.app_user.locked_until IS '锁定截止时间；为空或已过期表示未锁定';

CREATE TABLE ragkb.sess (
  token      text        PRIMARY KEY,
  user_id    bigint      NOT NULL REFERENCES ragkb.app_user(id) ON DELETE CASCADE,
  csrf       text        NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  last_seen  timestamptz NOT NULL DEFAULT now()
);
COMMENT ON TABLE ragkb.sess IS '自定义会话表（不引入 Spring Session，避免两套模型）';

CREATE TABLE ragkb.doc (
  doc_id     text        PRIMARY KEY,
  title      text        NOT NULL,
  visibility text        NOT NULL CHECK (visibility IN ('internal','external')),
  published  boolean     NOT NULL DEFAULT false,
  updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE ragkb.doc_acl (
  doc_id  text   NOT NULL REFERENCES ragkb.doc(doc_id) ON DELETE CASCADE,
  user_id bigint NOT NULL REFERENCES ragkb.app_user(id) ON DELETE CASCADE,
  PRIMARY KEY (doc_id, user_id)
);

CREATE TABLE ragkb.audit_log (
  id     bigserial   PRIMARY KEY,
  actor  text        NOT NULL,
  action text        NOT NULL,
  target text        NOT NULL,
  result text        NOT NULL,
  ts     timestamptz NOT NULL DEFAULT now()
);

-- 审计只追加：任何 UPDATE/DELETE 直接抛错（应用层也不提供这些接口）
CREATE OR REPLACE FUNCTION ragkb.audit_append_only() RETURNS trigger AS $$
BEGIN
  RAISE EXCEPTION 'audit_log is append-only (% rejected)', TG_OP;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS audit_no_update ON ragkb.audit_log;
CREATE TRIGGER audit_no_update
  BEFORE UPDATE OR DELETE ON ragkb.audit_log
  FOR EACH ROW EXECUTE FUNCTION ragkb.audit_append_only();
