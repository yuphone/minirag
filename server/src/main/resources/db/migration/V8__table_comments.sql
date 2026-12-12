-- V8 表与列的 COMMENT 补全（纯元数据迁移，不改任何结构与数据）。
--
-- 背景：V2~V7 只给少量列写了注释，业务表大多"裸奔"。半年后再看库，没人能从字段名
--       推出"published 对谁生效""citation_check=passed 到底保不保证内容正确"。
-- 约定：
--   * 只执行 COMMENT ON，不改列类型、约束、索引，可安全重放（重复执行覆盖同一注释）；
--   * 注释里写清：含义 + 取值集合 + 谁来写 + 与哪张表/哪个角色相关；
--   * 注释不与代码冲突：枚举值以当前代码实际写入的值为准（见各行说明）；
--   * 中文注释直接用单引号字符串，字符串内部的单引号需双写。
-- 回滚：COMMENT ON ... IS NULL 即可清空，不影响数据。

-- ============================================================================
-- 1. schema
-- ============================================================================
COMMENT ON SCHEMA ragkb IS 'RAG 知识库应用的唯一 schema：账号、资料、切块向量、问答留痕、审计全部在此；public 不使用';

-- ============================================================================
-- 2. ragkb.app_user —— 账号
-- ============================================================================
COMMENT ON TABLE ragkb.app_user IS
  '账号表：登录、角色与生命周期。口令只存 BCrypt 哈希；停用/锁定/强制改密三件事分别由 disabled_at、locked_until、must_change_pw 表达，互不替代';

COMMENT ON COLUMN ragkb.app_user.id IS
  '账号主键（自增）。sess.user_id 与 doc_acl.user_id 引用它；audit_log 与 qa_log 只存用户名/id 快照，不建外键';
COMMENT ON COLUMN ragkb.app_user.username IS
  '登录名，全局唯一，创建后不可改。审计里 actor 字段存的就是这个用户名，便于账号删除后仍可追溯';
COMMENT ON COLUMN ragkb.app_user.pw_hash IS
  '口令的 BCrypt 哈希（含盐），不存明文、不可逆。改密时整行替换；任何日志与接口都不得回显该值';
COMMENT ON COLUMN ragkb.app_user.role IS
  '角色，三选一：admin=管理员（可发布/下线、授权、管理账号）；internal=内部成员（可上传、可问答，可见范围由 doc_acl 决定）；customer=外部客户（只读，且只能看到 external 且 published 的资料）';
COMMENT ON COLUMN ragkb.app_user.failed_count IS
  '连续登录失败次数，登录成功后清零；达到 5 次时写入 locked_until（见 AuthService），提示语不区分"账号不存在"与"密码错误"以防枚举';
COMMENT ON COLUMN ragkb.app_user.locked_until IS
  '锁定截止时间；为空或已过期表示未锁定。锁定期间即使口令正确也拒绝登录，到期自动解除，管理员可用 unlock 接口提前解除';
COMMENT ON COLUMN ragkb.app_user.disabled_at IS
  '停用时间；非空表示账号已停用（登录直接拒绝、不再进入任何可见性计算）。停用同时删除该账号全部会话与 doc_acl 授权行，保证"停用即失效"';
COMMENT ON COLUMN ragkb.app_user.must_change_pw IS
  'true=首次登录必须改密：除改密/登出外的接口返回 403 password_change_required。初始管理员由启动引导创建时置 true，改密成功后置 false';
COMMENT ON COLUMN ragkb.app_user.created_at IS
  '账号创建时间（服务器时区时间戳）。用于账号审计与小程序排序，不参与鉴权判断';

-- ============================================================================
-- 3. ragkb.sess —— 会话
-- ============================================================================
COMMENT ON TABLE ragkb.sess IS
  '自定义会话表（刻意不引 Spring Session，避免两套会话模型）。一行=一个浏览器会话；库内只存 SID 的 SHA-256，明文 SID 仅存在于浏览器 cookie';

COMMENT ON COLUMN ragkb.sess.token_hash IS
  'SID token 的 SHA-256 十六进制串（64 位），唯一。查会话时把 cookie 里的明文哈希后比对；V6 升级时清空过旧会话，历史明文无法补哈希';
COMMENT ON COLUMN ragkb.sess.user_id IS
  '所属账号，外键 app_user(id)，ON DELETE CASCADE：删账号即清该账号全部会话';
COMMENT ON COLUMN ragkb.sess.csrf IS
  '该会话专属的 CSRF token；所有写操作（POST/PUT/DELETE）必须带 X-XSRF-TOKEN 且与之相等，否则 403';
