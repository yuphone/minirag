#!/usr/bin/env python3
# D2 采集：切块 -> text-embedding-v4（分批 + 重试）-> 写入 pgvector chunks
# Spike 工具脚本，不进产品代码；Key 只从 .env 读，不打印。
import json, pathlib, subprocess, time, urllib.request, urllib.error

ROOT = pathlib.Path(__file__).resolve().parents[2]
D2 = ROOT / "spikes" / "D2"
CORPUS = D2 / "corpus"
CHUNK, OVERLAP = 250, 25     # 语料篇均约 435 字，500 字块切不开，本期用 250
PSQL_BASE = ["docker", "exec", "-i", "pg-rag", "psql", "-U", "ragkb", "-d", "ragkb", "-v", "ON_ERROR_STOP=1"]

def load_env():
    """把仓库根目录的 .env 读成字典；只做键值切分与去引号，不打印任何值。"""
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

def post(url, body, timeout=90):
    """单次 POST；返回 (http_code, json|None, 耗时秒, 错误摘要|None)，异常一律转成返回值。"""
    req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                                 headers={"Authorization": "Bearer " + KEY, "Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, json.loads(r.read().decode()), time.time() - t0, None
    except urllib.error.HTTPError as e:
        return e.code, None, time.time() - t0, e.read().decode()[:200]
    except Exception as e:
        return -1, None, time.time() - t0, repr(e)[:200]

def embed(texts, n):
    """只发前 n 条文本，返回恰好 n 个 1024 维向量与本次 usage.token；失败时返回错误描述。"""
    """只发前 n 条，返回恰好 n 个向量。"""
    code, data, el, err = post(BASE + "/embeddings",
                               {"model": EMB, "input": texts[:n], "dimensions": 1024})
    if code == 200:
        toks = (data.get("usage") or {}).get("total_tokens") or 0
        return [d["embedding"] for d in data["data"]], toks, el, None
    return None, 0, el, f"http={code} {err}"

def probe_limit(texts):
    """按 25/10/5/1 逐档试探批量上限：整批成功才算该档可用，返回 (上限, 试探记录)。"""
    tried = []
    for n in (25, 10, 5, 1):
        if len(texts) < n:
            continue
        _, _, _, err = embed(texts, n)
        tried.append({"n": n, "ok": err is None, "err": err})
        if err is None:
            return n, tried
    return 1, tried

def psql(sql, stdin=None):
    """执行任意 SQL 或 COPY 语句；stdin 用于 COPY 数据。失败抛异常，避免静默丢数据。"""
    p = subprocess.run(PSQL_BASE + ["-c", sql], input=(stdin or "").encode(), capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode()[:400])
    return p.stdout.decode()

def psql_t(sql):
    """只取单值的查询（-tAc）：用于 count(*) 这类不需要表头的结果。"""
    p = subprocess.run(PSQL_BASE[:-2] + ["-tAc", sql], capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode()[:400])
    return p.stdout.decode().strip()

def cut(text):
    """按固定字符数切块并保留重叠；中文按字符切，不按字节，避免截断多字节字符。"""
    out, i = [], 0
    while i < len(text):
        out.append(text[i:i + CHUNK])
        if i + CHUNK >= len(text):
            break
        i += CHUNK - OVERLAP
    return out

def main():
    """全量采集：读语料 -> 探批量 -> 建表 -> 逐篇嵌入 -> COPY 入库 -> 写指标。

    指标写入 spikes/D2/metrics.json（每篇的字符数、块数、token、耗时、调用次数、错误）。
    """
    files = sorted(CORPUS.glob("*.md"))
    doc_chunks = []
    for f in files:
        text = f.read_text(encoding="utf-8")
        doc_chunks.append((f, text, cut(text)))
    all_texts = [c for _, _, cs in doc_chunks for c in cs]
    print(f"docs={len(doc_chunks)} chunks={len(all_texts)} chunk={CHUNK} overlap={OVERLAP}")

    limit, tried = probe_limit(all_texts)
    print("batch_probe:", json.dumps(tried, ensure_ascii=False), "=> limit", limit)

    psql("DROP TABLE IF EXISTS chunks;")
    psql("""CREATE TABLE chunks (
              id bigserial PRIMARY KEY, doc_id text NOT NULL, seq int NOT NULL,
              content text NOT NULL, embedding vector(1024) NOT NULL,
              UNIQUE (doc_id, seq));""")

    rows, stats, used_sizes, calls, fails = [], [], {}, 0, 0
    for f, text, chunks in doc_chunks:
        t0 = time.time()
        vecs, toks, el, errs, doc_calls = [], 0, 0.0, [], 0
        for i in range(0, len(chunks), limit):
            part = chunks[i:i + limit]
            v, tk, t_el, err = embed(part, len(part))
            doc_calls += 1
            el += t_el
            if err:                                  # 失败重试一次（拆半）
                v, tk, t_el, err = embed(part, max(1, len(part) // 2))
                el += t_el
                doc_calls += 1
            if err:
                errs.append(f"batch@{i}: {err}")
                fails += 1
                break
            used_sizes[len(part)] = used_sizes.get(len(part), 0) + 1
            calls += 1
            toks += tk
            vecs.extend(v)
        if errs and len(vecs) != len(chunks):
            stats.append({"doc": f.name, "chars": len(text), "chunks": len(chunks),
                          "embedded": len(vecs), "tokens": toks,
                          "elapsed_s": round(time.time() - t0, 2), "calls": doc_calls, "errors": errs})
            continue
        for idx, (c, v) in enumerate(zip(chunks, vecs)):
            clean = c.replace("\t", " ").replace("\n", " ")
            rows.append(f"{f.stem}\t{idx}\t{clean}\t[" + ",".join(f"{x:.7f}" for x in v) + "]")
        stats.append({"doc": f.name, "chars": len(text), "chunks": len(chunks),
                      "embedded": len(vecs), "tokens": toks,
                      "elapsed_s": round(time.time() - t0, 2), "calls": doc_calls, "errors": errs})

    if rows:
        psql("\\copy chunks(doc_id,seq,content,embedding) FROM pstdin WITH (FORMAT text)", "\n".join(rows) + "\n")

    n = psql_t("SELECT count(*) FROM chunks;")
    distinct = psql_t("SELECT count(DISTINCT doc_id) FROM chunks;")
    data = {"chunk": CHUNK, "overlap": OVERLAP, "embedding_model": EMB,
            "batch_probe": tried, "batch_limit": limit, "batch_sizes_used": used_sizes,
            "api_calls": calls, "failed_batches": fails,
            "rows": int(n), "docs_in_db": int(distinct), "docs": stats}
    (D2 / "metrics.json").write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")

    chars = sum(d["chars"] for d in stats)
    tokens = sum(d["tokens"] for d in stats)
    print(f"rows={n} docs={distinct} chars={chars} tokens={tokens} calls={calls} failed={fails}")
    print("chunks/doc(sample):", {d["doc"]: d["chunks"] for d in stats[:5]})
    for b in [d for d in stats if d["errors"]][:3]:
        print("  !", b["doc"], b["errors"])

if __name__ == "__main__":
    main()
