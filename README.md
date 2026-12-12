# RAG 团队知识库（ragkb）

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](./LICENSE)

面向团队内部与已签约客户的"带引用"知识问答系统：资料上传入库 → 语义检索 + 重排 → 流式生成回答 → 引用校验与拒答护栏 → 反馈与审计留痕。

当前阶段：**内部试点**。对外发布（B9）仍关闭，`customer-portal` 未建；2C2G / 20 并发 / 5,000 份规模**未验证**，仓库内一切性能与效果数字仅代表"单用户本机 + 合成语料"口径，不得对外宣称。

---

## 目录

1. [项目介绍](#1-项目介绍)
2. [本地运行环境](#2-本地运行环境)
3. [配置文件说明](#3-配置文件说明)
4. [前后端快速启动](#4-前后端快速启动)
5. [部署环境要求与极速部署](#5-部署环境要求与极速部署)
6. [项目架构](#6-项目架构)
7. [核心流程](#7-核心流程)
8. [评测：怎么跑、看什么指标](#8-评测怎么跑看什么指标)
9. [账号与用户故事](#9-账号与用户故事)
10. [升级路线一：PDF / Word / Excel / PPT 解析检索](#10-升级路线一pdf--word--excel--ppt-解析检索)
11. [升级路线二：音频 / 视频内容解析检索](#11-升级路线二音频--视频内容解析检索)
12. [项目树形图](#12-项目树形图)
13. [补充说明](#13-补充说明)

---

## 1. 项目介绍

### 1.1 解决什么问题

团队资料散落在聊天记录、共享盘与个人电脑里，同一个问题反复回答且口径不一；对外答复无法自证"依据哪份材料"。本项目把资料统一入库，用自然语言提问，得到**带可点击引用**的成文回答；没有依据时明确拒答，不编造。

 [开发理念介绍](./Project-Introduction.md)

### 1.2 已实现能力

| 能力 | 说明 |
| --- | --- |
| 资料入库 | UTF-8 `.txt` / `.md`，单文件 ≤ 2MB；上传即回执，异步切块（500 字 / 重叠 50）与嵌入，状态机 `pending → processing → ready / failed` |
| 权限可见 | 账号一律登录；角色 `admin / internal / customer`；资料 `visibility=internal/external` + `published` + 按人 ACL；检索前做 SQL 级过滤 |
| 问答 | 向量检索 top20 → 重排 top3 → SSE 流式生成；支持多轮对话与"思考模式"（思考内容独立事件、折叠展示） |
| 引用 | 每条结论带 `[docId#seq]`；`CitationGuard` 校验引用是否越界，越界带白名单重答一次 |
| 拒答护栏 | 三层：检索门（极低分早退）→ 结构化标记 `[[NO_ANSWER]]` → 生成后措辞兜底；基础设施失败单独记 `unavailable`，不混入拒答 |
| 流程/职责类增强 | 流程问题把同一文档 ±3 相邻块并入上下文，并按"办理阶段"排序确定性抽取；职责类问题（"哪个部门/由谁"）同样扩展相邻块 |
| 反馈 | 每条回答独立反馈：`useful / not_useful / wrong_citation`，可附一句话说明 |
| 管理 | 上传、发布/下线、按人授权（API + 页面）、账号开通/停用/解锁、审计查询 |
| 审计 | 登录、上传、发布、授权、问答、拒答、反馈等写 `audit_log`（仅追加）；问答明细写 `qa_log` |
| 评测 | `eval/run_eval.py`：独立库 + 真实 HTTP + SSE，输出 recall / MRR / 拒答 / TTFT 报告 |

### 1.3 明确不做（当前阶段）

- 不开放匿名访问、公开链接、免登录分享；
- 不开放对外入口（B9 关闭），不建客户账号，`external` 资料只入库不发布；
- 不支持 PDF / Office / 图片 / 音视频（见第 10、11 节的升级路线）；
- 不承诺 2C2G、20 并发、5,000 份规模下的表现。

---

## 2. 本地运行环境

### 2.1 版本矩阵

| 组件 | 版本 | 说明 |
| --- | --- | --- |
| JDK | 18（非 LTS） | 若依赖不兼容按 `docs/dev-environment.md` §2 回退 21 LTS |
| 构建 | Maven 3.9+（实测 3.10.0） | 不用 Gradle |
| 框架 | Spring Boot 3.3.5 | Web + JDBC + Thymeleaf，无 Spring AI 依赖 |
| 数据库 | PostgreSQL 16 + pgvector | 单库；向量列 `vector(1024)` |
| 模型服务 | 阿里云百炼（境内端点） | 生成 `qwen4-max`（备用 `qwen-plus`）、嵌入 `text-embedding-v4`、重排 `gte-rerank-v2` |
| 本机数据库 | Docker（推荐） | `pgvector/pgvector:pg16` |
| 生产数据库 | 原生 PostgreSQL 16 | 不用 Docker，systemd 托管 jar |
| Python | 3.9+ | 仅评测脚本使用，只依赖标准库 |

### 2.2 必需资源

- 一个百炼 API Key（`BAILIAN_API_KEY`）与境内 Base URL；
- 本机 5432 端口可用的 PostgreSQL 16 + pgvector；
- 本机 8080 端口空闲。

---

## 3. 配置文件说明

### 3.1 配置来源

- 代码默认值：`server/src/main/resources/application.yml`（全部敏感项为空，缺省不静默降级）；
- 本机/生产实际值：仓库根目录 `.env`（**不进 git**），通过 `set -a && source .env` 或 systemd `EnvironmentFile=` 注入。

### 3.2 `.env` 键位

| 键 | 示例 | 说明 |
| --- | --- | --- |
| `BAILIAN_API_KEY` | `sk-...` | 百炼 Key；缺失时生成/嵌入/重排相关接口直接 `503` |
| `BAILIAN_BASE_URL` | `https://dashscope.aliyuncs.com/compatible-mode/v1` | 必须是**境内**端点 |
| `LLM_MODEL_ID` | `qwen4-max` | 生成模型；切换型号视为变更，需重跑评测 |
| `EMBEDDING_MODEL_ID` | `text-embedding-v4` | 锁定 1024 维，换维度等于全量重算 |
| `RERANK_MODEL_ID` | `gte-rerank-v2` | 重排模型；失败自动降级为"向量序"，不无过滤 |
| `DB_URL` | `jdbc:postgresql://127.0.0.1:5432/ragkb` | 写 `127.0.0.1`，不要写 `localhost`（IPv6 解析坑） |
| `DB_USER` | `ragkb` | 生产应为非超级用户（待 `ops-db-roles` 落地） |
| `DB_PASSWORD` | `ragkb` | 生产放 `ragkb.env`，权限 `600` |

### 3.3 `application.yml` 中值得注意的开关

| 配置项 | 默认 | 说明 |
| --- | --- | --- |
| `server.port` | `8080` | `${SERVER_PORT}` 可覆盖 |
| `spring.datasource.hikari.maximum-pool-size` | `5` | 2C2G 上不宜大 |
| `spring.web.resources.cache.cachecontrol.no-store` | `true` | 避免浏览器拿旧 js/css |
| `ragkb.upload.max-bytes` | `2097152` | 单文件 2MB |
| `ragkb.storage.dir` | `./data/uploads` | 原始文件落盘目录 |
| `ragkb.worker.delay-ms` | `2000` | 入库轮询间隔 |
| `ragkb.worker.max-attempts` | `3` | 超过进 `failed`（死信） |
| `ragkb.worker.stale-minutes` | `10` | `processing` 超时视为崩溃遗留，重置回 `pending` |
| `ragkb.qa.min-rerank-score` | `0.10` | 只早退极低分；阈值实验值不得当对外口径 |
| `ragkb.eval.expose-candidates` | `false` | 仅评测开启，`done` 事件附带候选/重排文档 id |
| `ragkb.cookie.secure` | `false` | HTTPS 下必须 `true` |
| `ragkb.login.max-failures` / `lock-for` | `5` / `15m` | 连续失败锁定 |
| `ragkb.session.idle` / `absolute` | `30m` / `12h` | 空闲与绝对会话上限 |
| `ragkb.bootstrap.enabled` | `true` | 库中无 admin 时创建首个管理员 |
| `ragkb.smoke-guard.enabled` | `true` | 命中冒烟账号/默认口令拒绝启动 |

> 生产必须设置 `RAGKB_BOOTSTRAP_ALLOW_RANDOM=false` 并提供 `RAGKB_INITIAL_ADMIN_PASSWORD`，否则拒绝启动。

---

## 4. 前后端快速启动

> 本项目是**服务端渲染 + 原生 JS** 的一体化应用：Thymeleaf 模板与静态资源随 jar 一起打包，不需要单独启动前端工程、不需要 Node。

> **数据库详细说明**：库表结构、字段含义、SQL 迁移文件（V1–V8）的作用与关系，见 [SQL_description.md](./SQL_description.md)。



### 4.1 起数据库

```bash
docker run -d --name pg-rag \
  -e POSTGRES_PASSWORD=ragkb \
  -e POSTGRES_USER=ragkb \
  -e POSTGRES_DB=ragkb \
  -p 127.0.0.1:5432:5432 \
  -v pg-ragkb-data:/var/lib/postgresql/data \
  pgvector/pgvector:pg16

# 就绪判据用"能查通"，不要用 pg_isready
for i in $(seq 1 60); do
  docker exec pg-rag psql -U ragkb -d ragkb -tAc 'select 1' >/dev/null 2>&1 && { echo "ready"; break; }
  sleep 1
done
```

### 4.2 配置环境变量

```bash
cp .env.example .env    # 若无 .env.example，按第 3.2 节键位自建
# 填写 BAILIAN_API_KEY / BAILIAN_BASE_URL 等
```

### 4.3 构建与启动

```bash
cd server
mvn -B -q verify                     # 72 个测试，含真实 PG 的集成测试

# 关键：先停服务，再构建，再把产物复制成运行 jar
# 直接原地覆盖 target 里的 jar 会导致运行中的 JVM 抛 NoClassDefFoundError
cp target/ragkb-server-0.1.0-SNAPSHOT.jar target/ragkb-run.jar

cd .. && set -a && source .env && set +a
java -jar server/target/ragkb-run.jar
```

首次启动会自动执行 Flyway 迁移（`server/src/main/resources/db/migration`）并创建首个管理员（默认 `ops_admin`，口令按第 3.3 节规则生成或指定）。

### 4.4 打开页面

| 页面 | 路径 | 谁能看 |
| --- | --- | --- |
| 登录 | `/login` | 所有人（已登录自动跳转） |
| 对话工作台 | `/console` | 所有已登录角色 |
| 资料页 | `/documents` | 所有已登录角色（上传仅 admin/internal） |
| 发布/授权 | `/admin/docs` | 仅 `admin`，其他角色重定向回 `/console` |
| 改密 | `/password` | 首次登录强制 |

健康检查：`GET /healthz` 返回 `{"status":"UP",...}`（只表示进程能响应，不检查数据库与模型）。

### 4.5 快速自检

```bash
curl -s http://127.0.0.1:8080/healthz
# 浏览器登录后提问："你好，请假流程是什么？"
# 期望：流式出字、带 [docId#seq] 引用；点引用能打开原文片段
```

---

## 5. 部署环境要求与极速部署

### 5.1 目标环境

| 项 | 要求 | 状态 |
| --- | --- | --- |
| 服务器 | 腾讯云轻量 2C2G / 40G（境内） | **未购买、未验证**；对外发布前须升配复测 |
| 系统 | Linux（Ubuntu 22.04 或同等） | — |
| 数据库 | 原生 PostgreSQL 16 + pgvector，仅监听 `127.0.0.1` | 与生产同款 |
| 运行时 | JDK 18（或按 ADR 回退 21 LTS） | — |
| 反向代理 | Nginx，TLS 终止在 Nginx | TLS 尚未落地 |
| 进程管理 | systemd | 不用 Docker |
| 备份 | 每日 `pg_dump` 到同区域对象存储，保留 7 天，不出境 | 恢复演练**未做** |

### 5.2 极速部署步骤

```bash
# 1) 服务器准备（示例路径 /opt/ragkb）
sudo mkdir -p /opt/ragkb/{app,data/uploads}
sudo useradd -r -s /usr/sbin/nologin ragkb
sudo chown -R ragkb:ragkb /opt/ragkb

# 2) 本机构建并上传（构建产物与运行 jar 分离，避免覆盖正在运行的 jar）
cd server && mvn -B -q verify
scp target/ragkb-server-0.1.0-SNAPSHOT.jar root@<server>:/opt/ragkb/app/ragkb.jar

# 3) 环境变量（权限 600，属主 ragkb）
sudo tee /opt/ragkb/ragkb.env >/dev/null <<'EOF'
BAILIAN_API_KEY=sk-xxx
BAILIAN_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
LLM_MODEL_ID=qwen4-max
EMBEDDING_MODEL_ID=text-embedding-v4
RERANK_MODEL_ID=gte-rerank-v2
DB_URL=jdbc:postgresql://127.0.0.1:5432/ragkb
DB_USER=ragkb
DB_PASSWORD=***
COOKIE_SECURE=true
RAGKB_BOOTSTRAP_ALLOW_RANDOM=false
RAGKB_INITIAL_ADMIN_PASSWORD=***
EOF
sudo chmod 600 /opt/ragkb/ragkb.env
```

systemd 单元（`/etc/systemd/system/ragkb.service`）：

```ini
[Unit]
Description=ragkb server
After=network.target postgresql.service

[Service]
User=ragkb
WorkingDirectory=/opt/ragkb
EnvironmentFile=/opt/ragkb/ragkb.env
ExecStart=/usr/bin/java -Xms256m -Xmx768m -jar /opt/ragkb/app/ragkb.jar
Restart=on-failure
RestartSec=5
SuccessExitStatus=143

[Install]
WantedBy=multi-user.target
```

Nginx 反代（SSE 必须关缓冲，否则首字被攒住）：

```nginx
server {
    listen 443 ssl http2;
    server_name kb.example.com;

    ssl_certificate     /etc/nginx/certs/kb.crt;
    ssl_certificate_key /etc/nginx/certs/kb.key;

    location / {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_buffering off;          # SSE 流式
        proxy_read_timeout 300s;
    }
}
```

```bash
sudo systemctl daemon-reload && sudo systemctl enable --now ragkb
curl -s https://kb.example.com/healthz
```

### 5.3 上线前检查（当前**未满足**，B9 因此关闭）

- [ ] 真实语料 recall@3 ≥ 0.7（`real-corpus-eval` 待开）
- [ ] 2C2G / 20 并发 / 5,000 份规模复测
- [ ] TLS/HTTPS 落地，`COOKIE_SECURE=true`
- [ ] DB + 文件备份与**恢复演练**（不是只配备份）
- [ ] 应用账号非超级用户、审计表只允许 INSERT（`ops-db-roles`）
- [ ] 20 例越权对抗 + auth/audit 六项演示
- [ ] `refusal-hardening`（"无法确认"类漏拒已记录，未修）
- [ ] oncall 首轮演练 ≤ 5 分钟（`docs/oncall.md` 演练记录仍为"待填"）
- [ ] `customer-portal` 对外入口

---

## 6. 项目架构

```mermaid
flowchart LR
    U[浏览器<br/>Thymeleaf + 原生 JS] -->|HTTPS| N[Nginx<br/>TLS 终止 / 反代]
    N -->|127.0.0.1:8080| A[Spring Boot 单体<br/>ragkb-server]

    subgraph A[Spring Boot 应用]
        AU[auth<br/>登录/会话/角色/ACL/审计]
        IN[ingest<br/>上传/切块/嵌入/worker]
        QA[qa<br/>检索/重排/生成/引用/拒答]
        WEB[web<br/>页面路由/CSP]
    end

    A -->|JDBC| P[(PostgreSQL 16 + pgvector<br/>doc / chunks / doc_acl / qa_log / audit_log)]
    IN -->|嵌入| E[百炼 text-embedding-v4]
    QA -->|重排| R[百炼 gte-rerank-v2]
    QA -->|生成| L[百炼 qwen4-max / qwen-plus]
    A -->|原始文件| F[(本地存储<br/>data/uploads)]
```

### 6.1 分层与关键组件

| 层 | 组件 | 职责 |
| --- | --- | --- |
| 入口 | `web/PageController`、`web/CspFilter` | 页面路由、会话解析、CSP |
| 认证 | `auth/AuthService`、`SessionService`、`SessionInterceptor`、`LoginRateLimiter` | 登录、SID 会话、CSRF、锁定与限流 |
| 权限 | `DocService`、`DocController`、`doc_acl` | 可见范围：角色 + 分级 + 按人授权 + 发布态 |
| 入库 | `IngestionService`、`IngestionWorker`、`Chunking`、`StorageService` | 回执、落盘、500/50 切块、嵌入、状态机 |
| 检索 | `RetrievalService` | ACL 过滤 + 向量 top20 + 相邻块查询 |
| 生成 | `QaService`、`DashScopeLlmClient`、`DashScopeRerankClient` | 重排、SSE、思考模式、熔断与超时 |
| 护栏 | `CitationGuard` | 引用抽取、白名单校验、越界重答 |
| 记录 | `qa_log`、`audit_log`、`feedback` | 问答明细、操作审计（仅追加）、反馈 |
| 评测 | `eval/*.py` | 独立库、真实 HTTP、指标报告 |

### 6.2 数据模型（核心表）

| 表 | 关键列 | 说明 |
| --- | --- | --- |
| `app_user` | `username, role, must_change_pw` | `role ∈ {admin, internal, customer}` |
| `doc` | `doc_id, title, visibility, published, status, content_hash` | 文档与入库状态；`content_hash` 做重复校验 |
| `chunks` | `doc_id, seq, content, embedding vector(1024)` | 切块与向量 |
| `doc_acl` | `doc_id, user_id` | 按人授权 |
| `sess` | 会话行 | 空闲/绝对超时 |
| `qa_log` | `question, answer, citations, citation_check, total_ms` | 问答审计与评测数据源 |
| `audit_log` | `actor, action, target, result` | 仅追加，保留 ≥ 12 个月 |
| `feedback` | `answer_id, verdict` | `useful / not_useful / wrong_citation` |

---

## 7. 核心流程

### 7.1 资料入库

```mermaid
sequenceDiagram
    participant U as 用户
    participant S as IngestionService
    participant W as IngestionWorker
    participant DB as PostgreSQL
    participant E as 百炼 Embedding

    U->>S: POST /api/v1/documents (multipart, ≤2MB)
    S->>S: 校验格式/大小，落盘 data/uploads
    S->>DB: INSERT doc(status=pending)
    S-->>U: 202 已收下（含 docId）
    W->>DB: 取 pending（每 2s）
    W->>W: 读取文本 → 500/50 切块
    W->>E: 批量嵌入（1024 维）
    E-->>W: 向量
    W->>DB: 写入 chunks，doc.status=ready
    Note over W,DB: 失败重试 3 次后 failed（死信）；<br/>processing 超 10 分钟视为崩溃遗留，重置回 pending
```

### 7.2 问答（先发后校）

```mermaid
sequenceDiagram
    participant U as 浏览器
    participant Q as QaService
    participant DB as PostgreSQL
    participant R as 重排
    participant L as 生成模型

    U->>Q: POST /api/v1/ask/stream（question, thinking）
    Q->>DB: 检索 top20（会话鉴权 + ACL/发布态过滤）
    alt 无可见结果
        Q-->>U: refusal(no_answer)，不调模型
    else 有结果
        Q->>R: 重排 top3（失败则降级为向量序）
        opt 流程/职责类问题
            Q->>DB: 取 top1 文档 ±3 相邻块并入上下文
        end
        Q->>L: 流式生成（可选 enable_thinking）
        L-->>U: thinking / token 事件
        Q->>Q: CitationGuard 校验引用
        alt 越界
            Q->>L: 带白名单重答一次
            Q-->>U: correction（完整替换答案）
        end
        alt 模型拒答且是流程问题
            Q->>Q: 确定性流程抽取（按办理阶段排序）
            Q-->>U: correction(process_extract)
        end
        Q-->>U: citations + done（含三段耗时）
    end
```

### 7.3 拒答与降级口径

| 情况 | 事件 | 计入 |
| --- | --- | --- |
| 检索为空 / 极低分 / 模型 `[[NO_ANSWER]]` / 措辞拒答 | `refusal` | 拒答 |
| 嵌入、生成、流中断等基础设施失败 | `unavailable`（可带 `partial`） | 单独统计，不计入拒答与 TTFT |
| 引用越界、已重答 | `correction` + `done.citationCheck=retried` | correction 率 |

> `citationCheck=passed` 只代表引用 id 合法，**不代表引用内容支持结论**；后者靠抽检或未来的蕴含判定。

### 7.4 发布与授权（管理员）

1. 上传资料（页面 `/documents` 或 `eval/upload_corpus.py` 批量）；
2. 在 `/admin/docs` 或 API `POST /api/v1/documents/{docId}/acl/grant` 授权给具体账号；
3. `external` 资料还需 `POST /api/v1/documents/{docId}/publish {"published":true}` 才对客户可见；
4. 下线/取消授权即时生效，后续回答不再引用；
5. 全流程写审计：谁、何时、对什么对象、结果如何。

---

## 8. 评测：怎么跑、看什么指标

### 8.1 评测集与独立库

- 合成题集：`eval/questions.json`（50 题）；holdout：`eval/holdout.json`（43 题）；
- 语料：`eval/corpus.json`（合成语料，仅用于建基线与回归）；
- 评测必须用**独立库** `ragkb_eval`，不碰开发库；跑完即删。

### 8.2 运行步骤

```bash
# 1) 独立库
docker exec pg-rag psql -U ragkb -d postgres -c "CREATE DATABASE ragkb_eval;"

# 2) 起服务：指向评测库 + 打开候选回传
DB_URL=jdbc:postgresql://127.0.0.1:5432/ragkb_eval \
RAGKB_BOOTSTRAP_ALLOW_RANDOM=false RAGKB_INITIAL_ADMIN_PASSWORD='<临时强口令>' \
EVAL_EXPOSE_CANDIDATES=true java -jar server/target/ragkb-run.jar

# 3) 播种 + 跑全量（默认写 docs/eval/<日期>.md）
EVAL_ADMIN_PASSWORD='<同上>' python3 eval/run_eval.py --seed --out docs/eval/$(date +%F).md

# 4) 多轮聚合（对三次运行取中位数）
python3 eval/run_eval.py --runs docs/eval/run1.raw.json docs/eval/run2.raw.json docs/eval/run3.raw.json

# 5) 清理独立库
docker exec pg-rag psql -U ragkb -d postgres -c "DROP DATABASE IF EXISTS ragkb_eval WITH (FORCE);"
```

常用参数：`--limit N`（冒烟）、`--questions <file>`（换题集）、`--report-only`（只重算报告）、`--base-url`。

### 8.3 指标定义与阈值

| 指标 | 定义 | 阈值 |
| --- | --- | --- |
| availability | 可用请求 ÷ 全部请求（`unavailable` 单列，不算拒答） | — |
| recall@20 / recall@3 | 可答题的 gold 文档是否在候选 / 重排 top3 中 | recall@3 ≥ 0.70（B9 前） |
| MRR@3 | 首个相关结果的名次倒数均值 | 参考 |
| 拒答正确率 | no_answer 题中正确拒答的比例 | 全部 |
| 可答题误拒 | 可答题被拒答的条数 | 0 |
| correction 率 | `citation_check=retried` ÷ 全部回答 | ≤ 5%（阈值未最终拍板） |
| user TTFT | `retrievalMs + rerankMs + firstTokenMs`，P50/P95 | P95 ≤ 3000ms |
| 分段耗时 | 检索 / 重排 / LLM 首字分别统计 | 参考 |

> TTFT 不用 `qa_log.total_ms` 代替（那是整段耗时）；`unavailable` 不计入 TTFT。

### 8.4 最近一次结果（2026-12-11，**单用户本机 + 合成语料**）

| 项 | 值 | 口径 |
| --- | --- | --- |
| 50 题 × 3 轮 | availability 100%（50/50 ×3） | 合成集，三次中位数 |
| no_answer | 5/5 ×3 全部拒答；误拒 0 | 同上 |
| user TTFT | P50 1403ms / P95 2418ms | 三次中位数，阈值 3000ms |
| holdout 43 题 | recall@3 1.000、MRR@3 1.000、AUC 1.000 | 合成语料，**不得外推** |
| holdout 拒答 | 14/15（`hn08` 漏拒，已记入 `refusal-hardening`） | 同上 |
| holdout correction | 0 | 只说明无越界引用 |

报告原文：`docs/eval/2026-12-11-0.10.md`、`docs/eval/2026-12-11-holdout.md`。

**必须同时说明**：以上全部是"单用户、本机、合成语料"的数字；真实语料的 recall 尚未测（`real-corpus-eval` 待开），2C2G / 20 并发 / 5,000 份均未验证。

### 8.5 真实语料批量入库

```bash
PILOT_ADMIN_PASSWORD='...' python3 eval/upload_corpus.py \
  --dir data/real-corpus --match 人力资源部 --grant pilot_admin,pilot_internal
```

脚本流程：上传 → 轮询 `ready` → 按人授权 → 写本地 `manifest.csv`（`data/` 已被 git 忽略）。当前开发库：**402 篇 ready（400 份真实语料 + 2 篇早期验证样本）、2524 块**。

---

## 9. 账号与用户故事

### 9.1 测试账号（仅本机开发库）

| 账号 | 角色 | 口令 | 用途 |
| --- | --- | --- | --- |
| `pilot_admin` | admin | `Pilot2026!ragkb` | 上传、发布/下线、授权、账号管理 |
| `pilot_internal` | internal | `Pilot2026!ragkb` | 内部成员：查资料、提问、反馈 |
| `pilot_customer` | customer | `Pilot2026!ragkb` | 客户视角：只看已授权且已发布的资料 |

> 这三个账号只存在于本机开发库，**不得用于生产**；生产首个管理员由启动引导创建并强制改密。上线前请删除或停用这些账号。

### 9.2 管理员故事（pilot_admin）

1. 打开 `/login` 登录，落地 `/console`；
2. 进 `/admin/docs`，上传一份新制度（或批量跑 `upload_corpus.py`）；
3. 在"授权"里填 `pilot_internal`，确认该成员可见；
4. 把一份对外手册设为 `external` 并"发布"，用于验证发布/下线；
5. 到 `/documents` 抽查标题与 docId 筛选；
6. 出现问题时可下线单篇，审计日志可追到操作人与时间。

### 9.3 内部成员故事（pilot_internal）

1. 登录后进 `/documents`，确认能看到 402 篇资料（说明 ACL 生效）；
2. 进 `/console` 提问，例如"你好，请假流程是什么？"；
3. 回答流式输出，结论后带 `[docId#seq]`，点引用打开原文片段；
4. 打开"思考模式"可看到推理过程（折叠区，不计入首字）；
5. 对每条回答点"有用 / 没用 / 引用错误"，可附一句话；
6. 继续追问（多轮上下文），或换一个职责类问题："行政类物资与服务的招采、合同与供应商商务管理由哪个部门负责？"（正确答案：采购部）。

### 9.4 客户故事（pilot_customer）

1. 登录后进 `/documents`：只能看到"已授权 + 已发布"的资料；当前未发布任何 `external` 资料，因此列表为 0，这是**预期**的隔离效果；
2. `/console` 可提问，但看不到任何管理入口，也不能上传；
3. 回答引用只可能指向已发布内容；
4. 对外入口（`customer-portal`）尚未建设，B9 关闭，因此当前不对外承诺客户可用。

---

## 10. 升级路线一：PDF / Word / Excel / PPT 解析检索

### 10.1 总体思路

把"解析"从入库主链路里拆出来，做成**可插拔的解析层 + 异步任务**，检索侧仍沿用"章节感知切块 + 嵌入 + 重排"，不推翻现有架构。

```mermaid
flowchart LR
    U[上传] --> D{格式识别}
    D -->|txt/md| T[文本直读]
    D -->|pdf| P1[PDFBox 抽文本]
    D -->|扫描版 pdf| O[OCR 服务]
    D -->|docx/pptx|x1[POI 抽段落/幻灯片]
    D -->|xlsx| x2[POI 按 sheet 抽表格]
    T --> N[规范化文本 + 结构树]
    P1 --> N
    O --> N
    x1 --> N
    x2 --> N
    N --> C[章节感知切块<br/>标题路径 + 表格整块 + 图片说明]
    C --> E[嵌入入库]
```

### 10.2 分格式方案

| 格式 | 解析组件 | 关键点 | 风险 |
| --- | --- | --- | --- |
| PDF（文本型） | Apache PDFBox 3.x，或 Apache Tika 统一探测 | 先抽文本层；按页保留页码，便于引用定位 | 双栏/表格阅读顺序错乱 |
| PDF（扫描/图片型） | PDFBox 渲染页图 + OCR（PaddleOCR 自建或云 OCR） | 只在文本层为空时触发 OCR，避免全量成本 | 识别错字、版式丢失；2C2G 跑不动 OCR |
| DOCX | Apache POI `XWPF` | 段落样式映射标题层级；表格按行转结构化块 | 复杂域代码、嵌入对象 |
| XLSX | Apache POI `XSSF` / `openpyxl` | 每个 sheet 一个块，表头 + 行转 Markdown 表；保留单元格坐标 | 超大表、合并单元格 |
| PPTX | Apache POI `XSLF` | 每页取标题 + 正文 + 备注；图片可选 OCR | 图形化信息（流程图）无法直接转文字 |

### 10.3 切块策略升级

当前固定 500/50 字符切块会切断句子与流程段（已在职责类问题中观察到主语被截断）。升级为**章节感知切块**：

- 解析阶段重建标题路径（如 `第三章 > 第五条 > 流程环节3`），切块时把路径作为前缀注入块文本；
- 表格整块不拆，超长表按行窗口拆并在每块重复表头；
- 相邻块保留重叠窗口（建议 80–120 字），减少边界截断；
- 图片/图表生成说明文字后单独成块，引用指向页码或幻灯片号。

### 10.4 资源与工作量（估算，未验证）

| 项 | 估算 | 说明 |
| --- | --- | --- |
| 应用规格 | 4C8G 起 | 解析与 API 分离；2C2G 只够纯文本 |
| 解析 worker | 独立进程/线程池，2–4 并发 | 大 PDF 单份解析可达数十秒 |
| OCR | 云 OCR（按页计费）或 1×GPU（T4 16G） | 扫描件占比决定是否自建 |
| 对象存储 | 腾讯云 COS 或 MinIO | 原始文件与解析中间产物 |
| 队列 | DB outbox 起步，量大再上 Redis/RabbitMQ | 避免引入额外中间件 |
| 开发量 | 解析层 2–3 周；切块升级 + 回归 1–2 周 | 含 50 份真实文件的黄金集验收 |

验收口径：解析成功率 ≥ 95%（50 份样本）、表格/流程类问题的 recall@3 不低于纯文本基线、引用能定位到页码/幻灯片。

---

## 11. 升级路线二：音频 / 视频内容解析检索

### 11.1 总体思路

音视频本质是"先转写成带时间戳的文本"，再走统一的知识库链路；引用定位从"页码"变成"时间区间"，前端播放器可跳转到对应秒。

```mermaid
flowchart LR
    A[音视频文件] --> B[ffmpeg 解封装<br/>抽取 16k 单声道音频]
    B --> C[VAD 切段]
    C --> D[ASR 转写<br/>词级时间戳]
    D --> E[说话人分离<br/>可选]
    E --> F[文本清洗/标点/热词校正]
    A --> G[视频抽关键帧]
    G --> H[关键帧 OCR<br/>PPT/字幕画面]
    F --> I[章节/主题切块]
    H --> I
    I --> J[嵌入入库<br/>块元数据含 start/end]
    J --> K[检索问答]
    K --> L[引用 = 文件 + 时间区间<br/>播放器跳转]
```

### 11.2 关键组件

| 环节 | 选项 | 说明 |
| --- | --- | --- |
| 音频抽取 | `ffmpeg -vn -ac 1 -ar 16000` | 统一采样率，降低 ASR 成本 |
| ASR | 自建 FunASR / Paraformer，或百炼语音识别 API | 自建可控成本但需 GPU；API 省运维但按分钟计费 |
| 说话人分离 | pyannote.audio（可选） | 会议场景区分"谁说的"，用于按人检索 |
| 视频画面 | ffmpeg 抽帧（按镜头/固定间隔）+ OCR | 会议录屏/培训视频中的 PPT 页是重要信息源 |
| 切块 | 按语义段落 + 时间窗（如 60–120 秒） | 块文本注入"说话人 + 时间区间 + 所属章节" |
| 引用 | `[mediaId#seq]` + `startMs-endMs` | 前端播放器定位；需新增媒体播放页 |

### 11.3 资源与工作量（估算，未验证）

| 项 | 估算 | 说明 |
| --- | --- | --- |
| GPU | 1×T4 16G（自建 ASR）或纯 API | 1 小时音频约需数分钟转写（视模型与并发） |
| 存储 | 原始媒体 + 转写文本分离 | 媒体放 COS，文本与向量入库 |
| 带宽/时长 | 长音频按队列分片（≤10 分钟/片） | 避免单任务占用 worker |
| 开发量 | 转写管道 2–3 周；播放器引用 1–2 周 | 含 20 份样本的 WER 与检索验收 |

验收口径：转写字错率（CER）在业务热词校正后 ≤ 10%、检索命中能定位到正确时间区间（±5 秒）、1 小时视频端到端处理时长可接受。

> 音视频方案涉及隐私与合规（录音需授权、数据驻留境内），落地前需补数据分级与留存策略。

---

## 12. 项目树形图

```text
codebuddyRGA/
├── README.md                     # 本文件
├── .env                          # 本机配置（不进 git）
├── .gitignore                    # 忽略 .env / target / data / eval 凭据
├── .github/workflows/ci.yml      # CI：openspec 校验 + HTTP 冒烟 + mvn verify
│
├── api/
│   └── openapi.yaml              # 已冻结的 HTTP 契约（登录/文档/问答/引用/反馈/健康）
│
├── server/                       # 生产代码（Spring Boot 单体）
│   ├── pom.xml                   # 依赖与构建（JDK 18，Spring Boot 3.3.5）
│   └── src/
│       ├── main/java/com/ragkb/
│       │   ├── ServerApplication.java
│       │   ├── api/HealthController.java          # GET /healthz
│       │   ├── auth/                              # 登录、会话、角色、ACL、审计、账号管理
│       │   │   ├── AuthController / AuthService / SessionService / SessionInterceptor
│       │   │   ├── AccountService / AdminUserController / PasswordController
│       │   │   ├── DocController / DocService     # 资料列表、上传、发布、授权
│       │   │   ├── AuditService / AuditRetentionJob
│       │   │   ├── InitialAdminBootstrap / SmokeAccountGuard / LoginRateLimiter
│       │   ├── ingest/                            # 上传、解析、切块、嵌入、worker
│       │   │   ├── IngestionService / IngestionWorker / Chunking
│       │   │   ├── StorageService / EmbeddingClient / DashScopeEmbeddingClient
│       │   │   ├── OrphanCleanupJob
│       │   ├── qa/                                # 检索、重排、生成、引用、拒答
│       │   │   ├── QaController / QaService / RetrievalService / Chunk
│       │   │   ├── LlmClient / DashScopeLlmClient / RerankClient / DashScopeRerankClient
│       │   │   ├── CitationGuard / CitationController / EventSink / SseEventSink
│       │   └── web/                               # 页面路由与 CSP
│       │       ├── PageController / CspFilter
│       ├── main/resources/
│       │   ├── application.yml                    # 全部配置项与默认值
│       │   ├── db/migration/V1..V7__*.sql         # Flyway 迁移（基线/认证/入库/问答/加固）
│       │   ├── static/app.css                     # 工作台样式
│       │   ├── static/console.js                  # 对话页逻辑（SSE、思考、反馈）
│       │   └── templates/                         # login / console / documents / admin-docs / password
│       └── test/java/com/ragkb/                   # 72 个测试（认证/入库/问答/页面/HTTP 冒烟）
│
├── eval/                         # 评测与批量语料工具（只依赖标准库）
│   ├── run_eval.py               # 播种/跑题/聚合报告（--seed/--limit/--runs/--report-only）
│   ├── upload_corpus.py          # 批量上传→等 ready→授权→写 manifest
│   ├── questions.json            # 50 题合成集
│   ├── holdout.json              # 43 题 holdout
│   └── corpus.json               # 合成语料
│
├── docs/                         # 需求、设计、评测、试点、合规、值班
│   ├── requirements.md           # 需求与约束（单一事实源）
│   ├── dev-environment.md        # 本机开发口径（版本矩阵/冒烟）
│   ├── adr/                      # 架构决策（云与模型、前端选型）
│   ├── design/                   # 设计结论与压测设计
│   ├── eval/                     # 评测报告与原始数据
│   ├── pilot/                    # 内部试点计划与 50 题真实问题库
│   ├── compliance/               # 模型子处理者确认记录
│   ├── evidence/                 # 冒烟证据
│   └── oncall.md                 # 安全事件联系人与时限
│
├── openspec/                     # 规格/变更管理
│   ├── specs/                    # 系统必须做什么（不含实现）
│   ├── changes/                  # 进行中的变更
│   └── project.md                # 项目约定与生产序列
│
├── spikes/                       # 早期技术验证（不合并 main）
└── data/                         # 真实语料与上传文件（不进 git）
```

---

## 13. 补充说明

### 13.1 测试与 CI

```bash
cd server
mvn -B -q verify                            # 72 个测试，使用真实 PostgreSQL
mvn -B -q -Dtest=HttpSmokeTest test         # HTTP 冒烟：登录 + CSRF + SSE，假模型
openspec validate --all --strict            # 规格与变更严格校验
```

CI（`.github/workflows/ci.yml`）三件事：`openspec validate` → HTTP 冒烟 → `mvn verify`；测试连真实 `pgvector/pgvector:pg16`，不用 H2。

### 13.2 常见问题

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| 页面一直转圈 | 构建覆盖了正在运行的 jar，JVM 缺类 | 停服务 → `mvn package` → 复制成 `ragkb-run.jar` → 从副本启动 |
| `embedding_unavailable` / 问答秒失败 | 进程没带 `.env`（缺 Key/URL），或网络不可达 | `set -a && source .env && set +a` 后重启；确认境内端点 |
| `Port 8080 was already in use` | 已有实例在跑 | `lsof -iTCP:8080 -sTCP:LISTEN` 找到并停掉 |
| `NoClassDefFoundError: ch/qos/logback/...` | 运行中 jar 被原地覆盖 | 按上一条"副本启动"流程重做 |
| 客户账号看到 0 篇资料 | 没有 `external` 资料被授权 + 发布 | 这是预期隔离；先发布再授权 |
| 回答"资料中没有…"但确实有 | 切块边界截断了主语/或检索未召回 | 已针对流程/职责类做相邻块扩展；更彻底需章节感知切块（第 10.3 节） |

### 13.3 已知限制（如实记录）

- 固定 500 字切块会截断句子与流程段，当前靠相邻块扩展与确定性抽取缓解，未根治；
- 400 份真实语料中存在同一制度的多个重复副本，检索可能命中不同副本，答案口径一致但引用 docId 不同；
- `citationCheck=passed` 不代表内容支持结论；
- `refusal-hardening`（"无法确认"类漏拒）未完成；
- 2C2G / 20 并发 / 5,000 份、TLS、备份恢复演练、`ops-db-roles`、`customer-portal` 均未完成，B9 因此关闭；
- `api/openapi.yaml` 尚未包含按人授权接口（`/acl`），以实际实现与 `openspec/changes/doc-acl-grants` 为准。

### 13.4 文档索引

| 想了解 | 看这里 |
| --- | --- |
| 要什么、不能怎样 | `docs/requirements.md` |
| 本机怎么装、怎么冒烟 | `docs/dev-environment.md` |
| 为什么这样选型 | `docs/adr/` |
| 性能与切块结论、未验证项 | `docs/design/ragkb-design.md` |
| 评测方法与历史报告 | `docs/eval/` |
| 试点边界与周报口径 | `docs/pilot/plan.md` |
| 值班与安全事件升级 | `docs/oncall.md` |
| 规格与变更流程 | `openspec/project.md` |
| 数据库环境、表结构与字段说明 | [SQL_description.md](./SQL_description.md) |

### 13.5 开发约定

- 规格、变更、代码三者对齐：每个变更必须回答"为什么改、改哪些规格、怎么验收、回滚方式"；
- 不得把未验证指标写成事实（2C2G、20 并发、5,000 份、合成集指标）；
- 敏感值只进 `.env` / systemd `EnvironmentFile`，仓库不存密钥；
- Spike 代码留在 `spikes/`，不合并 `main`。

---

## 14. 开源协议

本项目基于 [MIT License](./LICENSE) 开源，Copyright (c) 2026 yuphone。

允许自由使用、修改、分发与商业使用，只需保留版权声明与许可声明；软件按"现状"提供，不附带任何明示或暗示的担保。

仓库地址：<https://github.com/yuphone/minirag>

前往[项目总结和开源说明](./项目总结与开源说明.md)。