COMMENT ON COLUMN ragkb.sess.created_at IS
  '会话创建时间。判定"绝对会话上限"（默认 12 小时 PT12H）：即使持续操作，满 12 小时也必须重新登录';
COMMENT ON COLUMN ragkb.sess.last_seen IS
  '最近一次通过鉴权的请求时间。判定"空闲超时"（默认 30 分钟 PT30M）：超过即失效。每次请求刷新，但不改变 created_at';

-- ============================================================================
-- 4. ragkb.doc —— 资料主表
-- ============================================================================
COMMENT ON TABLE ragkb.doc IS
  '资料主表：一行=一份上传文档。status 是入库状态机，published/visibility 只影响 customer 可见性，真正"谁能看"由 doc_acl 逐人授权决定（详见检索 SQL 的三重条件）';

COMMENT ON COLUMN ragkb.doc.doc_id IS
  '文档主键（应用生成的 UUID）。chunks.doc_id、doc_acl.doc_id 引用它；引用标注 [docId#seq] 的前半段就是本字段';
COMMENT ON COLUMN ragkb.doc.title IS
  '文档标题，当前取上传时的原始文件名。用于列表展示与筛选，不参与检索权重';
COMMENT ON COLUMN ragkb.doc.visibility IS
  '内容分级：internal=内部资料（永远不对 customer 可见）；external=可对外资料（仍需 published=true 且被 doc_acl 授权才对 customer 可见）。对 admin/internal 不限制可见性';
COMMENT ON COLUMN ragkb.doc.published IS
  '是否已对外发布，默认 false。只有 admin 可改（publish/unpublish 接口会刷新 updated_at）。仅当 visibility=external 时才有意义：下线后 customer 立即不可检索、不可引用';
COMMENT ON COLUMN ragkb.doc.content_hash IS
  '文件内容 SHA-256（16 进制）。与 visibility 组成部分唯一索引 doc_content_hash_vis_uniq 做去重：同内容同可见性只存一份；同内容不同可见性各存一份。为空的历史数据不参与唯一性';
COMMENT ON COLUMN ragkb.doc.status IS
  '入库状态机：pending=已收下待处理；processing=worker 已抢占处理中；ready=切块与向量已入库、可被检索；failed=重试耗尽进入死信，不再自动重试。只有 ready 参与检索';
COMMENT ON COLUMN ragkb.doc.size_bytes IS
  '上传文件字节数。应用侧上限 2MB（ragkb.upload.max-bytes）；超限在入库前就被拒绝，不会产生本行';
COMMENT ON COLUMN ragkb.doc.original_name IS
  '上传时的原始文件名（含扩展名），用于人工核对与重传定位。当前只接受 UTF-8 的 .txt/.md';
COMMENT ON COLUMN ragkb.doc.storage_path IS
  '原始文件在本机的落盘相对/绝对路径（ragkb.storage.dir 下）。孤儿清理任务据此判断文件是否仍被引用；文档删除后文件才会被回收';
COMMENT ON COLUMN ragkb.doc.failed_reason IS
  '失败原因文本，仅 status=failed 时有值（如 stale processing, attempts exhausted 或解析/嵌入异常信息）。ready 时被清空';
COMMENT ON COLUMN ragkb.doc.created_at IS
  '接收时间。worker 按它升序取最早的 pending；列表默认按 doc_id 排序，不按本字段';
COMMENT ON COLUMN ragkb.doc.updated_at IS
  '最近一次发布/下线时间（setPublished 时刷新）。不放入库进度，进度看 status/processing_started_at';
COMMENT ON COLUMN ragkb.doc.attempts IS
  '已尝试处理次数，默认 0。每次失败或崩溃恢复 +1；达到上限（默认 3，ragkb.worker.max-attempts）置 failed，避免毒消息反复占用 worker';
COMMENT ON COLUMN ragkb.doc.processing_started_at IS
  '本次开始处理的时间；为空表示未在处理。超过 stale-minutes（默认 10 分钟）仍停在 processing，视为进程崩溃遗留，恢复任务会重置回 pending 或直接置 failed';

-- ============================================================================
-- 5. ragkb.chunks —— 切块与向量
-- ============================================================================
COMMENT ON TABLE ragkb.chunks IS
  '切块与向量表：一行=一个语义块。块文本按 500 字 / 重叠 50 切分（Chunking.SIZE/OVERLAP），向量由百炼 text-embedding-v4 生成并锁定 1024 维。当前不建向量索引，靠顺序扫描 + <=> 余弦距离排序';

