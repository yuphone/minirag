#!/usr/bin/env python3
# 引用校验（citation guard）实现与 20 题回归。
# 规则：抽取 [doc#seq] -> 白名单=本次 top-k -> 越界则带"只允许引用以下片段"重答一次 -> 仍越界则拒答。
# 仅用于 Spike；对外默认模型为 qwen-plus（见 ADR §10.4）。
import json, pathlib, re, subprocess, time, urllib.request, urllib.error

ROOT = pathlib.Path(__file__).resolve().parents[2]     # 仓库根，用于读 .env 与语料题目
OUT = ROOT / "spikes" / "citation-guard"               # 本 Spike 的输出目录
if not OUT.exists():
    OUT.mkdir(parents=True)
PSQL = ["docker", "exec", "-i", "pg-rag", "psql", "-U", "ragkb", "-d", "ragkb",
        "-v", "ON_ERROR_STOP=1", "-tA", "-F", "\t"]     # 只读查询：无表头、制表符分隔
MODEL = "qwen-plus"                                     # 对外默认模型
SYS = "你只依据给定资料回答；每个结论后用 [doc#seq] 标注来源；资料不足时明确说明缺少什么，不要编造。"
CITE_RE = re.compile(r"\[([A-Za-z0-9\-_]+)#(\d+)\]")     # 合规引用格式：[doc_id#seq]
LOOSE_RE = re.compile(r"\[[^\[\]]*#[^\[\]]*\]")         # 宽松匹配：用于识别"像引用但格式错"的片段
TIMEOUT, RETRIES = 60, 2


def load_env():
    """把 .env 读成字典；不打印、不落盘任何密钥。"""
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
ORIGIN = "/".join(BASE.split("/")[:3])                  # 原生接口需要 scheme://host


