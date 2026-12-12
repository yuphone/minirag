# 数据库 SQL 说明：环境要求、文件位置、迁移作用、表结构与字段关系

- 版本：v1.2（2026-12-12；新增第 0 节"所需数据库环境"、第 2.8 节"V8 注释迁移"）
- 适用代码：`spike/d1-d4` 分支当前实现（Flyway 版本 8）
- 所需数据库：**PostgreSQL 16 + pgvector**（`vector(1024)` 与 `<=>` 运算符），库名 `ragkb`，schema `ragkb`
- 注释完整性：8 张业务表、56 个字段均已写 `COMMENT`，见第 2.8 节
- 上游：`server/src/main/resources/db/migration/*.sql`、`docs/requirements.md`、`openspec/project.md`
- 用途：一份读完就能知道"要装什么数据库、SQL 在哪、每个脚本干什么、表之间怎么连、每个字段什么含义"的说明文档

**阅读顺序建议**：先看第 0 节确认环境能跑起来，再看第 1–2 节了解迁移文件，第 3–4 节看表关系与字段，第 5 节用于日常排错。

---

## 0. 所需数据库环境

### 0.1 一句话结论

**PostgreSQL 16 + pgvector 扩展**，数据库名 `ragkb`，所有对象放在 `ragkb` schema；应用通过 JDBC 连接，Flyway 负责建表。**MySQL / MariaDB / H2 / SQLite 均不可用**——`chunks.embedding` 用了 `vector(1024)` 类型与 `<=>` 距离运算符，只有 pgvector 提供。

### 0.2 版本矩阵

| 组件 | 版本要求 | 说明 |
| --- | --- | --- |
| PostgreSQL | **16**（实测 16.16） | 生产与 CI 同为 16；V1–V7 只用 16 及以上通用语法 |
| pgvector | 与 PG16 配套的发行版扩展（`pgvector/pgvector:pg16` 镜像自带） | V3 执行 `CREATE EXTENSION vector`；需已安装扩展包，仅建库不够 |
| 数据库名 | `ragkb`（可配） | `DB_URL` 可指向任意库名；评测用独立库 `ragkb_eval` |
| schema | `ragkb`（固定） | 全部表、函数、触发器都在此 schema；`public` 不使用 |
| 连接账号 | 本地 `ragkb`；生产需非超级用户 | 见 0.5 |
| JDBC 驱动 | `org.postgresql:postgresql`（随 Spring Boot 3.3.5 管理版本） | 只支持 PostgreSQL 协议 |
| 迁移工具 | Flyway `flyway-core` + `flyway-database-postgresql` | 版本由 Spring Boot BOM 决定，无需手工指定 |
| 应用框架 | Spring Boot 3.3.5 / JDK 18 | 用 `spring-boot-starter-jdbc`，无 ORM |

### 0.3 安装与启用的两种方式

**A. 本机 Docker（推荐，开发与评测同一口径）**

```bash
docker run -d --name pg-rag \
  -e POSTGRES_PASSWORD=ragkb \
  -e POSTGRES_USER=ragkb \
  -e POSTGRES_DB=ragkb \
  -p 127.0.0.1:5432:5432 \
  -v pg-ragkb-data:/var/lib/postgresql/data \
  pgvector/pgvector:pg16
```

镜像已包含 pgvector，无需单独安装扩展包；但**扩展仍要在库里创建**（见 0.4）。

**B. 原生安装（生产；不使用 Docker）**

```bash
# Ubuntu / Debian（包名以发行版为准，先 apt-cache search pgvector 确认）
sudo apt install postgresql-16 postgresql-16-pgvector

# macOS（开发机）
brew install postgresql@16 pgvector
```

生产 `postgresql.conf` 关键项（2C2G 口径）：

| 参数 | 值 | 原因 |
| --- | --- | --- |
| `listen_addresses` | `'127.0.0.1'` | 只允许本机访问，外部经 Nginx |
| `shared_buffers` | `128MB` | 2C2G 机器上不能更大 |
| `max_connections` | `20` | 应用连接池上限 5（`DB_POOL_MAX`），留余量给运维 |

### 0.4 初始化检查清单

```sql
-- 1) 版本（应为 16.x）
SELECT version();

-- 2) pgvector 是否可用（无输出说明扩展包未安装，而不是没启用）
SELECT name, default_version FROM pg_available_extensions WHERE name = 'vector';

-- 3) 创建扩展（必须由有权限的账号执行；V3 迁移也会尝试创建）
CREATE EXTENSION IF NOT EXISTS vector;
SELECT extversion FROM pg_extension WHERE extname = 'vector';

-- 4) 维度自检：应用要求 1024 维
SELECT vector_dims(ARRAY(SELECT random()::real FROM generate_series(1,1024))::vector);

-- 5) 迁移是否执行到最新（应用启动后）
SELECT version, success FROM ragkb.flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;
```

常见前置错误：

