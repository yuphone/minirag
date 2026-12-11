# 开发环境与本地运行

- 状态：有效（v1）
- 日期：2026-12-11
- 上游：`docs/adr/0001-tencent-cloud-plus-bailian-api.md` v1.5
- 用途：本机开发与冒烟的唯一口径。生产环境与本文不同之处，以 ADR 为准。

## 1. 版本矩阵

| 组件 | 版本 | 说明 |
| --- | --- | --- |
| JDK | 18（非 LTS） | 若依赖不兼容，回退 21 LTS，见第 2 节 |
| 构建 | Maven 3.10.0（实测，已接受；口径下限 3.9.x） | 不用 Gradle |
| 框架 | Spring Boot 3.x + Spring AI | 版本以能编译通过为准，锁定后写入 pom |
| 数据库 | PostgreSQL 16 + pgvector | 单库；权限过滤走 SQL join |
| 模型 | 百炼 API | 生成 `qwen4-max`（ID 待控制台核对）、备用 `qwen-plus`、嵌入 `text-embedding-v4`（1024 维）、重排 `gte-rerank-v2` |
| 部署目标 | 腾讯云轻量 2C2G / 40G | 暂定，未购买；开发在本机 |
| 生产运行 | 原生 PG16 + jar + systemd + Nginx | **不用 Docker** |

## 2. JDK 18 的风险与回退条件

- JDK 18 **非 LTS**：2022 年 9 月发布，公开更新早已停止，无长期安全补丁；
- Spring Boot 3.x 官方要求 17+，18 可以跑，但部分三方库已按 21 编译（class 文件版本 65）；
- **回退条件（满足任一条即改 21 LTS）**：
  1. `mvn -q clean package` 因 class 文件版本报错；
  2. 启动时报 `UnsupportedClassVersionError`；
  3. Spring AI 或百炼 SDK 的依赖链要求 21+；
  4. 运行时出现仅与 JDK 18 相关的反射/模块错误且无法绕过。
- 回退动作：改 `pom.xml` 的 `maven.compiler.release` 与本地 JDK，在 ADR §10 记录一条变更，其余决定不动。

## 3. PostgreSQL 16 + pgvector

### 3.1 本机（二选一）

**为什么本机用 Docker、生产用原生**：本机用容器是为了"装一次、随手起停"，不污染开发机；生产用原生进程是为了省服务器资源——2C2G 上再套一层容器，等于把本就紧张的内存分一份给容器运行时，且多一层排障面。两边形态不同是有意的，不是遗漏。

**A. Docker（推荐，省事）**

```bash
docker run -d --name pg-rag \
  -e POSTGRES_PASSWORD=ragkb \
  -e POSTGRES_USER=ragkb \
  -e POSTGRES_DB=ragkb \
  -p 127.0.0.1:5432:5432 \
  -v pg-ragkb-data:/var/lib/postgresql/data \
  pgvector/pgvector:pg16

psql "postgresql://ragkb:ragkb@127.0.0.1:5432/ragkb" -c "select version();"
```

> **就绪判断的坑**：容器初始化期间会临时起一个只监听 socket 的实例，`pg_isready` 会提前返回"就绪"，随后真正重启，紧跟的 `psql` 可能报 `connection to server on socket ... failed`。不要用 `pg_isready` 当唯一判据，用"能查通"做判据：
>
> ```bash
> for i in $(seq 1 60); do
>   docker exec pg-rag psql -U ragkb -d ragkb -tAc 'select 1' >/dev/null 2>&1 && { echo "ready after ${i}s"; break; }
>   sleep 1
> done
> ```

**B. 原生安装（不允许 Docker 时）**

```bash
# macOS
brew install postgresql@16 pgvector
brew services start postgresql@16
createdb ragkb

# Ubuntu / Debian（需先加 PGDG 源，包名以发行版为准）
sudo apt install postgresql-16 postgresql-16-pgvector
sudo systemctl start postgresql
sudo -u ragkb -h 127.0.0.1 createdb ragkb   # 原生安装时按实际超级用户名替换kb
```

> 包名（`postgresql-16-pgvector`）随发行版变化，装不上时先 `apt-cache search pgvector` 确认，不要凭猜测重试。

### 3.2 生产（原生，不用 Docker）

- 只监听本机：`listen_addresses = '127.0.0.1'`；
- `shared_buffers = 128MB`（2C2G 机器上不能更大）；
- `max_connections = 20`（应用连接池上限设 10，留一半给运维）；
- 关闭不需要的扩展；`pg_stat_statements` 可开，便于定位慢查询；
- 备份：每日 `pg_dump` 到同区域对象存储，保留 7 天；备份文件不出境；
- 应用以 systemd 托管 jar，Nginx 只反代本机端口，TLS 终止在 Nginx。

### 3.3 索引策略（小语料阶段）

- 20–50 篇语料阶段**不建向量索引**，顺序扫描足够，避免在 2C2G 上把内存耗在索引构建；
- 索引类型（HNSW / IVFFlat）与参数留到升配后用实测决定，不在本阶段预设。

## 4. 明确不用

| 不用 | 原因 |
| --- | --- |
| MySQL 8 | 与 pgvector 单库事务冲突；权限过滤与向量检索要跨库 |
| Milvus | 需 etcd + MinIO，2C2G 跑不动；双存储带来权限字段与删除级联的一致性风险 |
| Elasticsearch | 起步机内存不足；仅保留为 v2 候选 |
| Docker（生产） | 按 ADR 定稿，生产用原生进程 + systemd |

