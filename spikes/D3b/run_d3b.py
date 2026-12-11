#!/usr/bin/env python3
# D3b：同一批长文档，分别用 500/50 与 250/25 切块，比较块数、token、recall@20/@3
# 判命中用"事实串"（唯一子串），因为合并后按文档判 recall 失去区分度。
import json, pathlib, subprocess, time, urllib.request, urllib.error

ROOT = pathlib.Path(__file__).resolve().parents[2]
D3B = ROOT / "spikes" / "D3b"
LONG = D3B / "long"
PSQL_BASE = ["docker", "exec", "-i", "pg-rag", "psql", "-U", "ragkb", "-d", "ragkb", "-v", "ON_ERROR_STOP=1"]
PSQL_RO = PSQL_BASE + ["-tA", "-F", "\t"]
TIMEOUT, RETRIES = 60, 2
CFGS = [(500, 50, "chunks_500"), (250, 25, "chunks_250")]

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
EMB = E.get("EMBEDDING_MODEL_ID", "text-embedding-v4")
RR = E.get("RERANK_MODEL_ID", "gte-rerank-v2")
ORIGIN = "/".join(BASE.split("/")[:3])
BATCH = 10
STATS = {"calls": 0, "fail": 0}

def post(url, body):
    """发一次 JSON POST；异常统一转成 code，不向上抛。"""
    req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                                 headers={"Authorization": "Bearer " + KEY, "Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as r:
            return 200, json.loads(r.read().decode()), time.time() - t0
    except urllib.error.HTTPError as e:
        return e.code, None, time.time() - t0
    except Exception:
        return -1, None, time.time() - t0

def call(url, body):
    """带 2 次退避重试的调用；失败计数用于报告。"""
    for i in range(RETRIES + 1):
        code, data, el = post(url, body)
        STATS["calls"] += 1
        if code == 200:
            return data, el
        if i < RETRIES:
            time.sleep(1 if i == 0 else 2)
    STATS["fail"] += 1
    return None, el

def psql(sql, stdin=None):
    """执行 SQL 或 COPY；失败抛异常，避免静默丢数据。"""
    p = subprocess.run(PSQL_BASE + ["-c", sql], input=(stdin or "").encode(), capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode()[:300])
    return p.stdout.decode()

def psql_t(sql):
    """只取单值的查询（-tAc），用于 count 一类结果。"""
    p = subprocess.run(PSQL_BASE[:-2] + ["-tAc", sql], capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode()[:300])
    return p.stdout.decode().strip()

def cut(text, size, ov):
    """按固定字符数与重叠切块；中文按字符切，避免截断多字节。"""
    out, i = [], 0
    while i < len(text):
        out.append(text[i:i + size])
        if i + size >= len(text):
            break
        i += size - ov
    return out

def ingest(table, size, ov):
    """把长文档按指定块大小入库到目标表，返回块数、token 与耗时。"""
    files = sorted(LONG.glob("*.md"))
    rows, tokens, t0 = [], 0, time.time()
    for f in files:
        text = f.read_text(encoding="utf-8")
        chunks = cut(text, size, ov)
        for i in range(0, len(chunks), BATCH):
            part = chunks[i:i + BATCH]
            d, _ = call(BASE + "/embeddings", {"model": EMB, "input": part, "dimensions": 1024})
            if not d:
                raise RuntimeError("embed failed")
            tokens += (d.get("usage") or {}).get("total_tokens") or 0
            for j, (c, e) in enumerate(zip(part, d["data"])):
                clean = c.replace("\t", " ").replace("\n", " ")
                rows.append(f"{f.stem}\t{i+j}\t{clean}\t[" + ",".join(f"{x:.7f}" for x in e["embedding"]) + "]")
    psql(f"DROP TABLE IF EXISTS {table};")
    psql(f"""CREATE TABLE {table} (id bigserial PRIMARY KEY, doc_id text NOT NULL, seq int NOT NULL,
              content text NOT NULL, embedding vector(1024) NOT NULL, UNIQUE (doc_id, seq));""")
    psql(f"\\copy {table}(doc_id,seq,content,embedding) FROM pstdin WITH (FORMAT text)", "\n".join(rows) + "\n")
    return {"chunks": len(rows), "tokens": tokens, "ingest_s": round(time.time() - t0, 2),
            "rows_in_db": int(psql_t(f"SELECT count(*) FROM {table};"))}

def search(table, vec, k=20):
    """在指定表上取 top-k 块；无向量索引，顺序扫描。"""
    lit = "[" + ",".join(f"{x:.7f}" for x in vec) + "]"
    sql = (f"SELECT doc_id, seq, replace(content, E'\\t', ' ') FROM {table} "
           f"ORDER BY embedding <=> '{lit}' LIMIT {k};")
    p = subprocess.run(PSQL_RO + ["-c", sql], capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode()[:300])
    out = []
    for line in p.stdout.decode().splitlines():
        parts = line.split("\t")
        if len(parts) >= 3:
            out.append({"doc": parts[0], "seq": int(parts[1]), "content": parts[2]})
    return out

def rerank(q, docs, n=3):
    """重排取前 n；失败返回 None，调用方退化为原序。"""
    d, el = call(ORIGIN + "/api/v1/services/rerank/text-rerank/text-rerank",
                 {"model": RR, "input": {"query": q, "documents": [x["content"] for x in docs]},
                  "parameters": {"return_documents": False, "top_n": n}})
    if not d:
        return None, el
    return [(r["index"], round(float(r.get("relevance_score", 0)), 4))
            for r in (d.get("output") or {}).get("results", [])], el

def main():
    """对两种切块配置各跑 10 题，比较 recall@20/@3 并写 results.json。"""
    qs = json.loads((D3B / "questions.json").read_text(encoding="utf-8"))
    report = {}
    for size, ov, table in CFGS:
        info = ingest(table, size, ov)
        detail, hit20, hit3, rr_el = [], 0, 0, []
        for item in qs:
            d, _ = call(BASE + "/embeddings", {"model": EMB, "input": [item["q"]], "dimensions": 1024})
            vec = d["data"][0]["embedding"]
            r20 = search(table, vec, 20)
            rr, e = rerank(item["q"], r20, 3)
            rr_el.append(e)
            top3 = [r20[i] for i, _ in rr] if rr else r20[:3]
            h20 = any(item["fact"] in c["content"] for c in r20)
            h3 = any(item["fact"] in c["content"] for c in top3)
            hit20 += h20
            hit3 += h3
            detail.append({"q": item["q"], "fact": item["fact"], "recall20": h20, "recall3": h3,
                           "top3": [f"{c['doc']}#{c['seq']}" for c in top3]})
        n = len(qs)
        report[f"{size}/{ov}"] = {**info,
                                  "recall20": round(hit20 / n, 3), "recall3": round(hit3 / n, 3),
                                  "rerank_s_avg": round(sum(rr_el) / n, 3),
                                  "per_question": detail}
        print(f"{size}/{ov}: chunks={info['chunks']} tokens={info['tokens']} "
              f"ingest={info['ingest_s']}s recall20={hit20}/{n} recall3={hit3}/{n}")
    (D3B / "results.json").write_text(json.dumps({"api": STATS, "configs": report}, ensure_ascii=False, indent=2),
                                      encoding="utf-8")
    print("api:", STATS)

if __name__ == "__main__":
    main()