| 报错 | 原因 | 处理 |
| --- | --- | --- |
| `type "vector" does not exist` | 用了普通 `postgres:16` 镜像或未装扩展包 | 换 `pgvector/pgvector:pg16` 或安装 `postgresql-16-pgvector` |
| `permission denied to create extension "vector"` | 连接账号无超级用户权限 | 由管理员先创建扩展，应用启动后 V3 的 `IF NOT EXISTS` 会跳过 |
| `FATAL: password authentication failed` | `.env` 与容器口令不一致 | 对齐 `DB_USER` / `DB_PASSWORD` |
| `Connection refused` / 连 `::1` 失败 | 写了 `localhost` 解析到 IPv6 | JDBC 写 `127.0.0.1` |
| `schema "ragkb" is not empty but has no history table` | `public` 残留 Spike 表、或历史表放在了别的 schema | 保持 `schemas: ragkb`；旧库清理后重建 |

### 0.5 账号与权限要求

| 场景 | 需要的权限 | 说明 |
| --- | --- | --- |
| 本地开发 | 建库 + 在该库建 schema/表/扩展 | 默认 `ragkb` 用户即可 |
| 迁移执行 | 在 `ragkb` schema 内 `CREATE`；可选 `CREATEROLE` | 无 `CREATEROLE` 时 V6 跳过创建 `ragkb_audit_owner`，仅靠触发器兜底 |
| 应用运行（生产） | `SELECT/INSERT/UPDATE/DELETE` 业务表；审计表仅 `SELECT/INSERT` + `EXECUTE audit_purge` | "审计只 INSERT"要靠权限层强制，完整落地在 `ops-db-roles` 变更（**尚未实施**） |

> 当前实现中应用账号与迁移账号是同一个；生产应拆分为两个角色，属于已知缺口。

### 0.6 连接配置（`DB_*`）

| 变量 | 本地示例 | 说明 |
| --- | --- | --- |
| `DB_URL` | `jdbc:postgresql://127.0.0.1:5432/ragkb` | 评测用 `.../ragkb_eval` |
| `DB_USER` | `ragkb` | 生产替换为非超级用户 |
| `DB_PASSWORD` | `ragkb` | 生产放 `ragkb.env`（权限 600） |
| `DB_POOL_MAX` | `5` | Hikari 连接池上限，2C2G 不宜大 |
| `SPRING_FLYWAY_ENABLED` | `true` | 置 `false` 只跑 Web，不迁移 |

---

## 1. SQL 文件都在哪

### 1.1 唯一位置

**全部生产 DDL 都放在 Flyway 迁移目录**：

```text
server/src/main/resources/db/migration/
├── V1__baseline.sql              # 只建 schema
├── V2__auth_foundation.sql       # 账号、会话、资料、授权、审计
├── V3__ingestion.sql             # 入库：去重、切块、状态机
├── V4__ingestion_recovery.sql    # 崩溃恢复与去重键修正
├── V5__qa_log.sql                # 问答留痕与反馈
├── V6__auth_hardening.sql        # 会话哈希、停用、审计职责分离与保留期
├── V7__auth_alignment.sql        # 首个管理员强制改密
└── V8__table_comments.sql        # 表与列的 COMMENT 全量补全（纯元数据）
```

这些文件在构建时被打进 jar（`classpath:db/migration`），应用启动时由 Flyway 按版本号从低到高自动执行，执行记录写入 `ragkb.flyway_schema_history`。

### 1.2 为什么只有这一处

- **代码里没有内联 DDL**：`server/src/main/java` 下所有 SQL 都是 `JdbcTemplate` 的 DML（`SELECT / INSERT / UPDATE / DELETE`），不包含 `CREATE TABLE`；
- **没有 ORM 自动建表**：项目只用 `spring-boot-starter-jdbc`，没有 JPA/Hibernate，所以不存在 `ddl-auto` 生成的表；
- **测试库不是另一套 SQL**：测试连真实 PostgreSQL（`pgvector/pgvector:pg16`），跑同一份 Flyway 迁移，测试类只做数据播种；
- **Spike 目录的 SQL 不参与生产**：`spikes/` 是早期技术验证，按约定不合并 `main`，其中的探索脚本不属于本系统 schema。

### 1.3 相关配置

```yaml
spring:
  flyway:
    enabled: ${SPRING_FLYWAY_ENABLED:true}
    locations: classpath:db/migration
    baseline-on-migrate: false
    schemas: ragkb            # 历史表与业务对象统一放 ragkb
    default-schema: ragkb
    create-schemas: true
```

要点：

- `schemas: ragkb` 与 `default-schema: ragkb`：历史表也放 `ragkb`，避免 `public` 里残留 Spike 表导致"schema 非空但无历史表"启动失败；
- `baseline-on-migrate: false`：不自动打基线，旧库升级必须显式处理；
- 本地只想跑 Web（无库）时用 `SPRING_FLYWAY_ENABLED=false` 启动。

### 1.4 命名规则

Flyway 标准格式 `V<版本>__<说明>.sql`（双下划线）：

| 规则 | 含义 |
| --- | --- |
| `V1`、`V2`… 单调整数递增 | 已执行的文件**不可修改**，改动只能新增下一个版本 |
| 文件内容需幂等友好 | 大多用了 `IF NOT EXISTS` / `IF EXISTS`，便于在临时库反复验证 |
| 一个版本对应一个能力变更 | 与 `openspec/changes` 的能力划分对齐（auth / ingestion / retrieval 等） |