COMMENT ON COLUMN ragkb.chunks.doc_id IS
  '所属文档，外键 doc(doc_id)，ON DELETE CASCADE：删文档即清块，不留孤儿向量';
COMMENT ON COLUMN ragkb.chunks.seq IS
  '块在文档内的序号，从 0 开始，与 doc_id 组成主键。引用标注 [docId#seq] 的后半段；相邻块扩展（±3）也按它取邻域';
COMMENT ON COLUMN ragkb.chunks.content IS
  '块正文（已去除多余空白）。检索命中后原样拼进模型上下文，并作为引用回链展示的原文片段；不含标题路径等元数据（属于 retrieval-context 变更的待办）';
COMMENT ON COLUMN ragkb.chunks.embedding IS
  '1024 维向量（pgvector vector 类型，L2 归一化由模型侧保证）。相似度用余弦距离运算符 <=>；换模型或维度等于全量重算，必须走变更';

-- ============================================================================
-- 6. ragkb.doc_acl —— 按人授权
-- ============================================================================
COMMENT ON TABLE ragkb.doc_acl IS
  '按人授权表：一行=(资料, 账号)，表示该账号可检索该资料。默认拒绝——没有行就看不到，不存在按角色整体授权的默认。对 customer 一定按人授权，不得按客户公司整体授权（需求 3.3）';

COMMENT ON COLUMN ragkb.doc_acl.doc_id IS
  '被授权的资料，外键 doc(doc_id)，ON DELETE CASCADE；与 user_id 组成复合主键，天然防止重复授权';
COMMENT ON COLUMN ragkb.doc_acl.user_id IS
  '被授权的账号，外键 app_user(id)，ON DELETE CASCADE。上传者会在入库时自动写入一条自身授权（"上传者默认可见自己上传的资料"）';

-- ============================================================================
-- 7. ragkb.qa_log —— 问答留痕
-- ============================================================================
COMMENT ON TABLE ragkb.qa_log IS
  '问答留痕：一次提问一行，正常回答、拒答、上游不可用都会落一行。是评测与试点的数据源；user_id 不建外键，便于账号删除后仍保留历史统计';

COMMENT ON COLUMN ragkb.qa_log.answer_id IS
  '回答主键（应用生成的 UUID）。feedback.answer_id 引用它；done 事件与前端"每条回答独立反馈"都用这个 id';
COMMENT ON COLUMN ragkb.qa_log.user_id IS
  '提问账号 id（快照，无外键）。账号删除后历史仍保留该 id，统计按 id 聚合不需要回查 app_user';
COMMENT ON COLUMN ragkb.qa_log.question IS
  '用户原始问题文本（未做改写）。用于复现、题集沉淀和按问题聚类，不做脱敏以外的加工';
COMMENT ON COLUMN ragkb.qa_log.answer IS
  '最终答案全文。拒答时为 NULL 或空串；unavailable 时可能是半截答案（partial），此时 citations 为空且 citation_check=unavailable';
COMMENT ON COLUMN ragkb.qa_log.citations IS
  '引用数组（jsonb），元素形如 "docId#seq"，只包含实际被答案引用的块。citation_check=refused 时为空数组';
COMMENT ON COLUMN ragkb.qa_log.model IS
  '实际使用的生成模型 id（如 qwen4-max）。拒答与 unavailable 记 none；换模型属于变更，需重跑评测并在此字段体现差异';
COMMENT ON COLUMN ragkb.qa_log.ttft_ms IS
  '首字耗时（毫秒）预留字段：当前代码不写入（恒为 NULL）。首字口径请用评测脚本采集的 done.timings.firstTokenMs = 检索 + 重排 + LLM 首字';
COMMENT ON COLUMN ragkb.qa_log.total_ms IS
  '整段耗时（毫秒，从请求开始到落库）。注意它是端到端耗时，不是首字；统计首字延迟不得用本字段代替';
COMMENT ON COLUMN ragkb.qa_log.citation_check IS
  '引用校验结果：passed=答案通过引用白名单校验并正常下发（只代表引用 id 合法，不代表内容支持结论）；retried=越界后带白名单重答成功；refused=拒答（no_answer 或 guard_failed）；unavailable=上游/基础设施失败（不得计入拒答与 TTFT）';
COMMENT ON COLUMN ragkb.qa_log.created_at IS
  '落库时间，用于按天统计量与延迟；与回答完成时间基本一致（在 done 之前写入）';

