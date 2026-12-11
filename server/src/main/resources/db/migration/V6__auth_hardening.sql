-- V6 auth-hardening：会话只存哈希、账号停用、审计职责分离与保留期。
--
-- 约定：
--   * SID 明文只存在于浏览器 cookie，库里只存 SHA-256；
--   * 停用账号立刻删会话，避免"停用了还能用旧 cookie"；
--   * 审计表/触发器函数尽量交给独立角色 ragkb_audit_owner，应用账号只保留
--     INSERT/SELECT；若迁移账号没有 CREATEROLE 权限则跳过，触发器仍兜底；
--   * 保留期清理走 SECURITY DEFINER 函数，触发器用本地 GUC 放行。

-- 1) 会话：不存明文 token；旧会话无法补哈希，直接作废要求重新登录
ALTER TABLE ragkb.sess ADD COLUMN IF NOT EXISTS token_hash text;
DELETE FROM ragkb.sess;
ALTER TABLE ragkb.sess DROP COLUMN IF EXISTS token;
ALTER TABLE ragkb.sess ALTER COLUMN token_hash SET NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS sess_token_hash_uq ON ragkb.sess (token_hash);
CREATE INDEX IF NOT EXISTS sess_user_id_idx ON ragkb.sess (user_id);
COMMENT ON COLUMN ragkb.sess.token_hash IS 'SID token 的 SHA-256 十六进制；明文只存在于浏览器 cookie';

-- 2) 账号生命周期：停用标记
ALTER TABLE ragkb.app_user ADD COLUMN IF NOT EXISTS disabled_at timestamptz;
COMMENT ON COLUMN ragkb.app_user.disabled_at IS '非空表示已停用；停用时同时删除该账号所有会话';

-- 3) 触发器：仅当调用方显式开启本地 GUC 时允许 DELETE（保留期清理专用）
CREATE OR REPLACE FUNCTION ragkb.audit_append_only() RETURNS trigger AS $$
BEGIN
  IF TG_OP = 'DELETE' AND current_setting('ragkb.audit_purge', true) = 'on' THEN
    RETURN OLD;
  END IF;
  RAISE EXCEPTION 'audit_log is append-only (% rejected)', TG_OP;
END;
$$ LANGUAGE plpgsql;

-- 4) 保留期清理：以表 owner 身份删除，应用账号只需 EXECUTE
CREATE OR REPLACE FUNCTION ragkb.audit_purge(retain_days int) RETURNS bigint
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ragkb, pg_temp
AS $$
DECLARE
  removed bigint;
BEGIN
  IF retain_days IS NULL OR retain_days < 1 THEN
    RAISE EXCEPTION 'retain_days must be >= 1';
  END IF;
  PERFORM set_config('ragkb.audit_purge', 'on', true);
  DELETE FROM ragkb.audit_log WHERE ts < now() - make_interval(days => retain_days);
  GET DIAGNOSTICS removed = ROW_COUNT;
  PERFORM set_config('ragkb.audit_purge', 'off', true);
  RETURN removed;
END;
$$;

-- 5) 尝试建立独立 owner 角色；无权限时保留现状（触发器仍然拦住 UPDATE/DELETE）
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ragkb_audit_owner') THEN
    BEGIN
      CREATE ROLE ragkb_audit_owner NOLOGIN;
    EXCEPTION WHEN insufficient_privilege THEN
      RAISE NOTICE 'skip creating ragkb_audit_owner: migration role lacks CREATEROLE';
    END;
  END IF;
END $$;

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ragkb_audit_owner') THEN
    -- 表 owner 使用表仍需 schema USAGE；漏了这句会让 SECURITY DEFINER 清理函数报
    -- "permission denied for schema ragkb"
    GRANT USAGE ON SCHEMA ragkb TO ragkb_audit_owner;
    ALTER TABLE ragkb.audit_log OWNER TO ragkb_audit_owner;
    ALTER FUNCTION ragkb.audit_append_only() OWNER TO ragkb_audit_owner;
    ALTER FUNCTION ragkb.audit_purge(int) OWNER TO ragkb_audit_owner;
    REVOKE ALL ON ragkb.audit_log FROM PUBLIC;
    REVOKE EXECUTE ON FUNCTION ragkb.audit_purge(int) FROM PUBLIC;
  ELSE
    RAISE NOTICE 'ragkb_audit_owner missing: audit_log stays owned by migration role, trigger-only protection';
  END IF;
END $$;

-- 应用账号（迁移连接所用角色）只保留 INSERT/SELECT 与保留期函数
GRANT SELECT, INSERT ON ragkb.audit_log TO CURRENT_USER;
REVOKE UPDATE, DELETE, TRUNCATE ON ragkb.audit_log FROM CURRENT_USER;
GRANT EXECUTE ON FUNCTION ragkb.audit_purge(int) TO CURRENT_USER;
