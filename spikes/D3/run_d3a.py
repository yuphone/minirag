#!/usr/bin/env python3
# D3a：当前语料（26 篇 / 56 块）上的管线验证
# 检索 top20 -> gte-rerank-v2 取 top3 -> qwen4-max 生成（enable_thinking=false）
# 合成语料，仅验证管线；不作为质量结论。
import json, pathlib, re, subprocess, time, urllib.request, urllib.error

ROOT = pathlib.Path(__file__).resolve().parents[2]
D2, D3 = ROOT / "spikes" / "D2", ROOT / "spikes" / "D3"
PSQL = ["docker", "exec", "-i", "pg-rag", "psql", "-U", "ragkb", "-d", "ragkb", "-v", "ON_ERROR_STOP=1", "-tA", "-F", "\t"]
TIMEOUT, RETRIES = 60, 2

def load_env():
    env = {}
    for line in (ROOT / ".env").read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip().strip('"').strip("'")
    return env

E = load_env()
BASE, KEY = E["BAILIAN_BASE_URL"].rstrip("/"), E["BAILIAN_API_KEY"]
LLM = E.get("LLM_MODEL_ID", "qwen4-max")
EMB = E.get("EMBEDDING_MODEL_ID", "text-embedding-v4")
RR = E.get("RERANK_MODEL_ID", "gte-rerank-v2")
ORIGIN = "/".join(BASE.split("/")[:3])

def post(url, body, timeout=TIMEOUT):
    """发一次 JSON POST；返回 (http_code, json|None, 耗时秒, 错误摘要|None)。"""
    req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                                 headers={"Authorization": "Bearer " + KEY, "Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, json.loads(r.read().decode()), time.time() - t0, None
    except urllib.error.HTTPError as e:
        return e.code, None, time.time() - t0, e.read().decode()[:200]
    except Exception as e:
        return -1, None, time.time() - t0, repr(e)[:160]

STATS = {"calls": 0, "fail": 0, "lat": []}

def call(url, body, label):
    """60s 超时 + 2 次退避重试（1s、2s）；记录失败率与延迟。"""
    for attempt in range(RETRIES + 1):
        code, data, el, err = post(url, body)
        STATS["calls"] += 1
        if code == 200:
            STATS["lat"].append(el)
            return data, el, None
        err = f"{label} http={code} {err}"
        if attempt < RETRIES:
            time.sleep(1 if attempt == 0 else 2)
    STATS["fail"] += 1
    return None, el, err

def embed(text):
    """取单条问题的 1024 维向量；失败返回 (None, 错误)，由调用方跳过该题。"""
    d, _, err = call(BASE + "/embeddings", {"model": EMB, "input": [text], "dimensions": 1024}, "embed")
    return (d["data"][0]["embedding"], err) if d else (None, err)

def retrieve(vec, k=20):
    """按余弦距离检索 top-k 块；查询向量以字符串字面量拼进 SQL，参数只有 k。"""
    lit = "[" + ",".join(f"{x:.7f}" for x in vec) + "]"
    sql = ("SELECT doc_id, seq, replace(content, E'\\t', ' '), "
           f"round((embedding <=> '{lit}')::numeric, 6) "
           f"FROM chunks ORDER BY embedding <=> '{lit}' LIMIT {k};")
    p = subprocess.run(PSQL + ["-c", sql], capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode()[:300])
    rows = []
    for line in p.stdout.decode().splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) < 4:
            continue
        rows.append({"doc": parts[0], "seq": int(parts[1]), "content": parts[2], "dist": float(parts[3])})
    return rows

def rerank(q, docs, top_n=3):
    """调百炼重排取前 n；返回 [(原索引, 分数)]，失败返回 None 由调用方降级。"""
    d, el, err = call(ORIGIN + "/api/v1/services/rerank/text-rerank/text-rerank",
                      {"model": RR, "input": {"query": q, "documents": [x["content"] for x in docs]},
                       "parameters": {"return_documents": False, "top_n": top_n}}, "rerank")
    if not d:
        return None, el, err
    res = (d.get("output") or {}).get("results") or []
    return [(r["index"], round(float(r.get("relevance_score", 0)), 4)) for r in res], el, None

def generate(q, ctx):
    """带上下文生成回答；固定 enable_thinking=false、max_tokens=1024、温度 0.2。"""
    blocks = "\n\n".join(f"[{c['doc']}#{c['seq']}] {c['content']}" for c in ctx)
    body = {"model": LLM,
            "messages": [
                {"role": "system", "content": "你只依据给定资料回答；每个结论后用 [doc#seq] 标注来源；资料不足时明确说明缺少什么，不要编造。"},
                {"role": "user", "content": f"资料：\n{blocks}\n\n问题：{q}"}],
            "enable_thinking": False, "max_tokens": 1024, "temperature": 0.2}
    d, el, err = call(BASE + "/chat/completions", body, "gen")
    if not d:
        return None, el, err, body
    return d["choices"][0]["message"].get("content", ""), el, err, body

