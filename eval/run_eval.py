#!/usr/bin/env python3
"""北极星评测脚本：独立库 + HTTP 真实 API + 三段耗时。

用法（先启动 ragkb_eval 上的服务）：
  EVAL_ADMIN_PASSWORD=... python3 eval/run_eval.py --seed --out docs/eval/2026-12-11.md
  python3 eval/run_eval.py --limit 5          # CI/冒烟

只依赖标准库 + 本机 docker（用于 psql 与建库）；不直接调用 spike 脚本。
"""
import argparse
import base64
import json
import os
import random
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
from http.cookiejar import CookieJar
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ENV = {}
CRED = ROOT / "eval" / ".admin-cred"


def load_env():
    """读取仓库根目录 .env（仅本地运行；CI 用环境变量）。"""
    p = ROOT / ".env"
    if not p.exists():
        return
    for line in p.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        ENV.setdefault(k.strip(), v.strip())


def env(key, default=""):
    return os.environ.get(key) or ENV.get(key, default)


def psql(sql, db):
    """通过本机 docker 里的 pg-rag 执行 SQL。"""
    container = env("EVAL_PG_CONTAINER", "pg-rag")
    user = env("EVAL_PG_USER", "ragkb")
    proc = subprocess.run(
        ["docker", "exec", "-i", container, "psql", "-U", user, "-d", db, "-v", "ON_ERROR_STOP=1"],
        input=sql.encode("utf-8"), capture_output=True)
    if proc.returncode != 0:
        sys.stderr.write(proc.stderr.decode("utf-8", "replace"))
        raise SystemExit("psql failed")


def sql_quote(text):
    return "'" + text.replace("'", "''") + "'"


def embed(texts):
    """调用真实嵌入接口，按 10 条一批。"""
    base = env("BAILIAN_BASE_URL").rstrip("/")
    key = env("BAILIAN_API_KEY")
    model = env("EMBEDDING_MODEL_ID", "text-embedding-v4")
    if not base or not key:
        raise SystemExit("缺少 BAILIAN_BASE_URL / BAILIAN_API_KEY")
    out = []
    for i in range(0, len(texts), 10):
        batch = texts[i:i + 10]
        body = json.dumps({"model": model, "input": batch, "dimensions": 1024}).encode()
        req = urllib.request.Request(base + "/embeddings", data=body, method="POST",
                                     headers={"Authorization": "Bearer " + key,
                                              "Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=60) as resp:
            data = json.loads(resp.read().decode())
        out.extend(item["embedding"] for item in data["data"])
    if len(out) != len(texts):
        raise SystemExit("嵌入数量不匹配")
    return out


def seed(db):
    """清空并写入固定 docId 的合成语料；切片向量来自真实嵌入接口。"""
    corpus = json.loads((ROOT / "eval" / "corpus.json").read_text(encoding="utf-8"))
    chunks = []
    for doc in corpus["docs"]:
        for seq, para in enumerate(doc["paragraphs"]):
            chunks.append((doc["docId"], seq, para))
    vectors = embed([c[2] for c in chunks])

    lines = ["BEGIN;",
             "DELETE FROM ragkb.doc WHERE doc_id LIKE 'syn-%';"]
    for doc in corpus["docs"]:
        lines.append(
            "INSERT INTO ragkb.doc(doc_id,title,visibility,published,status,original_name) "
            f"VALUES ({sql_quote(doc['docId'])},{sql_quote(doc['title'])},'internal',FALSE,'ready','synthetic');")
    for (doc_id, seq, text), vec in zip(chunks, vectors):
        literal = "[" + ",".join(f"{x:.7f}" for x in vec) + "]"
        lines.append(
            "INSERT INTO ragkb.chunks(doc_id,seq,content,embedding) VALUES "
            f"({sql_quote(doc_id)},{seq},{sql_quote(text)},'{literal}'::vector);")
    admin = env("EVAL_ADMIN_USER", "ops_admin")
    lines.append(
        "INSERT INTO ragkb.doc_acl(doc_id,user_id) "
        f"SELECT doc_id,(SELECT id FROM ragkb.app_user WHERE username={sql_quote(admin)}) "
        "FROM ragkb.doc WHERE doc_id LIKE 'syn-%' ON CONFLICT DO NOTHING;")
    lines.append("COMMIT;")
    psql("\n".join(lines), db)
    print(f"seeded {len(corpus['docs'])} docs / {len(chunks)} chunks")


class Client:
    """极简 HTTP 客户端：cookie + CSRF。"""

    def __init__(self, base):
        self.base = base.rstrip("/")
        self.jar = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))

    def cookie(self, name):
        for c in self.jar:
            if c.name == name:
                return c.value
        return ""

    def json(self, path, payload=None, method="GET", timeout=60):
        data = None if payload is None else json.dumps(payload).encode()
        req = urllib.request.Request(self.base + path, data=data, method=method,
                                     headers={"Content-Type": "application/json"})
        if method != "GET":
            req.add_header("X-XSRF-TOKEN", self.cookie("XSRF-TOKEN"))
        try:
            with self.opener.open(req, timeout=timeout) as resp:
                body = resp.read().decode()
                return resp.status, (json.loads(body) if body else {})
        except urllib.error.HTTPError as e:
            body = e.read().decode()
            return e.code, (json.loads(body) if body else {})

    def login(self, user, password):
        status, body = self.json("/api/v1/auth/login", {"username": user, "password": password}, "POST")
        if status != 200:
            raise SystemExit(f"登录失败 HTTP {status}: {body}")
        return body

    def change_password(self, current, new):
        status, body = self.json("/api/v1/auth/password",
                                 {"currentPassword": current, "newPassword": new}, "POST")
        if status != 200:
            raise SystemExit(f"改密失败 HTTP {status}: {body}")

    def ask(self, question):
        """POST SSE，返回事件列表与墙钟耗时。"""
        req = urllib.request.Request(
            self.base + "/api/v1/ask/stream",
            data=json.dumps({"question": question}).encode(),
            method="POST",
            headers={"Content-Type": "application/json", "X-XSRF-TOKEN": self.cookie("XSRF-TOKEN")})
        events = []
        started = time.time()
        with self.opener.open(req, timeout=120) as resp:
            name = "message"
            for raw in resp:
                line = raw.decode("utf-8").rstrip("\r\n")
                if line.startswith("event:"):
                    name = line[6:].strip()
                elif line.startswith("data:"):
                    payload = line[5:]
                    if payload.startswith(" "):
                        payload = payload[1:]
                    try:
                        events.append((name, json.loads(payload)))
                    except json.JSONDecodeError:
                        pass
                elif not line:
                    name = "message"
        return events, int((time.time() - started) * 1000)


