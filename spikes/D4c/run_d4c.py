#!/usr/bin/env python3
# D4c：同一批检索结果 + 同一 system prompt，比较 qwen4-max 与 qwen-plus
# 20 题；流式取首字；输出被 1024 截断的题，加"回答不超过 300 字"约束重跑一次。
import json, pathlib, re, subprocess, time, urllib.request, urllib.error

ROOT = pathlib.Path(__file__).resolve().parents[2]
D4C = ROOT / "spikes" / "D4c"
PSQL = ["docker", "exec", "-i", "pg-rag", "psql", "-U", "ragkb", "-d", "ragkb", "-v", "ON_ERROR_STOP=1", "-tA", "-F", "\t"]
MODELS = ["qwen4-max", "qwen-plus"]
SYS = "你只依据给定资料回答；每个结论后用 [doc#seq] 标注来源；资料不足时明确说明缺少什么，不要编造。"
TIMEOUT, RETRIES = 60, 2

def load_env():
    """把 .env 读成字典；不打印任何值。"""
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

def post(url, body, timeout=TIMEOUT):
    """非流式 POST；返回 (code, json, elapsed)。"""
    req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                                 headers={"Authorization": "Bearer " + KEY, "Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return 200, json.loads(r.read().decode()), time.time() - t0
    except urllib.error.HTTPError as e:
        return e.code, None, time.time() - t0
    except Exception:
        return -1, None, time.time() - t0

def call(url, body):
    """带 2 次退避重试的 POST。"""
    for i in range(RETRIES + 1):
        code, data, el = post(url, body)
        if code == 200:
            return data, el
        if i < RETRIES:
            time.sleep(1 if i == 0 else 2)
    return None, el

def embed(text):
    d, _ = call(BASE + "/embeddings", {"model": EMB, "input": [text], "dimensions": 1024})
    return d["data"][0]["embedding"] if d else None

def search(vec, k=20):
    """按余弦距离取 top-k 块；无向量索引，顺序扫描。"""
    lit = "[" + ",".join(f"{x:.7f}" for x in vec) + "]"
    sql = ("SELECT doc_id, seq, replace(content, E'\\t', ' ') FROM chunks "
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
    """用百炼重排取前 n；失败时返回 None，由调用方降级为原顺序。"""
    d, _ = call(ORIGIN + "/api/v1/services/rerank/text-rerank/text-rerank",
                {"model": RR, "input": {"query": q, "documents": [x["content"] for x in docs]},
                 "parameters": {"return_documents": False, "top_n": n}})
    if not d:
        return None
    return [r["index"] for r in (d.get("output") or {}).get("results", [])]

def stream(model, messages, max_tokens=1024):
    """流式生成；返回首字耗时(ttft)、总耗时、usage、正文。"""
    body = {"model": model, "messages": messages, "enable_thinking": False,
            "max_tokens": max_tokens, "temperature": 0.2,
            "stream": True, "stream_options": {"include_usage": True}}
    req = urllib.request.Request(BASE + "/chat/completions", data=json.dumps(body).encode(), method="POST",
                                 headers={"Authorization": "Bearer " + KEY, "Content-Type": "application/json"})
    t0, ttft, usage, text = time.time(), None, {}, []
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as r:
            for raw in r:
                line = raw.decode("utf-8", "replace").strip()
                if not line.startswith("data: "):
                    continue
                data = line[6:]
                if data == "[DONE]":
                    break
                try:
                    d = json.loads(data)
                except Exception:
                    continue
                if d.get("usage"):
                    usage = d["usage"]
                delta = ((d.get("choices") or [{}])[0]).get("delta") or {}
                if delta.get("content"):
                    ttft = ttft or (time.time() - t0)
                    text.append(delta["content"])
    except Exception as e:
        return {"err": repr(e)[:120], "ttft": ttft, "total": time.time() - t0, "usage": usage, "answer": ""}
    return {"err": None, "ttft": ttft, "total": time.time() - t0, "usage": usage, "answer": "".join(text)}

def main():
    qs = json.loads((ROOT / "spikes" / "D2" / "questions.json").read_text(encoding="utf-8"))
    out = []
    for item in qs:
        q = item["q"]
        vec = embed(q)
        pool = search(vec, 20)                      # 检索只做一次，两个模型共用同一批结果
        idx = rerank(q, pool, 3)                    # 重排也一次；失败则降级为原顺序前 3
        top3 = [pool[i] for i in idx] if idx else pool[:3]
        blocks = "\n\n".join(f"[{c['doc']}#{c['seq']}] {c['content']}" for c in top3)
        messages = [{"role": "system", "content": SYS},
                    {"role": "user", "content": f"资料：\n{blocks}\n\n问题：{q}"}]
        for m in MODELS:
            r = stream(m, messages, 1024)
            rerun = False
            if (r["usage"].get("completion_tokens") or 0) >= 1024:
                # 触顶：加长度约束 + 提高上限，重跑一次
                r2 = stream(m, [{"role": "system", "content": SYS + "回答不超过 300 字。"}] + messages[1:], 1536)
                if not r2["err"]:
                    r, rerun = r2, True
            cites = re.findall(r"\[([A-Za-z0-9\-_]+)#(\d+)\]", r["answer"])
            out.append({"q": q, "expected": item["doc"].replace(".md", ""), "model": m,
                        "ttft": round(r["ttft"], 3) if r["ttft"] else None,
                        "total": round(r["total"], 3),
                        "in": r["usage"].get("prompt_tokens"), "out": r["usage"].get("completion_tokens"),
                        "rerun": rerun, "cites": [f"{d}#{s}" for d, s in cites],
                        "top3": [f"{c['doc']}#{c['seq']}" for c in top3],
                        "answer": r["answer"], "err": r["err"]})
            print(f"{m:10s} q={len(out)//2:02d} ttft={out[-1]['ttft']} out={out[-1]['out']} "
                  f"rerun={rerun} err={out[-1]['err']}")
    (D4C / "results.json").write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    print("saved", len(out))

if __name__ == "__main__":
    main()