## 5. 环境变量（.env）

```dotenv
BAILIAN_API_KEY=
BAILIAN_BASE_URL=
LLM_MODEL_ID=qwen4-max
EMBEDDING_MODEL_ID=text-embedding-v4
RERANK_MODEL_ID=gte-rerank-v2
DB_URL=jdbc:postgresql://127.0.0.1:5432/ragkb
DB_USER=ragkb
DB_PASSWORD=ragkb
```

- `.env` **不进 git**：加入 `.gitignore`，并在仓库放一份 `.env.example`（只留键名与示例值）；
- 生产用 systemd 的 `EnvironmentFile=` 读取，文件权限 `600`，属主为运行用户；
- `BAILIAN_BASE_URL` 必须是**境内**端点；本机调试也不要用境外地址；
- JDBC 里**写 `127.0.0.1`，不要写 `localhost`**：macOS 上 `localhost` 可能先解析到 `::1`，而容器只映射了 IPv4（实测 `::1:5432` 拒绝连接），可能先失败再回落；
- `LLM_MODEL_ID` 的控制台核对结果回填 ADR §2.2，回填前按 TBD 对待；
- `qwen4-max` **默认开启思考模式**：实测 `stream=true` 时首个增量是 `reasoning_content`，不是答案；生成调用必须显式设置 `enable_thinking`（首字验收按 `false`）与 `max_tokens`（过小会把答案截断在思考阶段）。

## 6. 本机冒烟（照抄可跑）

```bash
# 1) 连接（本机未装 psql 时用容器内的，见上一行 docker exec；装了 psql 才用下面这条）
# psql "postgresql://ragkb:ragkb@127.0.0.1:5432/ragkb"
docker exec -i pg-rag psql -U ragkb -d ragkb

# 2) 扩展
CREATE EXTENSION IF NOT EXISTS vector;

# 3) 最小表
CREATE TABLE IF NOT EXISTS chunks (
  id        bigserial PRIMARY KEY,
  doc_id    text NOT NULL,
  seq       int  NOT NULL,
  content   text NOT NULL,
  embedding vector(1024) NOT NULL
);

# 4) 两条假向量（用随机数生成，避免手写 1024 个数）
INSERT INTO chunks (doc_id, seq, content, embedding)
VALUES ('smoke-a', 0, '冒烟样本 A', ARRAY(SELECT random()::real FROM generate_series(1,1024))::vector),
       ('smoke-b', 0, '冒烟样本 B', ARRAY(SELECT random()::real FROM generate_series(1,1024))::vector);

# 5) 维度校验（应返回 1024）
SELECT vector_dims(embedding) FROM chunks LIMIT 1;

# 6) 余弦距离 top1（应返回 smoke-a 自己，距离≈0）
SELECT id, doc_id, left(content, 20) AS preview,
       embedding <=> (SELECT embedding FROM chunks WHERE doc_id = 'smoke-a') AS dist
FROM chunks
ORDER BY embedding <=> (SELECT embedding FROM chunks WHERE doc_id = 'smoke-a')
LIMIT 1;

# 7) 清理（冒烟表不留在开发库）
DROP TABLE chunks;
```

冒烟通过标准：第 5 步返回 `1024`；第 6 步 `dist` 接近 0（浮点误差量级）；无报错。

## 7. 检查清单

- [ ] `java -version` 显示 18（或已按第 2 节回退 21 并记录）
- [ ] `mvn -v` 显示 3.9.x
- [ ] `psql -c "select extversion from pg_extension where extname='vector'"` 有输出
- [ ] `.env` 已被 `.gitignore` 覆盖（`git check-ignore -v .env` 有输出）
- [ ] 冒烟第 5、6 步结果符合预期

## 8. 首个管理员与演示账号

仓库与文档都不放任何默认口令。库中没有任何 `admin` 时，应用启动会创建首个管理员：

- 提供 `RAGKB_INITIAL_ADMIN_PASSWORD`：用它创建（至少 10 位），不再打印口令；
- 未提供且 `RAGKB_BOOTSTRAP_ALLOW_RANDOM=true`：生成 24 字节随机口令，只写一次到标准输出（不经日志框架）；
- 生产必须设置 `RAGKB_BOOTSTRAP_ALLOW_RANDOM=false` 并提供环境变量口令，否则拒绝启动；
- 两种情况都带 `must_change_pw=true`，首次登录只能改密或登出，改密后旧会话全部失效。

用户名可用 `RAGKB_INITIAL_ADMIN_USERNAME` 覆盖（默认 `ops_admin`）。之后的开通/停用/删除/解锁都走 `POST /api/v1/admin/users` 等接口。

- 启动自检会拒绝 `admin_smoke/internal_smoke/customer_smoke` 以及使用已知默认口令的账号；
  `SMOKE_GUARD_ENABLED=false` 只应在测试环境使用；
- 本机冒烟账号用完即删；
- 生产应使用非超级用户的应用角色，并由独立角色执行迁移，"审计只能 INSERT"才真正生效。

## 9. 变更记录

| 版本 | 日期 | 变更 |
| --- | --- | --- |
| v1 | 2026-12-11 | 首版：版本矩阵、JDK 18 风险与回退条件、本机/生产 PG 方案、明确不用清单、环境变量、冒烟命令 |