def parse_answer(events):
    answer, refused, corrected, reason = "", False, False, None
    citations, done = [], {}
    for name, data in events:
        if name == "token":
            answer += data.get("text", "")
        elif name == "correction":
            corrected = True
            answer = data.get("answer", answer)
        elif name == "refusal":
            refused = True
            reason = data.get("reason")
        elif name == "citations":
            citations = data.get("items", [])
        elif name == "done":
            done = data
    return {"answer": answer, "refused": refused or done.get("citationCheck") == "refused",
            "refusalReason": reason, "corrected": corrected, "citations": citations, "done": done}


def pct(values, p):
    if not values:
        return None
    ordered = sorted(values)
    idx = max(0, min(len(ordered) - 1, int(-(-len(ordered) * p // 100)) - 1))
    return ordered[idx]


def corpus_docs():
    """语料篇数，报告里用于提醒合成集规模。"""
    return json.loads((ROOT / "eval" / "corpus.json").read_text(encoding="utf-8"))["docs"]


def run(base, db, limit, out_path, questions_path):
    questions = json.loads(Path(questions_path).read_text(encoding="utf-8"))["questions"]
    if limit:
        questions = questions[:limit]
    started = time.strftime("%Y-%m-%dT%H:%M:%S%z")

    client = Client(base)
    admin_user = env("EVAL_ADMIN_USER", "ops_admin")
    initial = env("EVAL_ADMIN_PASSWORD")
    if not initial:
        raise SystemExit("缺少 EVAL_ADMIN_PASSWORD（与启动时的 RAGKB_INITIAL_ADMIN_PASSWORD 一致）")
    try:
        body = client.login(admin_user, initial)
    except SystemExit:
        # 首跑已改过密时，用本地一次性凭据继续（该文件被 .gitignore 忽略）
        if not CRED.exists():
            raise
        body = client.login(admin_user, CRED.read_text(encoding="utf-8").strip())
    if body.get("mustChangePassword"):
        new_password = "Eval" + base64.urlsafe_b64encode(os.urandom(12)).decode().rstrip("=") + "#1"
        client.change_password(initial, new_password)
        CRED.write_text(new_password, encoding="utf-8")
        os.chmod(CRED, 0o600)
        print("initial admin password rotated for eval session")

    rows = []
    for q in questions:
        events, wall_ms, error = None, 0, None
        for attempt in range(2):
            try:
                events, wall_ms = client.ask(q["question"])
                error = None
                break
            except (urllib.error.HTTPError, TimeoutError, OSError) as e:
                error = f"{type(e).__name__}:{getattr(e, 'code', '')}"
                time.sleep(1)
        if error:
            rows.append({"id": q["id"], "type": q["type"], "question": q["question"], "gold": q["goldDocs"],
                         "candidates": [], "reranked": [], "citations": [], "topScore": None,
                         "refused": False, "citationCheck": "error", "corrected": False,
                         "timings": {}, "wallMs": wall_ms, "answer": "", "error": error,
                         "hit20": False, "hit3": False, "mrr3": 0.0})
            print(f"  {q['id']} FAILED after retry: {error}")
            continue
        parsed = parse_answer(events)
        timings = parsed["done"].get("timings") or {}
        retrieval = parsed["done"].get("retrieval") or {}
        gold = q["goldDocs"]
        candidates = retrieval.get("candidates") or []
        reranked = retrieval.get("reranked") or []
        cited = [c.get("docId") for c in parsed["citations"]]
        rank = next((i + 1 for i, d in enumerate(reranked[:3]) if d in gold), None)
        cited_rank = next((i + 1 for i, d in enumerate(cited[:3]) if d in gold), None)
        reason = parsed["refusalReason"]
        rows.append({
            "id": q["id"], "type": q["type"], "question": q["question"], "gold": gold,
            "candidates": candidates, "reranked": reranked, "citations": cited,
            "topScore": retrieval.get("topScore"), "refused": parsed["refused"],
            "refusalReason": reason,
            "unavailable": reason == "unavailable",
            "citationCheck": parsed["done"].get("citationCheck", "none"),
            "corrected": parsed["corrected"], "timings": timings, "wallMs": wall_ms,
            "answer": parsed["answer"],
            "hit20": bool(gold) and any(d in candidates for d in gold),
            "hit3": bool(gold) and (rank is not None or cited_rank is not None),
            "mrr3": (1.0 / (rank or cited_rank)) if (rank or cited_rank) else 0.0,
        })
        if len(rows) % 10 == 0:
            print(f"  {len(rows)}/{len(questions)}")

    write_report(rows, out_path, base, db, started=started,
                 finished=time.strftime("%Y-%m-%dT%H:%M:%S%z"), questions_file=str(questions_path))
    raw_path = out_path.with_suffix(".raw.json")
    raw = {"startedAt": started, "finishedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
           "baseUrl": base, "db": db, "questionsFile": str(questions_path), "rows": rows}
    raw_path.write_text(json.dumps(raw, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"report: {out_path}\nraw: {raw_path}")


def load_raw(path):
    """读原始结果；兼容早期"纯数组"格式（无时间戳）。"""
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    if isinstance(data, list):
        return {"rows": data, "startedAt": None, "finishedAt": None,
                "baseUrl": "(unknown)", "db": "(unknown)", "questionsFile": "(unknown)"}
    data.setdefault("rows", [])
    return data


def auc_score(pos, neg):
    """AUC：随机取一正一负，正样本分数更高的概率（并列算 0.5）。"""
    if not pos or not neg:
        return None
    wins = 0.0
    for p in pos:
        for n in neg:
            wins += 1.0 if p > n else (0.5 if p == n else 0.0)
    return wins / (len(pos) * len(neg))


def write_report(rows, out_path, base, db, started=None, finished=None, questions_file=None):
    errors = [r for r in rows if r.get("error")]
    unavailable = [r for r in rows if not r.get("error")
                   and (r.get("unavailable") or r.get("citationCheck") == "unavailable")]
    error_ids = {id(r) for r in errors}
    unavail_ids = {id(r) for r in unavailable}
    ok_rows = [r for r in rows if id(r) not in error_ids and id(r) not in unavail_ids]
    single = [r for r in ok_rows if r["type"] == "single"]
    cross = [r for r in ok_rows if r["type"] == "cross"]
    noans = [r for r in ok_rows if r["type"] == "no_answer"]
    answerable = single + cross
    # 拒答/误拒按全部题计分母：unavailable 也不能把"5/5"稀释成"4/4"
    noans_all = [r for r in rows if r["type"] == "no_answer"]
    answerable_all = [r for r in rows if r["type"] in ("single", "cross")]

    def recall(group, key):
        return (sum(1 for r in group if r[key]) / len(group)) if group else 0.0

    def mrr(group):
        return (sum(r["mrr3"] for r in group) / len(group)) if group else 0.0

    refused_correct = sum(1 for r in noans if r["refused"]) + sum(1 for r in answerable if not r["refused"])
    refusal_acc = refused_correct / len(ok_rows) if ok_rows else 0.0
    noans_refused = sum(1 for r in noans_all if r["refused"])
    noans_rate = noans_refused / len(noans_all) if noans_all else 0.0
    false_refusals = [r for r in answerable_all if r["refused"]]
    checks = {}
    for r in rows:
        checks[r["citationCheck"]] = checks.get(r["citationCheck"], 0) + 1
    corrected = sum(1 for r in ok_rows if r["citationCheck"] == "retried")
    correction_rate = corrected / len(ok_rows) if ok_rows else 0.0
    availability = len(ok_rows) / len(rows) if rows else 0.0

    def vals(key):
        return [r["timings"].get(key) for r in rows
                if isinstance(r["timings"].get(key), int) and r["timings"].get(key) >= 0]

    def user_ms(r):
        t = r["timings"]
        if t.get("firstTokenMs", -1) < 0:
            return None
        return t.get("retrievalMs", 0) + t.get("rerankMs", 0) + t.get("firstTokenMs", 0)

    generated = [r for r in rows if user_ms(r) is not None]
    normal_rows = [r for r in generated if not r["timings"].get("degraded")]
    degraded_rows = [r for r in generated if r["timings"].get("degraded")]
    user_ttft = [user_ms(r) for r in generated]
    normal_ttft = [user_ms(r) for r in normal_rows]
    degraded_ttft = [user_ms(r) for r in degraded_rows]
    llm_ttft = vals("firstTokenMs")
    retrieval = vals("retrievalMs")
    rerank = vals("rerankMs")

    def num(v):
        return "-" if v is None else str(v)

    def group_ttft(group):
        return (len(group), num(pct([user_ms(r) for r in group], 50)),
                num(pct([user_ms(r) for r in group], 95)),
                num(pct([r["timings"].get("firstTokenMs") for r in group], 50)),
                num(pct([r["timings"].get("firstTokenMs") for r in group], 95)))

    r3 = recall(answerable, "hit3")
    verdict_recall = "通过" if r3 >= 0.7 else "**不通过**"
    verdict_refusal = "通过" if noans_all and noans_refused == len(noans_all) else "**不通过**"
    verdict_false = "通过" if not false_refusals else "**不通过**"
    p95_user = pct(user_ttft, 95)
    verdict_ttft = "通过" if p95_user is not None and p95_user <= 3000 else "**不通过**"
    verdict_corr = "需复核" if correction_rate > 0.05 else "通过"
    misses = [r for r in answerable if not r["hit3"]]
    degraded = len(degraded_rows)
    degraded_all = sum(1 for r in rows if r["timings"].get("degraded"))

    def scores(group):
        return sorted(r["topScore"] for r in group
                      if isinstance(r.get("topScore"), (int, float)) and r["topScore"] >= 0)

    def fmt(v):
        return f"{v:.3f}" if isinstance(v, (int, float)) else "-"

    noans_scores = scores(noans_all)
    ans_scores = scores(answerable_all)
    gate = env("QA_MIN_RERANK_SCORE", "0")
    below_noans = sum(1 for v in noans_scores if v < float(gate or 0))
    below_ans = sum(1 for v in ans_scores if v < float(gate or 0))
    auc = auc_score(ans_scores, noans_scores)
    if ans_scores and noans_scores:
        overlap_lo, overlap_hi = min(ans_scores), max(noans_scores)
        ans_le_maxn = sum(1 for v in ans_scores if v <= max(noans_scores))
        noans_ge_mina = sum(1 for v in noans_scores if v >= min(ans_scores))
        overlap_text = (f"[{fmt(overlap_lo)}, {fmt(overlap_hi)}]" if overlap_lo <= overlap_hi else "无")
    else:
        ans_le_maxn = noans_ge_mina = 0
        overlap_text = "无（缺一类分数）"
    label = "holdout" if questions_file and "holdout" in str(questions_file) else "主集"

    def table(group):
        lines = ["| 指标 | 值 |", "| --- | --- |"]
        lines.append(f"| 题数 | {len(group)} |")
        lines.append(f"| recall@20 | {recall(group, 'hit20'):.3f} |")
        lines.append(f"| recall@3 | {recall(group, 'hit3'):.3f} |")
        lines.append(f"| MRR@3 | {mrr(group):.3f} |")
        return "\n".join(lines)

    md = f"""# 评测报告（{label}，{(started or time.strftime('%Y-%m-%d'))[:16].replace('T', ' ')}）

> **合成语料 / 非 B9 证据**：题集与资料均为合成，仅用于建立基线与回归；不得用于对外宣称或 B9 上线依据。
> 运行方式：HTTP 打真实 API（登录 + CSRF + SSE），独立库 `{db}`，顺序执行，模型与接口见下。

## 运行环境

- 开始 / 结束：`{started or "(未记录)"}` → `{finished or "(未记录)"}`
- 题目文件：`{questions_file or "(未记录)"}`
- Base URL：`{base}`
- 生成模型：`{env('LLM_MODEL_ID', 'qwen-plus')}`；嵌入：`{env('EMBEDDING_MODEL_ID', 'text-embedding-v4')}`；重排：`{env('RERANK_MODEL_ID', 'gte-rerank-v2')}`
- 样本：{len(rows)} 题（single {len([r for r in rows if r['type'] == 'single'])} / cross {len([r for r in rows if r['type'] == 'cross'])} / no_answer {len(noans_all)}）；请求失败 {len(errors)} 题；unavailable {len(unavailable)} 题
- 重排降级：{degraded_all} 题（其中完成生成 {degraded} 题）
- 用户侧 TTFT = retrievalMs + rerankMs + firstTokenMs；LLM TTFT 只是生成段，**不单独与 3s 比较**

## 总体

| 指标 | 值 | 阈值 | 结论 |
| --- | --- | --- | --- |
| availability（可用/全部） | {len(ok_rows)}/{len(rows)}（{availability:.1%}） | — | — |
| recall@20（可答题） | {recall(answerable, 'hit20'):.3f} | — | — |
| recall@3（可答题） | {r3:.3f} | ≥ 0.70 | {verdict_recall} |
| MRR@3（可答题） | {mrr(answerable):.3f} | — | — |
| 拒答准确率（可用题） | {refusal_acc:.3f} | — | — |
| no_answer 正确拒答 | {noans_refused}/{len(noans_all)} | 全部 | {verdict_refusal} |
| 可答题误拒 | {len(false_refusals)} | 0 | {verdict_false} |
| correction 率 | {correction_rate:.3f} | ≤ 5% | {verdict_corr} |
| user TTFT P50 / P95 | {pct(user_ttft, 50)} / {p95_user} ms | P95 ≤ 3000 | {verdict_ttft} |
| LLM TTFT P50 / P95 | {pct(llm_ttft, 50)} / {pct(llm_ttft, 95)} ms | 仅参考 | — |

### 分段耗时（ms）

| 段 | P50 | P95 |
| --- | --- | --- |
| 检索 retrievalMs | {pct(retrieval, 50)} | {pct(retrieval, 95)} |
| 重排 rerankMs | {pct(rerank, 50)} | {pct(rerank, 95)} |
| LLM 首字 firstTokenMs | {pct(llm_ttft, 50)} | {pct(llm_ttft, 95)} |

### 正常 / 降级上游 TTFT（ms）

| 组 | 完成生成题数 | user P50 | user P95 | LLM 首字 P50 | LLM 首字 P95 |
| --- | --- | --- | --- | --- | --- |
| 正常（未降级） | {group_ttft(normal_rows)[0]} | {group_ttft(normal_rows)[1]} | {group_ttft(normal_rows)[2]} | {group_ttft(normal_rows)[3]} | {group_ttft(normal_rows)[4]} |
| 降级（重排失败） | {group_ttft(degraded_rows)[0]} | {group_ttft(degraded_rows)[1]} | {group_ttft(degraded_rows)[2]} | {group_ttft(degraded_rows)[3]} | {group_ttft(degraded_rows)[4]} |
| 全部 | {len(generated)} | {pct(user_ttft, 50)} | {p95_user} | {pct(llm_ttft, 50)} | {pct(llm_ttft, 95)} |

- 降级组的耗时不含重排，正常情况下不可与正常组混用；3 次运行判 TTFT 时取每次运行的中位数再取中位数。

## 检索门分数分布（top1 rerank）

| 类别 | 题数 | min | P50 | max |
| --- | --- | --- | --- | --- |
| answerable | {len(ans_scores)} | {fmt(ans_scores[0] if ans_scores else None)} | {fmt(pct(ans_scores, 50))} | {fmt(ans_scores[-1] if ans_scores else None)} |
| no_answer | {len(noans_scores)} | {fmt(noans_scores[0] if noans_scores else None)} | {fmt(pct(noans_scores, 50))} | {fmt(noans_scores[-1] if noans_scores else None)} |

- 本轮运行阈值 `QA_MIN_RERANK_SCORE={gate}`（代码默认 0.10，只早退极低分，灰区交给 `[[NO_ANSWER]]` 与后置校验）；低于阈值的题数：no_answer {below_noans}/{len(noans_scores)}，answerable {below_ans}/{len(ans_scores)}
- no_answer 分数明细：{", ".join(fmt(v) for v in noans_scores) or "无"}
- answerable 最低 5 条：{", ".join(fmt(v) for v in ans_scores[:5]) or "无"}

### 分离度：AUC 与重叠

| 指标 | 值 | 解读 |
| --- | --- | --- |
| AUC（answerable vs no_answer） | {fmt(auc)} | 0.5 表示分数无区分力；≈1 表示完全可分 |
| 分数重叠区间 | {overlap_text} | answerable 最低 {fmt(min(ans_scores) if ans_scores else None)}；no_answer 最高 {fmt(max(noans_scores) if noans_scores else None)} |
| answerable ≤ no_answer 最高分 | {ans_le_maxn}/{len(ans_scores)} | 仅看 top1 分数会误拒的题数 |
| no_answer ≥ answerable 最低分 | {noans_ge_mina}/{len(noans_scores)} | 仅看 top1 分数会误答的题数 |

- 本报告只做验证，不据此调阈值；阈值只用于极低分早退，主防线是 `[[NO_ANSWER]]` 与后置校验。

## 分类型

### single
{table(single)}

### cross

{table(cross)}

### no_answer

| 指标 | 值 |
| --- | --- |
| 题数 | {len(noans_all)} |
| 正确拒答 | {noans_refused} |
| 其中 unavailable | {len([r for r in noans_all if r.get('unavailable') or r['citationCheck'] == 'unavailable'])} |

## citation_check 分布

| 值 | 题数 |
| --- | --- |
""" + "\n".join(f"| {k} | {v} |" for k, v in sorted(checks.items())) + f"""

## 未命中（recall@3）

""" + ("\n".join(f"- `{r['id']}` {r['question']} → gold {r['gold']}；reranked {r['reranked']}" for r in misses)
       if misses else "无") + f"""

## 失败与异常

### 请求失败（error）

""" + ("\n".join(f"- `{r['id']}` {r.get('error')}" for r in errors) or "- 无") + """

### 上游不可用（不计入召回/拒答/TTFT）

""" + ("\n".join(
           f"- `{r['id']}`（{r['type']}）reason=unavailable，citationCheck={r['citationCheck']}"
           for r in unavailable) or "- 无") + "\n\n### 误拒与漏拒\n\n" + ("\n".join(
           f"- `{r['id']}` 可答题被误拒答（reason={r.get('refusalReason')}）"
           for r in false_refusals) or "- 可答题无误拒答") + "\n" + ("\n".join(
           f"- `{r['id']}` 无答案题未触发拒答事件（citationCheck={r['citationCheck']}，"
           f"回答开头：{r['answer'][:40]}…）" for r in noans_all
           if not r["refused"] and not (r.get("unavailable") or r["citationCheck"] == "unavailable"))
       or "- 无答案题全部触发拒答（unavailable 单列，不计入）") + f"""

## 发现

1. **阈值只做极低分早退**：本轮按代码默认 `{gate}` 运行，检索门只拦 no_answer {below_noans}/{len(noans_scores)} 题；其余灰区由 `[[NO_ANSWER]]` 结构化标记与生成后措辞兜底处理。no_answer 正确拒答 {noans_refused}/{len(noans_all)}，可答题误拒 {len(false_refusals)}。
2. **分离度**：AUC={fmt(auc)}，重叠区间 {overlap_text}；AUC 接近 0.5 时不得把 top1 分数当门槛，主防线仍是标记 + 后置校验。
3. **可用性**：可用 {len(ok_rows)}/{len(rows)}，unavailable {len(unavailable)} 题、请求失败 {len(errors)} 题；unavailable 不计入拒答与 TTFT，单列在失败清单中。
4. **recall 仍是合成集**：{len(corpus_docs())} 篇、每篇 2 段且关键词密集，recall 偏高；correction=0 只说明没有越界引用，不代表引用支持结论，语义蕴含仍需抽检。

## 复现

```bash
# 1) 独立库（不碰开发库）
docker exec pg-rag psql -U ragkb -d postgres -c "CREATE DATABASE ragkb_eval;"
# 2) 起服务：指向评测库，打开候选回传
DB_URL=jdbc:postgresql://127.0.0.1:5432/ragkb_eval \\
RAGKB_BOOTSTRAP_ALLOW_RANDOM=false RAGKB_INITIAL_ADMIN_PASSWORD='<临时强口令>' \\
EVAL_EXPOSE_CANDIDATES=true java -jar server/target/ragkb-server-0.1.0-SNAPSHOT.jar
# 3) 播种 + 全量
EVAL_ADMIN_PASSWORD='<同上>' python3 eval/run_eval.py --seed --out docs/eval/$(date +%F).md
# 4) 跑完删库，避免污染
docker exec pg-rag psql -U ragkb -d postgres -c "DROP DATABASE IF EXISTS ragkb_eval WITH (FORCE);"
```

> 结论：本报告只证明当前合成集表现；B9 前必须用真实语料重跑，并另行完成 2C2G/并发验证。
"""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(md, encoding="utf-8")


def run_metrics(data):
    """从一份 raw 里抽取判定所需指标（供三次运行聚合）。"""
    rows = data.get("rows", [])
    errors = [r for r in rows if r.get("error")]
    unavailable = [r for r in rows if not r.get("error")
                   and (r.get("unavailable") or r.get("citationCheck") == "unavailable")]
    bad_ids = {id(r) for r in errors + unavailable}
    ok = [r for r in rows if id(r) not in bad_ids]

    def user_ms(r):
        t = r.get("timings") or {}
        if t.get("firstTokenMs", -1) < 0:
            return None
        return t.get("retrievalMs", 0) + t.get("rerankMs", 0) + t.get("firstTokenMs", 0)

    generated = [r for r in rows if user_ms(r) is not None]
    normal = [user_ms(r) for r in generated if not (r.get("timings") or {}).get("degraded")]
    degraded = [user_ms(r) for r in generated if (r.get("timings") or {}).get("degraded")]
    overall = [user_ms(r) for r in generated]
    llm = [r["timings"].get("firstTokenMs") for r in generated]
    noans = [r for r in rows if r["type"] == "no_answer"]
    answerable = [r for r in rows if r["type"] in ("single", "cross")]
    return {
        "rows": len(rows),
        "ok": len(ok),
        "availability": len(ok) / len(rows) if rows else 0.0,
        "unavailable": [r["id"] for r in unavailable],
        "errors": [r["id"] for r in errors],
        "noans_total": len(noans),
        "noans_refused": sum(1 for r in noans if r["refused"]),
        "false_refusals": [r["id"] for r in answerable if r["refused"]],
        "normal_n": len(normal),
        "normal_p50": pct(normal, 50), "normal_p95": pct(normal, 95),
        "degraded_n": len(degraded),
        "degraded_p50": pct(degraded, 50), "degraded_p95": pct(degraded, 95),
        "user_p50": pct(overall, 50), "user_p95": pct(overall, 95),
        "llm_p50": pct(llm, 50), "llm_p95": pct(llm, 95),
        "generated": len(generated),
    }


def aggregate_runs(paths, out_path):
    """三次运行取中位数：TTFT 以每次运行的分位值再取中位数，避免混样本。"""
    runs = []
    for p in paths:
        data = load_raw(p)
        runs.append((p, data, run_metrics(data)))
    metrics = [m for _, _, m in runs]

    def med(key):
        vals = [m[key] for m in metrics if isinstance(m[key], (int, float))]
        return sorted(vals)[len(vals) // 2] if vals else None

    def show(v):
        return "-" if v is None else str(v)

    def ratio(m):
        return f"{m['ok']}/{m['rows']}（{m['availability']:.1%}）"

    lines = [f"# 0.10 三次运行汇总（{time.strftime('%Y-%m-%d %H:%M')}）", "",
             "> 阈值：代码默认 `QA_MIN_RERANK_SCORE=0.10`（只早退极低分，灰区交给 `[[NO_ANSWER]]` 与后置校验）。",
             "> TTFT 口径：每次运行先算 P50/P95，再对三次取中位数；unavailable 不计入拒答与 TTFT，单列。", "",
             "| 运行 | 开始 | 结束 | availability | no_answer | 误拒 | 正常 user P50/P95 | 降级 user P50/P95 | 整体 user P50/P95 | LLM P50/P95 | unavailable |",
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for p, data, m in runs:
        lines.append(
            f"| `{p.name}` | {data.get('startedAt') or '-'} | {data.get('finishedAt') or '-'} | "
            f"{ratio(m)} | {m['noans_refused']}/{m['noans_total']} | {len(m['false_refusals'])} | "
            f"{show(m['normal_p50'])} / {show(m['normal_p95'])} | "
            f"{show(m['degraded_p50'])} / {show(m['degraded_p95'])} | "
            f"{show(m['user_p50'])} / {show(m['user_p95'])} | "
            f"{show(m['llm_p50'])} / {show(m['llm_p95'])} | "
            f"{', '.join(m['unavailable']) or '无'} |")
    lines.append(
        f"| **中位数** | — | — | {med('availability'):.1%} | "
        f"{'全部' if all(m['noans_refused'] == m['noans_total'] for m in metrics) else '存在未拒答'} | "
        f"{'全部为 0' if all(not m['false_refusals'] for m in metrics) else '存在误拒'} | "
        f"{show(med('normal_p50'))} / {show(med('normal_p95'))} | "
        f"{show(med('degraded_p50'))} / {show(med('degraded_p95'))} | "
        f"{show(med('user_p50'))} / {show(med('user_p95'))} | "
        f"{show(med('llm_p50'))} / {show(med('llm_p95'))} | — |")

    refusal_ok = all(m["noans_refused"] == m["noans_total"] and m["noans_total"] > 0 for m in metrics)
    false_ok = all(not m["false_refusals"] for m in metrics)
    ttft_med = med("user_p95")
    ttft_ok = ttft_med is not None and ttft_med <= 3000
    lines += ["", "## 结论", "",
              f"- no_answer 三次均全部拒答：{'通过' if refusal_ok else '**不通过**'}",
              f"- 可答题三次均 0 误拒：{'通过' if false_ok else '**不通过**'}",
              f"- user TTFT P95 三次中位数 {show(ttft_med)} ms（阈值 ≤ 3000）："
              f"{'通过' if ttft_ok else '**不通过**'}",
              f"- availability 中位数：{med('availability'):.1%}（unavailable 单列，不作为拒答）",
              "", "## 每次运行的 unavailable / error", ""]
    for p, data, m in runs:
        lines.append(f"- `{p.name}`：unavailable {', '.join(m['unavailable']) or '无'}；"
                     f"error {', '.join(m['errors']) or '无'}")
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"aggregate report: {out_path}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default=os.environ.get("EVAL_BASE_URL", "http://127.0.0.1:8080"))
    ap.add_argument("--db", default=os.environ.get("EVAL_DB", "ragkb_eval"))
    ap.add_argument("--seed", action="store_true")
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--questions", default=str(ROOT / "eval" / "questions.json"))
    ap.add_argument("--runs", nargs="+", help="聚合多份 raw.json，输出三次运行中位数报告")
    ap.add_argument("--report-only", action="store_true",
                    help="不重跑，只按已有 <out>.raw.json 重新生成报告")
    ap.add_argument("--out", default=str(ROOT / "docs" / "eval" / f"{time.strftime('%Y-%m-%d')}.md"))
    args = ap.parse_args()
    load_env()
    if args.runs:
        aggregate_runs([Path(p) for p in args.runs], Path(args.out))
        return
    if args.report_only:
        out = Path(args.out)
        data = load_raw(out.with_suffix(".raw.json"))
        write_report(data["rows"], out, data.get("baseUrl") or "(from raw)", args.db,
                     started=data.get("startedAt"), finished=data.get("finishedAt"),
                     questions_file=data.get("questionsFile"))
        print(f"report rebuilt: {out}")
        return
    if args.seed:
        seed(args.db)
    run(args.base_url, args.db, args.limit, Path(args.out), args.questions)


if __name__ == "__main__":
    main()