-- ============================================================================
-- 8. ragkb.feedback —— 回答反馈
-- ============================================================================
COMMENT ON TABLE ragkb.feedback IS
  '回答反馈表：同一账号对同一条回答只记一次（唯一约束 user_id+answer_id，重复提交走 ON CONFLICT DO NOTHING）。反馈只用于质量改进，不对外展示';

COMMENT ON COLUMN ragkb.feedback.id IS
  '自增主键，仅内部使用';
COMMENT ON COLUMN ragkb.feedback.answer_id IS
  '被反馈的回答，外键 qa_log(answer_id)，ON DELETE CASCADE：问答记录被清理时反馈一并删除';
COMMENT ON COLUMN ragkb.feedback.user_id IS
  '反馈者账号 id（快照，无外键）。与 answer_id 组成唯一约束，保证"同人同答只记一次"';
COMMENT ON COLUMN ragkb.feedback.verdict IS
  '反馈结论三选一：useful=有用；not_useful=没用；wrong_citation=引用错误（对应页面"引用错误"按钮）。有用率分母 = useful+not_useful+wrong_citation，未反馈不计入';
COMMENT ON COLUMN ragkb.feedback.note IS
  '可选的一句话说明，用于人工复核；不参与自动统计，周报中不得粘贴原文中的敏感内容';
COMMENT ON COLUMN ragkb.feedback.created_at IS
  '反馈提交时间；试点周报按此时间切分当周数据';

-- ============================================================================
-- 9. ragkb.audit_log —— 操作审计（只追加）
-- ============================================================================
COMMENT ON TABLE ragkb.audit_log IS
  '操作审计表，只追加（append-only）：触发器 audit_no_update 拦截 UPDATE/DELETE，V6 起权限层也只给应用账号 SELECT/INSERT。保留期 365 天，由 SECURITY DEFINER 函数 audit_purge 清理。刻意不建外键，保证对象删除后仍可追责';

COMMENT ON COLUMN ragkb.audit_log.id IS
  '自增主键，仅用于排序与分页；不是业务 id，不要对外暴露';
COMMENT ON COLUMN ragkb.audit_log.actor IS
  '操作者用户名（与 app_user.username 对应，但无外键）。系统任务记 system；未登录的失败尝试记尝试时提交的用户名';
COMMENT ON COLUMN ragkb.audit_log.action IS
  '动作类型，实际取值包括：login、auth_failed、password.change、upload、ingest、delete、publish、unpublish、export、documents.list、acl.list、acl.grant、acl.revoke、query、refused、unavailable、correction、feedback、user.create、user.status、user.delete、user.unlock、user.list、cleanup';
COMMENT ON COLUMN ragkb.audit_log.target IS
  '操作对象：docId、answerId、用户名、问题文本或固定标识（如 doc-list、orphan-files、documents）';
COMMENT ON COLUMN ragkb.audit_log.result IS
  '结果描述，自由文本但有惯例：ok、ok chunks=N、denied-role、denied-self、not-found、self_operation、refused:no_answer、refused:guard_failed、unavailable、correction -> still-offending、failed attempts=N、removed=N 等';
COMMENT ON COLUMN ragkb.audit_log.ts IS
  '发生时间（服务器时钟）。保留期清理按此字段判断；排查事件时按它倒序查看';

-- ============================================================================
-- 10. Flyway 历史表（Flyway 自动创建，不归本迁移管理）
-- ============================================================================
DO $$
BEGIN
  -- 仅当历史表确实存在于 ragkb schema 时才注释，避免在未迁移的空库上报错
  IF EXISTS (SELECT 1 FROM information_schema.tables
             WHERE table_schema = 'ragkb' AND table_name = 'flyway_schema_history') THEN
    EXECUTE $c$COMMENT ON TABLE ragkb.flyway_schema_history IS
      'Flyway 迁移历史（自动维护）：installed_rank 顺序、version 版本号、checksum 内容校验和、success 是否成功。不要手工修改；校验和不匹配会导致应用拒绝启动'$c$;
  END IF;
END $$;

-- ============================================================================
-- 11. 自检：迁移后应无"缺表注释"的表
-- ============================================================================
DO $$
DECLARE
  missing text;
BEGIN
  SELECT string_agg(format('%s.%s', n.nspname, c.relname), ', ' ORDER BY c.relname)
    INTO missing
    FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
   WHERE n.nspname = 'ragkb'
     AND c.relkind = 'r'
     AND obj_description(c.oid, 'pg_class') IS NULL;
  IF missing IS NOT NULL THEN
    RAISE NOTICE '仍有缺少表注释的表: %', missing;
  ELSE
    RAISE NOTICE '全部业务表均已写表注释';
  END IF;
END $$;
