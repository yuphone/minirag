#!/usr/bin/env python3
"""批量上传真实语料并授权：上传 -> 轮询 ready -> 调授权 API -> 写本地 manifest。

用法：
  PILOT_ADMIN_PASSWORD='...' python3 eval/upload_corpus.py \
      --dir data/real-corpus --grant pilot_internal,pilot_admin --limit 5

只依赖标准库；复用 eval/run_eval.py 的登录客户端与 .env 读取。
真实文档留在 data/（已被 .gitignore 忽略），manifest 也只写本地。
"""
import argparse
import csv
import json
import os
import sys
import time
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from run_eval import Client, env, load_env  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent
MAX_BYTES = 2 * 1024 * 1024


def upload_one(client, path, visibility):
    """multipart 上传单个文件；文件名按 UTF-8 写进 body，避免 header 编码问题。"""
    boundary = "----ragkb" + uuid.uuid4().hex
    head = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="visibility"\r\n\r\n{visibility}\r\n'
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="file"; filename="{path.name}"\r\n'
        "Content-Type: text/plain; charset=utf-8\r\n\r\n"
    ).encode("utf-8")
    body = head + path.read_bytes() + f"\r\n--{boundary}--\r\n".encode("utf-8")
    req = urllib.request.Request(
        client.base + "/api/v1/documents",
        data=body,
        method="POST",
        headers={
            "Content-Type": f"multipart/form-data; boundary={boundary}",
            "X-XSRF-TOKEN": client.cookie("XSRF-TOKEN"),
        })
    with client.opener.open(req, timeout=120) as resp:
        return resp.status, json.loads(resp.read().decode("utf-8"))


def list_items(client):
    """拉一次资料列表；admin 能看到全部。"""
    status, body = client.json("/api/v1/documents")
    return body.get("items", []) if status == 200 else []


def wait_all_ready(client, records, timeout_s=600):
    """批量等待：每轮只拉一次列表，按 docId 更新状态，避免逐份轮询打爆接口。"""
    pending = {r["docId"]: r for r in records
               if r["docId"] and r["status"] not in ("ready", "failed")}
    deadline = time.time() + timeout_s
    last_report = 0
    while pending and time.time() < deadline:
        statuses = {i.get("doc_id"): i.get("status") for i in list_items(client)}
        done = []
        for doc_id, rec in pending.items():
            state = statuses.get(doc_id)
            if state in ("ready", "failed"):
                rec["status"] = state
                done.append(doc_id)
        for doc_id in done:
            pending.pop(doc_id)
        if pending and time.time() - last_report >= 10:
            print(f"  等待入库：剩余 {len(pending)} 份")
            last_report = time.time()
        if pending:
            time.sleep(1)
    for rec in pending.values():
        rec["status"] = "timeout"


def grant_acl(client, doc_id, usernames):
    """调用授权 API；返回 (granted, already, unknown)。"""
    path = "/api/v1/documents/" + urllib.parse.quote(doc_id, safe="") + "/acl/grant"
    status, body = client.json(path, {"usernames": usernames}, "POST")
    if status != 200:
        raise SystemExit(f"授权失败 HTTP {status}: {body}")
    return body.get("granted", []), body.get("already", []), body.get("unknown", [])


