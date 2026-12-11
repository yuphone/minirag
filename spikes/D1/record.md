# D1 执行记录（2026-12-11）

- 结论：**D1a 通过（PG + 冒烟 + JDBC 实连 + Spring Boot 骨架）；D1b 通过（生成/嵌入/重排各 200）**
- 依据：`docs/spike-plan.md` §1、`docs/dev-environment.md` §3/§6

## 1. 环境实测

| 项 | 实测 | 是否符合口径 |
| --- | --- | --- |
| 操作系统 | macOS（darwin，x86_64） | — |
| JDK | 18.0.2.1（Oracle，2022-08-18） | 符合 |
| Maven | 3.10.0 | 已确认接受（口径下限 3.9.x，ADR v1.6） |
| Docker | 29.8.2 | 符合 |
| PostgreSQL | 16.16（容器 `pgvector/pgvector:pg16`，库/用户 `ragkb`） | 符合 |
| pgvector | 1.0.0 | 符合 |
| 端口 | 127.0.0.1:5432（IPv4 通；`::1:5432` 拒绝，故 JDBC 用 `127.0.0.1`） | 符合 |

关于 `java` 命令：工具受限 shell 会解析到 jenv shim 并报错；**用户终端正常，非机器缺陷**。脚本统一显式设 `JAVA_HOME=/Users/xuyupeng/Dev/Envs/java/jdk-18.0.2.1.jdk/Contents/Home`。

## 2. D1a-1：容器与冒烟（通过）

`.env` 初版为 `ragkb/ragkb@localhost:5432/ragkb`，与旧容器（库 `rag`、用户 `postgres`）三处不匹配，按 `.env` 重建容器（新卷 `pg-ragkb-data`）：

```
docker run -d --name pg-rag \
  -e POSTGRES_USER=ragkb -e POSTGRES_PASSWORD=ragkb -e POSTGRES_DB=ragkb \
  -p 127.0.0.1:5432:5432 -v pg-ragkb-data:/var/lib/postgresql/data \
  pgvector/pgvector:pg16
```

就绪判据用"能查通"（`select 1` 重试），3 秒就绪；`pg_isready` 在初始化期会误报（已写入 `dev-environment.md` §3.1）。

```
CREATE EXTENSION
ext=1.0.0
INSERT 0 2
dims=1024
top1=smoke-a dist=0.000000
top1=smoke-b dist=0.257577
DROP TABLE
```

## 3. D1a-2：JDBC 实连（通过）

不只验 psql，另建 `spikes/db-check/`（仅一个检查类，无业务逻辑）用 `DB_URL / DB_USER / DB_PASSWORD` 从应用侧连：

```
db=ragkb user=ragkb
server=PostgreSQL 16.16
vector=1.0.0
select1=ok
```

**`jdbc:postgresql://127.0.0.1:5432/ragkb` 可用**，无需追加 `sslmode`。换回 `localhost` 反而可能先撞 `::1` 失败。

## 4. D1a-3：Spring Boot 骨架（通过）

- 位置 `spikes/d1-skeleton/`；`spring-boot-starter-parent 3.3.5` + starter-web；`maven.compiler.release=18`
- 构建成功（约 17 秒，含首次依赖下载），jar 约 20 MB
- `GET /healthz` → `{"status":"UP","service":"spike-d1","ts":"...","java":"18.0.2.1"}`

JDK 18 + Boot 3.3.5 可编译可启动，**无需回退 21 LTS**。

## 5. D1b：百炼三项（通过）

| 探测 | 端点 | http | 耗时 | 实际 model | token |
| --- | --- | --- | --- | --- | --- |
| 生成（非流式） | 兼容 `/chat/completions` | 200 | 2.133 s | `qwen4-max` | in=27 / out=**64（触顶）** |
| 嵌入 | 兼容 `/embeddings` | 200 | 0.277 s | `text-embedding-v4` | prompt=10；2 条 × **1024 维** |
| 重排 | 原生 `/api/v1/services/rerank/...` | 200 | 0.236 s | 响应无 `model` 字段 | total=42 |

重排结果（query=「如何申请退款」，3 条候选取 top2）：`[(0, 0.1946), (2, 0.0076)]`——排序对，绝对值低，D3 不能用"分数 >0.5"之类直觉阈值。

### 5.1 思考模式的坑（本机实测）

`qwen4-max` 默认思考。`stream=true` 时第一个增量是 `reasoning_content`，不是答案；非流式 `max_tokens=64` 时 `out=64` 触顶，答案被截断在思考阶段。

首字实测（同一问题，各 3 次，流式）：

| `enable_thinking` | 首字（秒） | 总耗时（秒） | 首个增量类型 |
| --- | --- | --- | --- |
| `false` | 3.097 / 1.321 / 1.636 | 3.612 / 2.037 / 2.315 | `content` |
| `true` | 1.264 / 1.180 / 1.536 | 2.684 / 2.717 / 3.157 | `reasoning` |

读法：`thinking=true` 的"首字"更快，但那不是答案，用户看不到；按**答案首字**计，`false` 模式中位数约 **1.64 秒**。故 D4 必须统一口径为"答案首字"，并在调用里显式传 `enable_thinking` 与足够 `max_tokens`。该约束已写入 ADR §2.2 与 `dev-environment.md` §5。

## 6. 与计划的偏差

| 项 | 说明 |
| --- | --- |
| 主型号 | 计划先试 `qwen4-max`；初期 `.env` 曾设 `qwen-plus`，现已改回 `qwen4-max`，实测 200 |
| 数据库账号 | 由 `rag`/`postgres` 改为 `.env` 的 `ragkb`，重建容器、未沿用旧卷 |
| psql | 本机未装，全部用 `docker exec -i pg-rag psql -U ragkb -d ragkb`，另用 JDBC 类做应用侧验证 |

## 7. 遗留

| 项 | 状态 |
| --- | --- |
| `qwen4-max` 计费档位 | 待你从控制台确认（可用性已由 API 证明，锁定状态仍为 TBD） |
| 2C2G / 20 并发 / 5,000 份 | **未验证**（本机、单用户；未做压测） |
| 容器 `pg-rag` | 运行中（`127.0.0.1:5432`，卷 `pg-ragkb-data`），供 D2 使用；不用时 `docker stop pg-rag` |
| 旧卷 `pg-rag-data` | 已弃用，可 `docker volume rm pg-rag-data` |