> 校验行为：Flyway 启动时会比对已执行文件的校验和，改了历史文件会直接报 `Migration checksum mismatch` 并拒绝启动。要改结构，只能新增 `V8__xxx.sql`。

---

## 2. 各 SQL 文件的作用

### 2.1 V1 —— 基线：只建 schema

| 项 | 内容 |
| --- | --- |
| 建的对象 | `CREATE SCHEMA IF NOT EXISTS ragkb` + schema 注释 |
| 刻意不做 | 不建任何业务表 |
| 原因 | 骨架阶段（`bootstrap-ragkb`）不写业务，避免"启动就有全套表"导致模型无人负责 |
| 可回滚性 | 无破坏性；删库即回滚 |

### 2.2 V2 —— auth-foundation：账号、会话、资料、授权、审计

| 建的对象 | 作用 |
| --- | --- |
| `ragkb.app_user` | 账号：用户名、口令哈希、角色、失败计数、锁定时间 |
| `ragkb.sess` | 自定义会话表（不引入 Spring Session，避免两套会话模型） |
| `ragkb.doc` | 资料主表（此时只有标题、可见性、发布态） |
| `ragkb.doc_acl` | 按人授权：**默认拒绝**，没有行就看不到 |
| `ragkb.audit_log` | 操作审计 |
| `ragkb.audit_append_only()` + 触发器 `audit_no_update` | 审计只追加：任何 `UPDATE/DELETE` 直接抛异常 |

设计约定（脚本头注释原文）：所有对象放 `ragkb` schema；ACL 默认拒绝；审计只追加。

### 2.3 V3 —— ingestion：去重、切块、异步状态

| 变更 | 作用 |
| --- | --- |
| `CREATE EXTENSION vector` | 启用 pgvector |
| `doc` 新增列 | `content_hash`（去重）、`status`（状态机）、`size_bytes`、`original_name`、`storage_path`、`failed_reason`、`created_at` |
| `doc_status_check` | 限定 `status ∈ {pending, processing, ready, failed}` |
| `doc_content_hash_uniq` | 内容哈希唯一（当时为单列） |
| `ragkb.chunks` | 切块与向量，主键 `(doc_id, seq)`，`ON DELETE CASCADE` |

关键决策：**向量列只建类型、不建索引**——小语料顺序扫描足够，避免在 2C2G 上把内存耗在索引构建；上万块后再评估 HNSW / IVFFlat。

### 2.4 V4 —— 崩溃恢复与去重键修正

| 变更 | 作用 |
| --- | --- |
| `attempts`、`processing_started_at` | 支持"重启扫描 + processing 超时重置 + 失败上限（死信）" |
| 唯一索引改为 `doc_content_hash_vis_uniq (content_hash, visibility)` | 同内容不同可见性必须各存一份，否则内部资料会被当成"已存在的对外文档" |
| `doc_status_idx (status, created_at)` | 便于 worker 与清理任务扫描 |

### 2.5 V5 —— retrieval-answering：问答留痕与反馈

| 建的对象 | 作用 |
| --- | --- |
| `ragkb.qa_log` | 一次问答一行：问题、答案、引用、模型、耗时、校验结果 |
| `ragkb.feedback` | 对某条回答的反馈，`UNIQUE (user_id, answer_id)` 保证同人同答只记一次 |
| `qa_log_user_idx (user_id, created_at DESC)` | 按人按时间倒序查问答历史 |

注意：`citations` 是 `jsonb`，形如 `["docId#seq", ...]`；`citation_check` 注释写明"passed 不代表内容已验证"。

### 2.6 V6 —— auth-hardening：会话哈希、停用、审计职责分离

| 变更 | 作用 |
| --- | --- |
| `sess.token_hash` 替代 `token` | 库里只存 SHA-256，明文 SID 只存在于浏览器 cookie；旧会话无法补哈希，迁移时直接清空 |
| `app_user.disabled_at` | 停用标记；停用时同时删除该账号所有会话 |
| 重写 `audit_append_only()` | 允许在本地 GUC `ragkb.audit_purge=on` 时 DELETE，仅供保留期清理 |
| `ragkb.audit_purge(retain_days)` | `SECURITY DEFINER` 函数：以表 owner 身份按保留期删除，应用账号只需 `EXECUTE` |
| 角色 `ragkb_audit_owner` | 尽力创建独立 owner 并转移表/函数所有权；无 `CREATEROLE` 权限时跳过，触发器仍兜底 |
| 权限收敛 | 应用账号仅 `SELECT, INSERT` 审计表，撤销 `UPDATE/DELETE/TRUNCATE` |

> 这一步是"审计只能追加"从**触发器兜底**升级为**权限层面强制**的关键；完整落地还需 `ops-db-roles` 变更（应用账号非超级用户）。

### 2.7 V7 —— auth-alignment：强制改密标记

| 变更 | 作用 |
| --- | --- |
| `app_user.must_change_pw boolean NOT NULL DEFAULT false` | `true` 表示首次登录必须改密；除改密/登出外接口返回 403 `password_change_required` |

### 2.8 V8 —— table_comments：给每张表、每一列补注释