def manifest_writer(path):
    """打开 manifest 追加写入；新文件先写表头。"""
    path.parent.mkdir(parents=True, exist_ok=True)
    new = not path.exists() or path.stat().st_size == 0
    fh = path.open("a", encoding="utf-8", newline="")
    writer = csv.DictWriter(fh, fieldnames=[
        "file", "docId", "visibility", "status", "granted", "already", "unknown"])
    if new:
        writer.writeheader()
    return fh, writer


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", default=str(ROOT / "data" / "real-corpus"))
    ap.add_argument("--ext", default=".txt,.md")
    ap.add_argument("--match", default="", help="只传文件名包含该子串的文件")
    ap.add_argument("--limit", type=int, default=0, help="最多传多少份，0 表示不限")
    ap.add_argument("--visibility", default="internal", choices=["internal", "external"])
    ap.add_argument("--grant", default="", help="授权用户名，逗号分隔")
    ap.add_argument("--manifest", default=str(ROOT / "data" / "real-corpus" / "manifest.csv"))
    ap.add_argument("--base-url", default=os.environ.get("EVAL_BASE_URL", "http://127.0.0.1:8080"))
    ap.add_argument("--user", default=os.environ.get("PILOT_ADMIN_USER", "pilot_admin"))
    ap.add_argument("--password", default="")
    ap.add_argument("--timeout", type=int, default=600, help="等待整批入库完成的秒数")
    ap.add_argument("--no-wait", action="store_true", help="只上传/授权，不等待 ready")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()
    load_env()

    password = args.password or env("PILOT_ADMIN_PASSWORD") or env("EVAL_ADMIN_PASSWORD")
    if not password:
        raise SystemExit("缺少管理员口令：--password 或 PILOT_ADMIN_PASSWORD/EVAL_ADMIN_PASSWORD")
    users = [u.strip() for u in args.grant.replace("，", ",").split(",") if u.strip()]
    exts = {e.strip().lower() for e in args.ext.split(",") if e.strip()}
    if not users:
        print("警告：未指定 --grant，入库后只有上传者可见；试点批量入库请显式授权。")

    files = [p for p in sorted(Path(args.dir).iterdir())
             if p.is_file() and p.suffix.lower() in exts and args.match in p.name]
    if args.limit:
        files = files[:args.limit]
    if not files:
        raise SystemExit("没有匹配的文件")
    print(f"待上传 {len(files)} 份；visibility={args.visibility}；授权={users or '无'}")
    if args.dry_run:
        for f in files:
            print("  -", f.name)
        return

    client = Client(args.base_url)
    login = client.login(args.user, password)
    if login.get("mustChangePassword"):
        raise SystemExit("该账号必须先改密，批量脚本不会替你改；请先用 UI 改密")

    # 先全部上传并授权，再统一等 ready：避免 400 份逐份等待把时间拉长
    records = []
    for index, path in enumerate(files, 1):
        size = path.stat().st_size
        if size > MAX_BYTES:
            print(f"[{index}/{len(files)}] {path.name} 跳过：{size} 字节 > 2MB")
            continue
        try:
            status, body = upload_one(client, path, args.visibility)
        except Exception as e:  # 单个失败不中断整批
            print(f"[{index}/{len(files)}] {path.name} 上传失败：{type(e).__name__} {e}")
            continue
        if status not in (200, 201) or not body.get("docId"):
            print(f"[{index}/{len(files)}] {path.name} 未收下 HTTP {status}：{body}")
            continue
        doc_id = body["docId"]
        granted = already = unknown = []
        if users:
            granted, already, unknown = grant_acl(client, doc_id, users)
        records.append({
            "file": path.name, "docId": doc_id, "visibility": args.visibility,
            "status": body.get("status", "pending"), "granted": ",".join(granted),
            "already": ",".join(already), "unknown": ",".join(unknown)})
        print(f"[{index}/{len(files)}] {path.name} -> {doc_id}"
              + ("（重复复用）" if body.get("duplicate") else "")
              + ("；已授权" if users else "")
              + (f"；未知 {','.join(unknown)}" if unknown else ""))

    if not args.no_wait and records:
        print(f"等待 {len(records)} 份入库（最多 {args.timeout}s）…")
        wait_all_ready(client, records, args.timeout)

    fh, writer = manifest_writer(Path(args.manifest))
    try:
        for rec in records:
            writer.writerow(rec)
    finally:
        fh.close()

    uploaded = len(records)
    ready = sum(1 for r in records if r["status"] == "ready")
    failed = sum(1 for r in records if r["status"] == "failed")
    timeout = sum(1 for r in records if r["status"] == "timeout")
    print(f"完成：收下 {uploaded}，ready {ready}，failed {failed}，timeout {timeout}")
    print(f"manifest：{args.manifest}")
    if failed or timeout:
        sys.exit(1)


if __name__ == "__main__":
    main()
