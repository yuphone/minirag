#!/usr/bin/env python3
# D3c：50 题（30 单句 + 20 跨段）在两种切块上的召回对比。
# 判命中 = 该题所有事实串都出现在检索结果（top20）或重排结果（top3）的正文里。
import json, pathlib, subprocess, time, urllib.request, urllib.error

ROOT = pathlib.Path(__file__).resolve().parents[2]
D3C = ROOT / "spikes" / "D3c"
PSQL = ["docker", "exec", "-i", "pg-rag", "psql", "-U", "ragkb", "-d", "ragkb",
        "-v", "ON_ERROR_STOP=1", "-tA", "-F", "\t"]      # 只读查询，避免表头与对齐空格
CFGS = [("500/50", "chunks_500"), ("250/25", "chunks_250")]
TIMEOUT, RETRIES = 60, 2


def load_env():
    """读 .env 到字典，不打印任何值。"""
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
STATS = {"calls": 0, "fail": 0}


def post(url, body):
    """单次 POST，返回 (code, json, 耗时)。"""
    req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                                 headers={"Authorization": "Bearer " + KEY,
                                          "Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as r:
            return 200, json.loads(r.read().decode()), time.time() - t0
    except urllib.error.HTTPError as e:
        return e.code, None, time.time() - t0
    except Exception:
        return -1, None, time.time() - t0


def call(url, body):
    """带 2 次退避重试；失败计数用于报告失败率。"""
    for i in range(RETRIES + 1):
        code, data, el = post(url, body)
        STATS["calls"] += 1
        if code == 200:
            return data, el
        if i < RETRIES:
            time.sleep(1 if i == 0 else 2)
    STATS["fail"] += 1
    return None, el


def search(table, vec, k=20):
    """在指定表上按余弦距离取 top-k；该表无向量索引，顺序扫描。"""
    lit = "[" + ",".join(f"{x:.7f}" for x in vec) + "]"
    sql = (f"SELECT doc_id, seq, replace(content, E'\\t', ' ') FROM {table} "
           f"ORDER BY embedding <=> '{lit}' LIMIT {k};")
    p = subprocess.run(PSQL + ["-c", sql], capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode()[:300])
    rows = []
    for line in p.stdout.decode().splitlines():
        parts = line.split("\t")
        if len(parts) >= 3:
            rows.append({"doc": parts[0], "seq": int(parts[1]), "content": parts[2]})
    return rows


def rerank(q, docs, n=3):
    """重排取前 n；失败返回 None，调用方退化为原序前 3。"""
    d, _ = call(ORIGIN + "/api/v1/services/rerank/text-rerank/text-rerank",
                {"model": RR,
                 "input": {"query": q, "documents": [x["content"] for x in docs]},
                 "parameters": {"return_documents": False, "top_n": n}})
    if not d:
        return None
    return [r["index"] for r in (d.get("output") or {}).get("results", [])]


def contains_all(chunks, facts):
    """所有事实串都出现在这批块里才算命中（跨段题要求两条都在）。"""
    blob = "\n".join(c["content"] for c in chunks)
    return all(f in blob for f in facts)


def main():
    items = json.loads((D3C / "questions.json").read_text(encoding="utf-8"))
    report = {}
    for label, table in CFGS:
        rows = []
        t0 = time.time()
        for it in items:
            d, _ = call(BASE + "/embeddings", {"model": EMB, "input": [it["q"]], "dimensions": 1024})
            if not d:
                rows.append({**it, "r20": False, "r3": False, "err": "embed failed"})
                continue
            vec = d["data"][0]["embedding"]
            pool = search(table, vec, 20)
            idx = rerank(it["q"], pool, 3)
            top3 = [pool[i] for i in idx] if idx else pool[:3]
            rows.append({**it, "r20": contains_all(pool, it["facts"]),
                         "r3": contains_all(top3, it["facts"]), "err": None})
        def rate(subset, key):
            """按子集统计命中率；空集返回 0，避免除零。"""
            return round(sum(1 for r in subset if r[key]) / len(subset), 3) if subset else 0.0
        single = [r for r in rows if r["type"] == "single"]
        cross = [r for r in rows if r["type"] == "cross"]
        report[label] = {
            "table": table, "n": len(rows), "elapsed_s": round(time.time() - t0, 1),
            "r20_all": rate(rows, "r20"), "r3_all": rate(rows, "r3"),
            "r20_single": rate(single, "r20"), "r3_single": rate(single, "r3"),
            "r20_cross": rate(cross, "r20"), "r3_cross": rate(cross, "r3"),
            "miss3": [r["id"] for r in rows if not r["r3"]],
            "rows": rows,
        }
        print(f"{label}: r20={report[label]['r20_all']} r3={report[label]['r3_all']} "
              f"(single r3={report[label]['r3_single']} cross r3={report[label]['r3_cross']}) "
              f"miss={report[label]['miss3']}")
    report["api"] = STATS
    (D3C / "results.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print("api:", STATS)


if __name__ == "__main__":
    main()