| 项 | 内容 |
| --- | --- |
| 变更类型 | **纯元数据**：只有 `COMMENT ON`，不改列类型、约束、索引、数据 |
| 覆盖范围 | 8 张业务表全部写表注释；56 个列全部写列注释；`flyway_schema_history` 在存在时补表注释 |
| 注释内容 | 含义 + 枚举取值 + 谁来写 + 与哪张表/角色相关 + 常见误区（如 `passed` 不代表内容正确、`total_ms` 不是首字） |
| 可重放性 | 重复执行是安全的（同一条 COMMENT 覆盖自身）；回滚用 `COMMENT ON ... IS NULL` 即可 |
| 自检 | 脚本末尾用 `DO` 块扫描 `ragkb` schema 下所有表，若仍有表缺注释则 `RAISE NOTICE` 提示 |

为什么单独用一个版本：V1–V7 已在各环境执行过，**修改历史迁移会触发 Flyway checksum 校验失败并拒绝启动**，因此注释补全只能以新版本追加。

注释示例（`ragkb.doc.published`）：

```text
是否已对外发布，默认 false。只有 admin 可改（publish/unpublish 接口会刷新 updated_at）。
仅当 visibility=external 时才有意义：下线后 customer 立即不可检索、不可引用
```

### 2.9 直接在库里看注释

```sql
-- 1) 看某张表的完整结构 + 每个字段的注释（psql 客户端）
\d+ ragkb.doc

-- 2) 用 SQL 查表注释与列注释
SELECT obj_description('ragkb.doc'::regclass, 'pg_class') AS table_comment;

SELECT a.attname AS 列,
       col_description(c.oid, a.attnum) AS 注释
FROM pg_class c
JOIN pg_namespace n ON n.oid = c.relnamespace
JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
WHERE n.nspname = 'ragkb' AND c.relname = 'doc'
ORDER BY a.attnum;

-- 3) 体检：哪些表或列还没写注释
SELECT c.relname AS 表,
       obj_description(c.oid, 'pg_class') IS NULL AS 表缺注释,
       count(*) FILTER (WHERE col_description(c.oid, a.attnum) IS NULL) AS 缺注释列数
FROM pg_class c
JOIN pg_namespace n ON n.oid = c.relnamespace
JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
WHERE n.nspname = 'ragkb' AND c.relkind = 'r'
GROUP BY c.oid, c.relname;
```

> 结论：正常应为 8 张业务表"表缺注释=false、缺注释列数=0"；`flyway_schema_history` 是 Flyway 自建表，只有表注释，列注释为空属正常。

---

## 3. 库表关系总览

### 3.1 ER 图

```mermaid
erDiagram
    app_user ||--o{ sess : "拥有会话"
    app_user ||--o{ doc_acl : "被授权"
    doc ||--o{ doc_acl : "授权名单"
    doc ||--o{ chunks : "切块级联"
    app_user ||--o{ qa_log : "提问者"
    qa_log ||--o{ feedback : "回答反馈"

    app_user {
        bigint id PK
        text username UK
        text pw_hash
        text role
        int failed_count
        timestamptz locked_until
        timestamptz disabled_at
        boolean must_change_pw
        timestamptz created_at
    }
    sess {
        text token_hash PK
        bigint user_id FK
        text csrf
        timestamptz created_at
        timestamptz last_seen
    }
    doc {
        text doc_id PK
        text title
        text visibility
        boolean published
        text content_hash
        text status
        bigint size_bytes
        text original_name
        text storage_path
        text failed_reason
        int attempts
        timestamptz processing_started_at
        timestamptz created_at
        timestamptz updated_at
    }
    chunks {
        text doc_id PK_FK
        int seq PK
        text content
        vector embedding
    }
    doc_acl {
        text doc_id PK_FK
        bigint user_id PK_FK
    }
    qa_log {
        text answer_id PK
        bigint user_id
        text question
        text answer
        jsonb citations
        text model
        int ttft_ms
        int total_ms
        text citation_check
        timestamptz created_at
    }
    feedback {
        bigint id PK
        text answer_id FK
        bigint user_id
        text verdict
        text note
        timestamptz created_at
    }
    audit_log {
        bigint id PK
        text actor
        text action
        text target
        text result
        timestamptz ts
    }
```

> `audit_log` 刻意不与任何业务表建外键：审计要在对象删除后仍然可查，且 `actor` 存用户名而非 id，避免账号删除导致历史丢失。

### 3.2 关系一览

| 关系 | 基数 | 外键 | 删除行为 | 说明 |
| --- | --- | --- | --- | --- |
| `app_user` → `sess` | 1 : N | `sess.user_id` | `CASCADE` | 删账号即清会话；停用（`disabled_at`）时应用层主动删会话 |
| `doc` → `doc_acl` | 1 : N | `doc_acl.doc_id` | `CASCADE` | 删文档即清授权 |
| `app_user` → `doc_acl` | 1 : N | `doc_acl.user_id` | `CASCADE` | 删账号即清授权；停用账号前也会先删 `doc_acl` 行（`AccountService`） |
| `doc` → `chunks` | 1 : N | `chunks.doc_id` | `CASCADE` | 删文档即清块，避免孤儿向量 |
| `qa_log` → `feedback` | 1 : N | `feedback.answer_id` | `CASCADE` | 回答记录被清理时反馈一并删除 |
| `qa_log.user_id` | N : 1（逻辑） | 无物理外键 | — | 有意不建外键，便于问答日志独立保留 |
| `feedback.user_id` | N : 1（逻辑） | 无物理外键 | — | 同上 |
| `audit_log` | 独立 | 无 | — | 只追加，不建任何外键 |

