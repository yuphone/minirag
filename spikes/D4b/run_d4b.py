#!/usr/bin/env python3
# D4b：streaming 下 qwen4-max vs qwen-plus 的 TTFT / 总耗时 / token
# 单用户、本机；非 20 并发、非 2C2G。同一 prompt、同一参数。
import json, pathlib, statistics, time, urllib.request, urllib.error

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT = ROOT / "spikes" / "D4b"
MODELS = [("qwen4-max", "qwen4-max"), ("qwen-plus", "qwen-plus")]

E = {}
for line in (ROOT / ".env").read_text(encoding="utf-8").splitlines():
    line = line.strip()
    if line and not line.startswith("#") and "=" in line:
        k, v = line.split("=", 1)
        E[k.strip()] = v.strip().strip('"').strip("'")
BASE, KEY = E["BAILIAN_BASE_URL"].rstrip("/"), E["BAILIAN_API_KEY"]

qs = [x["q"] for x in json.loads((ROOT / "spikes" / "D2" / "questions.json").read_text(encoding="utf-8"))]

def stream(model, prompt, timeout=60):
    """流式生成：记录首字耗时、总耗时与 usage；失败返回 err 字段而不是抛异常。"""
    body = {"model": model, "messages": [{"role": "user", "content": prompt}],
            "enable_thinking": False, "max_tokens": 1024, "temperature": 0.2,
            "stream": True, "stream_options": {"include_usage": True}}
    req = urllib.request.Request(BASE + "/chat/completions", data=json.dumps(body).encode(), method="POST",
                                 headers={"Authorization": "Bearer " + KEY, "Content-Type": "application/json"})
    t0 = time.time()
    ttft, usage, text, err = None, {}, [], None
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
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
                ch = (d.get("choices") or [{}])[0]
                delta = ch.get("delta") or {}
                if delta.get("content"):
                    if ttft is None:
                        ttft = time.time() - t0
                    text.append(delta["content"])
    except Exception as e:
        err = repr(e)[:120]
    return {"ttft": ttft, "total": time.time() - t0, "usage": usage,
            "chars": len("".join(text)), "err": err}

def p(vals, q):
    """取分位数（最近秩法）；空列表返回 0，避免除零。"""
    if not vals:
        return 0
    vals = sorted(vals)
    idx = min(len(vals) - 1, max(0, int(round(q * (len(vals) - 1)))))
    return round(vals[idx], 3)

def main():
    """两型号各跑 20 题，汇总 TTFT/总耗时/token 并写 results.json。"""
    report = {}
    for label, model in MODELS:
        rows = []
        for q in qs:
            r = stream(model, q)
            r["q"] = q
            rows.append(r)
            print(f"{label} ttft={r['ttft'] and round(r['ttft'],3)} total={round(r['total'],3)} "
                  f"in={r['usage'].get('prompt_tokens')} out={r['usage'].get('completion_tokens')} err={r['err']}")
        ok = [r for r in rows if r["err"] is None and r["ttft"] is not None]
        errs = [r for r in rows if r["err"] is not None or r["ttft"] is None]
        ins = [r["usage"].get("prompt_tokens", 0) for r in ok]
        outs = [r["usage"].get("completion_tokens", 0) for r in ok]
        report[label] = {
            "model": model, "n": len(rows), "ok": len(ok), "failed": len(errs),
            "ttft_p50": p([r["ttft"] for r in ok], 0.50),
            "ttft_p95": p([r["ttft"] for r in ok], 0.95),
            "total_p50": p([r["total"] for r in ok], 0.50),
            "total_p95": p([r["total"] for r in ok], 0.95),
            "in_tokens_avg": round(statistics.mean(ins), 1) if ins else 0,
            "out_tokens_avg": round(statistics.mean(outs), 1) if outs else 0,
            "rows": [{"q": r["q"], "ttft": r["ttft"] and round(r["ttft"], 3),
                      "total": round(r["total"], 3), "in": r["usage"].get("prompt_tokens"),
                      "out": r["usage"].get("completion_tokens"), "err": r["err"]} for r in rows],
        }
        print(f"--- {label}: ok={len(ok)}/{len(rows)} ttft_p50={report[label]['ttft_p50']} "
              f"ttft_p95={report[label]['ttft_p95']} total_p50={report[label]['total_p50']}")
    (OUT / "results.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

if __name__ == "__main__":
    main()
