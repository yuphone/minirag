-- V7 auth-alignment：首个管理员强制改密所需的标记。
--
-- 口径：
--   * 初始管理员由启动引导创建（环境变量或随机口令），must_change_pw = true；
--   * 首次登录后除改密/登出外的接口一律 403 password_change_required；
--   * 改密成功后清零该标记，并轮换该账号全部会话。
ALTER TABLE ragkb.app_user ADD COLUMN IF NOT EXISTS must_change_pw boolean NOT NULL DEFAULT false;
COMMENT ON COLUMN ragkb.app_user.must_change_pw IS 'true 表示首次登录必须改密；改密成功后置 false';