### 3.3 可见性判定（最重要的一段关系）

资料的可见性**不是**单个字段决定的，而是三个维度同时成立：

```text
可见 ⇔ doc_acl 中存在 (doc_id, 当前 user_id)
     ∧ doc.status = 'ready'                       -- 入库完成才能被检索到
     ∧ ( 角色 ∈ {admin, internal}                  -- 内部角色：只看 ACL
          ∨ (doc.visibility = 'external' AND doc.published = TRUE) )  -- 客户：必须是对外且已发布
```

对应实现（`RetrievalService.retrieve` 与 `DocService.listVisible` 用同一套条件）：

```sql
SELECT c.doc_id, c.seq, c.content, c.embedding <=> CAST(? AS vector) AS distance
FROM ragkb.chunks c
JOIN ragkb.doc d      ON d.doc_id = c.doc_id
JOIN ragkb.doc_acl a  ON a.doc_id = c.doc_id AND a.user_id = ?
WHERE d.status = 'ready'
  AND ( (? IN ('admin','internal')) OR (d.visibility = 'external' AND d.published = TRUE) )
ORDER BY distance
LIMIT ?;
```

**权限写在 SQL 里，不做"取回后过滤"**：越权内容根本不会进入候选集，也不会进入模型上下文。检索返回空时上层直接拒答，不调用 LLM。

可见性矩阵：

| 角色 | `internal` 资料 | `external` 未发布 | `external` 已发布 |
| --- | --- | --- | --- |
| `admin` | 需在 ACL 中 | 需在 ACL 中 | 需在 ACL 中 |
| `internal` | 需在 ACL 中 | 需在 ACL 中 | 需在 ACL 中 |
| `customer` | 不可见（且不提示存在） | 不可见 | 需在 ACL 中 |

> 注意：`published` 与 `visibility` 只对 `customer` 起"再收紧"作用；内部角色的可见范围完全由 `doc_acl` 决定。上传者会在入库时自动写入一条 `doc_acl`（"上传者默认可读自己上传的资料"）。

---

## 4. 表与字段详解