def post(url, body, timeout=TIMEOUT):
    """非流式 POST；返回 (http_code, json, 耗时秒)。异常一律转成 code，不向上抛。"""
    req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                                 headers={"Authorization": "Bearer " + KEY,
                                          "Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return 200, json.loads(r.read().decode()), time.time() - t0
    except urllib.error.HTTPError as e:
        return e.code, None, time.time() - t0
    except Exception:
        return -1, None, time.time() - t0


def call(url, body):
    """带 2 次退避重试（1s、2s）的 POST；全失败返回 (None, 最后一次耗时)。"""
    el = 0.0
    for i in range(RETRIES + 1):
        code, data, el = post(url, body)
        if code == 200:
            return data, el
        if i < RETRIES:
            time.sleep(1 if i == 0 else 2)
    return None, el


def embed(text):
    """取单条文本的 1024 维向量；失败返回 None，由调用方跳过该题。"""
    d, _ = call(BASE + "/embeddings", {"model": EMB, "input": [text], "dimensions": 1024})
    return d["data"][0]["embedding"] if d else None


def search(vec, k=20):
    """按余弦距离检索 top-k 块；小语料阶段无向量索引，走顺序扫描。"""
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
    """重排取前 n；失败返回 None，调用方退化为检索原序前 3。"""
    d, _ = call(ORIGIN + "/api/v1/services/rerank/text-rerank/text-rerank",
                {"model": RR,
                 "input": {"query": q, "documents": [x["content"] for x in docs]},
                 "parameters": {"return_documents": False, "top_n": n}})
    if not d:
        return None
    return [r["index"] for r in (d.get("output") or {}).get("results", [])]


def generate(messages, max_tokens=1024):
    """生成回答；返回 (文本, 耗时)。未做流式：这里只关心总耗时与内容。"""
    d, el = call(BASE + "/chat/completions",
                 {"model": MODEL, "messages": messages, "enable_thinking": False,
                  "max_tokens": max_tokens, "temperature": 0.2})
    if not d:
        return None, el
    return d["choices"][0]["message"].get("content", ""), el


def extract(answer):
    """抽取引用：合规格式按 (doc, seq) 返回；宽松匹配里不符合格式的记为 malformed。

    返回 (cites, malformed)：
      cites     —— [(doc, seq)] 仅包含 [doc#seq] 形式
      malformed —— 形如 [doc#sla#0, ...] 这类含 # 但不是标准格式的原文片段
    """
    cites = [(d, int(s)) for d, s in CITE_RE.findall(answer or "")]
    loose = LOOSE_RE.findall(answer or "")
    malformed = [x for x in loose if not CITE_RE.fullmatch(x)]
    return cites, malformed


def check(answer, whitelist):
    """校验一次回答：越界的合规引用 + 格式错误片段，任一非空即视为不通过。"""
    cites, malformed = extract(answer)
    bad = [f"{d}#{s}" for d, s in cites if f"{d}#{s}" not in whitelist]
    return bad, malformed, cites


def guarded(q, ctx, whitelist):
    """执行一次"生成 -> 校验 -> 重答一次 -> 拒答"的受控流程，返回全过程指标。

    返回字段：
      answer/attempts/intercepted/retried/refused/fabricated/extra_s/first_s/total_s
    """
    blocks = "\n\n".join(f"[{c['doc']}#{c['seq']}] {c['content']}" for c in ctx)
    base_msgs = [{"role": "system", "content": SYS},
                 {"role": "user", "content": f"资料：\n{blocks}\n\n问题：{q}"}]

    ans1, t1 = generate(base_msgs)
    if ans1 is None:
        return {"answer": None, "attempts": 0, "intercepted": False, "retried": False,
                "refused": True, "fabricated": 0, "malformed": 0, "extra_s": 0,
                "first_s": round(t1, 3), "total_s": round(t1, 3)}
    bad, malformed, _ = check(ans1, whitelist)
    if not bad and not malformed:
        return {"answer": ans1, "attempts": 1, "intercepted": False, "retried": False,
                "refused": False, "fabricated": 0, "malformed": 0, "extra_s": 0,
                "first_s": round(t1, 3), "total_s": round(t1, 3)}

    # 第一次越界：把白名单写进提示，明令只许引用这些片段
    ids = "、".join(sorted(whitelist))
    retry_sys = SYS + f"只允许引用以下片段：{ids}。不得引用列表之外的 id，不得自造 id。"
    ans2, t2 = generate([{"role": "system", "content": retry_sys}] + base_msgs[1:])
    if ans2 is not None:
        bad2, malformed2, _ = check(ans2, whitelist)
        if not bad2 and not malformed2:
            return {"answer": ans2, "attempts": 2, "intercepted": True, "retried": True,
                    "refused": False, "fabricated": 0, "malformed": 0,
                    "extra_s": round(t2, 3), "first_s": round(t1, 3),
                    "total_s": round(t1 + t2, 3)}
        # 重答仍越界：拒答，并只返回白名单引用，避免把伪造 id 给到用户
        return {"answer": "无法在引用可核对的范围内作答。可参考片段：" + ids,
                "attempts": 2, "intercepted": True, "retried": True, "refused": True,
                "fabricated": len(bad2), "malformed": len(malformed2),
                "extra_s": round(t2, 3), "first_s": round(t1, 3),
                "total_s": round(t1 + t2, 3)}

    return {"answer": "无法在引用可核对的范围内作答。可参考片段：" + ids,
            "attempts": 1, "intercepted": True, "retried": False, "refused": True,
            "fabricated": len(bad), "malformed": len(malformed),
            "extra_s": 0, "first_s": round(t1, 3), "total_s": round(t1, 3)}


def main():
    """跑 20 题回归；统计拦截率、重答率、额外延迟、最终拒答率、残留伪造引用。"""
    qs = json.loads((ROOT / "spikes" / "D2" / "questions.json").read_text(encoding="utf-8"))
    rows = []
    for i, item in enumerate(qs, 1):
        vec = embed(item["q"])
        pool = search(vec, 20)
        idx = rerank(item["q"], pool, 3)
        ctx = [pool[j] for j in idx] if idx else pool[:3]
        wl = {f"{c['doc']}#{c['seq']}" for c in ctx}
        r = guarded(item["q"], ctx, wl)
        r.update({"i": i, "q": item["q"], "whitelist": sorted(wl)})
        rows.append(r)
        print(f"{i:02d} intercepted={r['intercepted']} retried={r['retried']} "
              f"refused={r['refused']} fab={r['fabricated']} mal={r['malformed']} "
              f"first={r['first_s']} total={r['total_s']}")

    n = len(rows)
    summary = {
        "model": MODEL,
        "n": n,
        "intercepted": sum(1 for r in rows if r["intercepted"]),
        "intercept_rate": round(sum(1 for r in rows if r["intercepted"]) / n, 3),
        "retried": sum(1 for r in rows if r["retried"]),
        "retry_rate": round(sum(1 for r in rows if r["retried"]) / n, 3),
        "refused": sum(1 for r in rows if r["refused"]),
        "refuse_rate": round(sum(1 for r in rows if r["refused"]) / n, 3),
        "fabricated_total": sum(r["fabricated"] for r in rows),
        "malformed_total": sum(r["malformed"] for r in rows),
        "extra_s_total": round(sum(r["extra_s"] for r in rows), 2),
        "extra_s_avg_on_retry": round(
            sum(r["extra_s"] for r in rows if r["retried"]) / max(1, sum(1 for r in rows if r["retried"])), 2),
        "first_s_avg": round(sum(r["first_s"] for r in rows) / n, 2),
        "total_s_avg": round(sum(r["total_s"] for r in rows) / n, 2),
    }
    (OUT / "results.json").write_text(json.dumps({"summary": summary, "rows": rows},
                                                 ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