UNANSWERABLE = [
    "公司创始人毕业于哪所大学？",
    "明年研发预算是多少？",
    "服务器机房的具体门牌号是多少？",
    "竞品的年度报价是多少？",
    "公司目前在册员工总数是多少？",
]
REFUSE_HINT = ("没有", "未提供", "无法", "不包含", "不可", "无法回答", "暂无", "资料中未")

def main():
    """跑 20 题主流程 + 5 道无答案题，产出 results.json 与摘要。"""
    qs = json.loads((D2 / "questions.json").read_text(encoding="utf-8"))
    rows, latencies = [], []
    for item in qs:
        q, expect = item["q"], item["doc"].replace(".md", "")
        vec, err = embed(q)
        if err:
            rows.append({"q": q, "expected": expect, "error": err}); continue
        r20 = retrieve(vec, 20)
        rr, rr_el, rr_err = rerank(q, r20, 3)
        top3 = [r20[i] for i, _ in rr] if rr else r20[:3]
        ans, gen_el, gen_err, body = generate(q, top3)
        cites = re.findall(r"\[([A-Za-z0-9\-_]+)#(\d+)\]", ans or "")
        cite_set = {(d, int(s)) for d, s in cites}
        top3_set = {(c["doc"], c["seq"]) for c in top3}
        hit20 = any(c["doc"] == expect for c in r20)
        ranks = [i + 1 for i, c in enumerate(top3) if c["doc"] == expect]
        hit3 = bool(ranks)
        mrr = round(1.0 / ranks[0], 3) if ranks else 0.0
        rows.append({"q": q, "expected": expect,
                     "recall20": hit20, "recall3": hit3, "mrr3": mrr,
                     "top3": [f"{c['doc']}#{c['seq']}" for c in top3],
                     "cites": [f"{d}#{s}" for d, s in cites],
                     "cites_all_in_top3": bool(cite_set) and cite_set.issubset(top3_set),
                     "answer": (ans or "")[:600],
                     "answer_len": len(ans or ""),
                     "gen_el": round(gen_el, 2), "gen_err": gen_err,
                     "rr_el": round(rr_el, 2), "rr_err": rr_err})
        latencies.append(gen_el)
    unans = []
    for q in UNANSWERABLE:
        vec, err = embed(q)
        r20 = retrieve(vec, 20) if vec else []
        rr, _, _ = rerank(q, r20, 3)
        top3 = [r20[i] for i, _ in rr] if rr else r20[:3]
        ans, el, err, _ = generate(q, top3)
        ans = ans or ""
        refused = any(h in ans for h in REFUSE_HINT[:5]) and len(ans) < 200
        unans.append({"q": q, "answer": ans[:400], "refused": refused,
                      "len": len(ans), "has_cite": bool(re.search(r"\[\w+#\d+\]", ans)),
                      "el": round(el, 2)})
        latencies.append(el)

    n = len(rows)
    ok = [r for r in rows if "recall20" in r]
    rec20 = sum(1 for r in ok if r["recall20"]) / n
    rec3 = sum(1 for r in ok if r["recall3"]) / n
    mrr = sum(r["mrr3"] for r in ok) / n
    cite_ok = sum(1 for r in ok if r.get("cites_all_in_top3")) / n
    no_cite = sum(1 for r in ok if not r.get("cites"))
    lat = sorted(latencies)
    p95 = lat[max(0, int(len(lat) * 0.95) - 1)] if lat else 0
    summary = {
        "disclaimer": "合成语料，仅验证管线，不作为质量结论",
        "n": n, "recall20": round(rec20, 3), "recall3": round(rec3, 3), "mrr3": round(mrr, 3),
        "citation_in_top3_rate": round(cite_ok, 3), "answers_without_citation": no_cite,
        "unanswerable": {"n": len(unans), "refused": sum(1 for u in unans if u["refused"]),
                         "refusal_rate": round(sum(1 for u in unans if u["refused"]) / len(unans), 3),
                         "with_citation": sum(1 for u in unans if u["has_cite"])},
        "latency": {"gen_n": len(latencies), "p50": round(lat[len(lat)//2], 2) if lat else 0,
                    "p95": round(p95, 2), "max": round(max(lat), 2) if lat else 0},
        "api": {"calls": STATS["calls"], "failed": STATS["fail"],
                "fail_rate": round(STATS["fail"] / max(1, STATS["calls"]), 4)}
    }
    (D3 / "results.json").write_text(json.dumps({"summary": summary, "questions": rows,
                                                 "unanswerable": unans}, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))

if __name__ == "__main__":
    main()