### 4.1 `ragkb.app_user` —— 账号

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigserial` | PK | 账号 id，被 `sess` / `doc_acl` 引用 |
| `username` | `text` | NOT NULL, UNIQUE | 登录名；审计里用用户名而非 id |
| `pw_hash` | `text` | NOT NULL | BCrypt 哈希，不存明文 |
| `role` | `text` | NOT NULL, CHECK ∈ `admin/internal/customer` | 决定管理入口与"内部/外部"分支 |
| `failed_count` | `int` | NOT NULL DEFAULT 0 | 连续登录失败次数；成功后清零（注释原文） |
| `locked_until` | `timestamptz` | 可空 | 锁定截止时间；为空或已过期表示未锁定 |
| `disabled_at` | `timestamptz` | 可空（V6） | 非空表示已停用；停用时同时删除该账号所有会话 |
| `must_change_pw` | `boolean` | NOT NULL DEFAULT false（V7） | 首次登录必须改密；改密成功后置 false |
| `created_at` | `timestamptz` | NOT NULL DEFAULT now() | 创建时间 |

登录相关规则（应用层）：连续失败 5 次锁定 15 分钟；锁定与失败提示不区分"无此账号"与"密码错误"，避免账号枚举。

### 4.2 `ragkb.sess` —— 会话

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `token_hash` | `text` | PK，UNIQUE 索引 `sess_token_hash_uq` | SID token 的 SHA-256；明文只存在于浏览器 cookie（V6） |
| `user_id` | `bigint` | NOT NULL, FK → `app_user(id)` CASCADE | 所属账号 |
| `csrf` | `text` | NOT NULL | CSRF token，写操作必须带上 |
| `created_at` | `timestamptz` | NOT NULL DEFAULT now() | 会话创建时间，用于绝对上限（12 小时） |
| `last_seen` | `timestamptz` | NOT NULL DEFAULT now() | 最近活动时间，用于空闲超时（30 分钟） |

索引：`sess_token_hash_uq (token_hash)`、`sess_user_id_idx (user_id)`。

> V6 迁移把 `token` 列替换为 `token_hash`，并清空了全部旧会话（明文无法补哈希），升级后所有人需重新登录。

### 4.3 `ragkb.doc` —— 资料主表

| 字段 | 类型 | 约束 | 说明 | 引入版本 |
| --- | --- | --- | --- | --- |
| `doc_id` | `text` | PK | 文档 id（UUID），也是引用 `[docId#seq]` 的前半段 | V2 |
| `title` | `text` | NOT NULL | 标题（入库时取原始文件名） | V2 |
| `visibility` | `text` | NOT NULL, CHECK ∈ `internal/external` | 内容分级；`external` 才可能对客户可见 | V2 |
| `published` | `boolean` | NOT NULL DEFAULT false | 是否已对外发布；仅 `admin` 可改 | V2 |
| `content_hash` | `text` | 可空 | 内容 SHA-256，用于去重（空哈希不参与唯一性） | V3 |
| `status` | `text` | NOT NULL DEFAULT `pending`, CHECK ∈ `pending/processing/ready/failed` | 入库状态机 | V3 |
| `size_bytes` | `bigint` | 可空 | 文件字节数（上限 2MB 由应用校验） | V3 |
| `original_name` | `text` | 可空 | 原始文件名 | V3 |
| `storage_path` | `text` | 可空 | 本地落盘路径；孤儿清理任务据此判断文件是否仍被引用 | V3 |
| `failed_reason` | `text` | 可空 | 失败原因（如 `stale processing, attempts exhausted`） | V3 |
| `created_at` | `timestamptz` | NOT NULL DEFAULT now() | 接收时间，worker 按它取最早的 pending | V3 |
| `updated_at` | `timestamptz` | NOT NULL DEFAULT now() | 发布/下线时刷新 | V2 |
| `attempts` | `int` | NOT NULL DEFAULT 0 | 已尝试次数；达到上限（默认 3）进 `failed` 死信 | V4 |
| `processing_started_at` | `timestamptz` | 可空 | 开始处理时间；超过 10 分钟视为崩溃遗留，重置回 `pending` | V4 |

索引与约束：

| 名称 | 类型 | 定义 | 用途 |
| --- | --- | --- | --- |
| `doc_status_idx` | 普通索引 | `(status, created_at)` | worker 扫 pending、清理任务扫超时 |
| `doc_content_hash_vis_uniq` | 唯一索引（部分） | `(content_hash, visibility) WHERE content_hash IS NOT NULL` | 同内容同可见性只存一份 |

> 去重语义：同一份内容分别以 `internal` 与 `external` 上传会得到两篇文档（V4 修正）；重复上传返回已有 `docId` 并标记 `duplicate: true`，同时删除刚落盘的文件。

状态机：

```mermaid
stateDiagram-v2
    [*] --> pending: 上传成功（202）
    pending --> processing: worker 抢占
    processing --> ready: 切块 + 嵌入入库成功
    processing --> pending: 失败且 attempts < 3
    processing --> failed: 失败且 attempts 达上限（死信）
    processing --> pending: processing 超 10 分钟（崩溃恢复）
    processing --> failed: 超时且 attempts 达上限
    ready --> [*]: 管理员删除（级联清 chunks/doc_acl）
    failed --> pending: 运维重试（按需重置）
```

### 4.4 `ragkb.chunks` —— 切块与向量

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `doc_id` | `text` | PK 之一, FK → `doc(doc_id)` CASCADE | 所属文档 |
| `seq` | `int` | PK 之一 | 块序号（从 0 开始），引用 `[docId#seq]` 的后半段 |
| `content` | `text` | NOT NULL | 块文本；当前 500 字/块、重叠 50（`Chunking.SIZE/OVERLAP`） |
| `embedding` | `vector(1024)` | NOT NULL | 百炼 `text-embedding-v4` 向量，锁定 1024 维 |

- 主键 `(doc_id, seq)`：同一文档内序号唯一；
- **没有向量索引**：顺序扫描 + `<=>` 余弦距离排序，小语料足够；上万块后再评估 HNSW/IVFFlat；
- 删除文档时块级联删除，不会留下孤儿向量。

### 4.5 `ragkb.doc_acl` —— 按人授权

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `doc_id` | `text` | PK 之一, FK → `doc(doc_id)` CASCADE | 被授权的资料 |
| `user_id` | `bigint` | PK 之一, FK → `app_user(id)` CASCADE | 被授权的账号 |

- 复合主键 `(doc_id, user_id)` 天然防重复授权；
- **默认拒绝**：没有行就看不到，不存在"某角色自动全可见"的默认；
- 对客户按人授权，不做"按客户公司整体"授权（需求 3.3）；
- 删除资料或删除账号都会级联清理授权行；停用账号时应用层也会先删其授权行。

### 4.6 `ragkb.qa_log` —— 问答留痕

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `answer_id` | `text` | PK | 一次回答的 id（UUID），反馈通过它关联 |
| `user_id` | `bigint` | NOT NULL（无外键） | 提问账号 id |
| `question` | `text` | NOT NULL | 原始问题 |
| `answer` | `text` | 可空 | 最终答案；拒答时为空串 |
| `citations` | `jsonb` | 可空 | 引用数组，如 `["docId#seq"]` |
| `model` | `text` | 可空 | 实际使用的模型；拒答与不可用记 `none` |
| `ttft_ms` | `int` | 可空 | 首字耗时字段（**当前代码不写入**，首字以 `done.timings.firstTokenMs` 为准） |
| `total_ms` | `int` | 可空 | 整段耗时（毫秒），不等于首字 |
| `citation_check` | `text` | 可空 | `passed / retried / refused / unavailable`；**passed 不代表内容已验证** |
| `created_at` | `timestamptz` | NOT NULL DEFAULT now() | 写入时间 |

索引：`qa_log_user_idx (user_id, created_at DESC)`。

统计口径（与评测/试点一致）：

| 想算的量 | 用哪个字段 |
| --- | --- |
| correction 率 | `citation_check = 'retried'` ÷ 全部 |
| 拒答数 | `citation_check = 'refused'` |
| 基础设施失败 | `citation_check = 'unavailable'`（**不得**算作拒答） |
| 首字耗时 | 不要用 `total_ms`；用评测脚本采的 `done.timings` |

### 4.7 `ragkb.feedback` —— 回答反馈

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigserial` | PK | 自增 id |
| `answer_id` | `text` | NOT NULL, FK → `qa_log(answer_id)` CASCADE | 被反馈的回答 |
| `user_id` | `bigint` | NOT NULL（无外键） | 反馈者账号 id |
| `verdict` | `text` | NOT NULL, CHECK ∈ `useful / not_useful / wrong_citation` | 三档结论，对应页面"有用 / 没用 / 引用错误" |
| `note` | `text` | 可空 | 一句话说明 |
| `created_at` | `timestamptz` | NOT NULL DEFAULT now() | 提交时间 |

唯一约束 `UNIQUE (user_id, answer_id)`：同一人对同一条回答只记一次，重复提交走 `ON CONFLICT DO NOTHING`。

### 4.8 `ragkb.audit_log` —— 操作审计（只追加）

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigserial` | PK | 自增 id |
| `actor` | `text` | NOT NULL | 操作者用户名 |
| `action` | `text` | NOT NULL | 动作，如 `login`、`upload`、`delete`、`publish`、`acl.grant`、`query`、`refused`、`unavailable`、`feedback` |
| `target` | `text` | NOT NULL | 操作对象：docId、answerId 或问题文本 |
| `result` | `text` | NOT NULL | 结果，如 `ok`、`denied-role`、`refused:no_answer`、`correction -> still-offending` |
| `ts` | `timestamptz` | NOT NULL DEFAULT now() | 发生时间；保留期清理按它判断 |

保护机制（三层）：

1. **触发器**：`audit_no_update` 在任何 `UPDATE/DELETE` 前抛异常；仅当会话设置了本地 GUC `ragkb.audit_purge = 'on'` 时放行 DELETE；
2. **权限**：V6 把所有权转给 `ragkb_audit_owner`，应用账号只保留 `SELECT, INSERT`，撤销 `UPDATE/DELETE/TRUNCATE`；
3. **应用层**：`AuditService` 只提供 `append`（INSERT），没有修改/删除接口。

保留期清理：`SELECT ragkb.audit_purge(365)` 由 `AuditRetentionJob` 定时调用（默认每天 03:30，保留 365 天，`AUDIT_RETENTION_DAYS` 可调，小于 365 会被抬回 365 并告警）。

### 4.9 函数与角色

| 对象 | 类型 | 作用 |
| --- | --- | --- |
| `ragkb.audit_append_only()` | 触发器函数 | 拦截审计表 UPDATE/DELETE（V2 创建，V6 放宽为允许清理专用 DELETE） |
| `ragkb.audit_purge(retain_days int)` | `SECURITY DEFINER` 函数 | 以表 owner 身份按保留期删除，返回删除行数；`retain_days < 1` 抛错 |
| `ragkb_audit_owner` | `NOLOGIN` 角色 | 审计表与上述函数的所有者；迁移账号无 `CREATEROLE` 时跳过创建 |

### 4.10 `ragkb.flyway_schema_history`

Flyway 自动维护的历史表：`installed_rank`、`version`、`description`、`checksum`、`success`、`installed_on` 等。**不要手工改它**；升级排查时先看这张表和 `current version` 日志。

---

## 5. 常见操作与排错 SQL

### 5.1 结构与版本

```sql
-- 已执行到第几版
SELECT version, description, success, installed_on
FROM ragkb.flyway_schema_history ORDER BY installed_rank DESC LIMIT 5;

-- 全部表
SELECT tablename FROM pg_tables WHERE schemaname = 'ragkb' ORDER BY 1;

-- vector 扩展是否就绪
SELECT extversion FROM pg_extension WHERE extname = 'vector';
```

### 5.2 入库排查

```sql
-- 状态分布
SELECT status, count(*) FROM ragkb.doc GROUP BY status ORDER BY 2 DESC;

-- 卡住的 processing
SELECT doc_id, title, attempts, processing_started_at
FROM ragkb.doc WHERE status = 'processing'
ORDER BY processing_started_at NULLS FIRST;

-- 失败原因
SELECT doc_id, title, attempts, failed_reason
FROM ragkb.doc WHERE status = 'failed' ORDER BY created_at DESC LIMIT 20;

-- 规模
SELECT (SELECT count(*) FROM ragkb.doc WHERE status='ready') AS ready_docs,
       (SELECT count(*) FROM ragkb.chunks) AS chunks;
```

### 5.3 可见性排查

```sql
-- 某个账号能看到哪些资料（与检索同一套条件）
SELECT d.doc_id, d.title, d.visibility, d.published
FROM ragkb.doc d
JOIN ragkb.doc_acl a ON a.doc_id = d.doc_id AND a.user_id = (SELECT id FROM ragkb.app_user WHERE username = 'pilot_internal')
WHERE d.status = 'ready'
  AND ( ('internal' IN ('admin','internal')) OR (d.visibility = 'external' AND d.published) )
ORDER BY d.doc_id;

-- 某篇资料的授权名单
SELECT u.username, u.role FROM ragkb.doc_acl a
JOIN ragkb.app_user u ON u.id = a.user_id WHERE a.doc_id = '<docId>' ORDER BY 1;

-- 没有任何 ACL 的资料（对任何人都不可见，通常需要补授权）
SELECT d.doc_id, d.title FROM ragkb.doc d
LEFT JOIN ragkb.doc_acl a ON a.doc_id = d.doc_id
WHERE a.doc_id IS NULL;
```

### 5.4 问答与反馈

```sql
-- correction / 拒答 / 不可用比例
SELECT citation_check, count(*) AS n,
       round(100.0 * count(*) / sum(count(*)) OVER (), 1) AS pct
FROM ragkb.qa_log GROUP BY citation_check ORDER BY n DESC;

-- 反馈分布与覆盖率
SELECT verdict, count(*) FROM ragkb.feedback GROUP BY verdict;
SELECT (SELECT count(*) FROM ragkb.feedback) AS feedbacks,
       (SELECT count(DISTINCT answer_id) FROM ragkb.qa_log WHERE citation_check = 'passed') AS answered;

-- 审计近期动作
SELECT actor, action, target, result, ts FROM ragkb.audit_log
ORDER BY ts DESC LIMIT 30;
```

### 5.5 常见故障

| 现象 | 可能原因 | 处理 |
| --- | --- | --- |
| 启动报 `Migration checksum mismatch` | 改过已执行的 `V*.sql` | 不改历史文件，新增版本；本地可重建库 |
| 启动报 `relation "ragkb.xxx" does not exist` | 迁移未执行到（`SPRING_FLYWAY_ENABLED=false`） | 打开 Flyway 重启 |
| `audit_log is append-only (DELETE rejected)` | 绕过 `audit_purge` 直接删审计 | 用 `SELECT ragkb.audit_purge(n)` |
| `permission denied for schema ragkb`（清理函数） | `ragkb_audit_owner` 缺 schema USAGE | V6 已 `GRANT USAGE`；手工补授权 |
| 上传返回 `duplicate: true` | `(content_hash, visibility)` 已存在 | 正常行为；需要两份不同可见性就改可见性重传 |
| 客户账号资料列表为空 | 未发布任何 `external` 资料，或未授权 | 先发布再授权（预期隔离效果） |
| 日志 `stale processing, attempts exhausted` | 处理超时且重试用尽 | 修复原因后手动把 `status` 置回 `pending` |
| 全文检索报 `type "vector" does not exist` | 未装 pgvector | 使用 `pgvector/pgvector:pg16` 镜像或安装扩展 |

---

## 6. 变更与扩展的约定

1. **只增不改**：新增结构必须写 `V8__xxx.sql`，不得修改已有迁移；
2. **一个变更一套 DDL**：DDL 与 `openspec/changes/<name>` 一一对应，并在变更中写明回滚方式（通常是"保留列不回滚 + 应用层停止读写"）；
3. **权限优先写在 SQL 里**：检索与列表的可见性过滤必须在 SQL 中完成，禁止"取回后在 Java 里过滤"；
4. **破坏性变更需先备份**：如 V6 清空旧会话这类操作，必须在迁移注释中说明影响与处置；
5. **索引谨慎加**：2C2G 目标下，向量索引与额外 B-tree 都要有实测依据，避免盲目增加内存占用；
6. **敏感数据不入库**：口令只存 BCrypt 哈希，SID 只存 SHA-256，原始文件落盘路径只记路径不记内容；
7. **新增表/列必须同时写注释**：新迁移里 `CREATE TABLE` / `ALTER TABLE ADD COLUMN` 之后紧跟 `COMMENT ON`，写清含义、取值集合、谁写入、与谁关联；补历史的注释用单独的 `V<n>__table_comments.sql`，不改历史文件。

### 6.1 已知后续变更（尚未实施）

| 变更 | 预计涉及 | 说明 |
| --- | --- | --- |
| `ops-db-roles` | 角色与权限 | 应用账号改为非超级用户，迁移由独立角色执行，"审计只 INSERT"在权限层真正生效 |
| `retrieval-context` | `chunks` | 按章节切块、块级元数据（标题路径）、去重，可能新增列或新表 |
| `real-corpus-eval` | 无（仅数据） | 独立库跑评测，不新增 schema |
| 多模态 | 新表 | 音视频转写与时间戳引用需要独立表，见 README 第 11 节 |

---

## 7. 一页速查

| 想做的事 | 看哪张表 | 关键字段 |
| --- | --- | --- |
| 账号能不能用 | `app_user` | `disabled_at`、`locked_until`、`must_change_pw` |
| 登录态是否有效 | `sess` | `token_hash`、`last_seen`、`created_at` |
| 资料入库到哪一步 | `doc` | `status`、`attempts`、`processing_started_at`、`failed_reason` |
| 谁能看某篇资料 | `doc_acl` | `(doc_id, user_id)` |
| 某客户能否看到 | `doc` + `doc_acl` | `visibility='external'`、`published=true`、ACL 有行 |
| 回答内容与引用 | `qa_log` | `answer`、`citations`、`citation_check` |
| 用户满意度 | `feedback` | `verdict`、`note` |
| 谁做了什么 | `audit_log` | `actor`、`action`、`target`、`result` |
| 迁移到第几版 | `flyway_schema_history` | `version`、`success` |
