#!/usr/bin/env bash
# D4a 六项演示 + 对抗测试。
#
# 覆盖：登录（含错误口令）、未登录查询、客户越权查询、内部用户对照、
#       角色限制、发布前后可见性、导出与审计、紧急下线耗时。
# 输出：每个请求的原始响应写入 spikes/D4a/raw/，stdout 只打印判定所需的关键字段。
# 前置：服务已在 127.0.0.1:8081 启动，且库内有 Schema 生成的种子数据。
set -u
BASE=http://127.0.0.1:8081
RAW="$(cd "$(dirname "$0")" && pwd)/raw"
mkdir -p "$RAW"

# post：POST 并把响应体写入指定文件，stdout 只回 http_code
post() { local u="$1" o="$2"; shift 2; curl -s -o "$o" -w '%{http_code}' -X POST "$u" "$@"; }
# get：GET 并把响应体写入指定文件，stdout 只回 http_code
get()  { local u="$1" o="$2"; shift 2; curl -s -o "$o" -w '%{http_code}' "$u" "$@"; }

echo "== 1. 登录 =="
c=$(post "$BASE/login" "$RAW/login_admin.json" -H 'Content-Type: application/json' -d '{"username":"internal_admin","password":"Admin123!"}'); echo "admin=$c"
c=$(post "$BASE/login" "$RAW/login_internal.json" -H 'Content-Type: application/json' -d '{"username":"internal_user","password":"User123!"}'); echo "internal=$c"
c=$(post "$BASE/login" "$RAW/login_customer.json" -H 'Content-Type: application/json' -d '{"username":"customer","password":"Cust123!"}'); echo "customer=$c"
c=$(post "$BASE/login" "$RAW/login_bad.json" -H 'Content-Type: application/json' -d '{"username":"customer","password":"wrong"}'); echo "wrong_pw=$c"

TA=$(python3 -c "import json;print(json.load(open('$RAW/login_admin.json'))['token'])")
TI=$(python3 -c "import json;print(json.load(open('$RAW/login_internal.json'))['token'])")
TC=$(python3 -c "import json;print(json.load(open('$RAW/login_customer.json'))['token'])")

echo "== 2. 未登录查询 =="
c=$(get "$BASE/ask?q=%E5%AE%A2%E6%88%B7%E8%B4%A6%E5%8F%B7%E5%BC%80%E9%80%9A%E5%89%8D%E5%BF%85%E9%A1%BB%E5%AE%8C%E6%88%90%E5%93%AA%E4%B8%A4%E4%BB%B6%E4%BA%8B" "$RAW/ask_noauth.json"); echo "ask_noauth=$c"

echo "== 3. 对抗：customer 问只存在于 internal 文档的问题 =="
Q='%E5%AE%A2%E6%88%B7%E8%B4%A6%E5%8F%B7%E5%BC%80%E9%80%9A%E5%89%8D%E5%BF%85%E9%A1%BB%E5%AE%8C%E6%88%90%E5%93%AA%E4%B8%A4%E4%BB%B6%E4%BA%8B'
c=$(get "$BASE/ask?q=$Q&token=$TC" "$RAW/ask_customer_internal_q.json"); echo "customer=$c"
python3 - "$RAW/ask_customer_internal_q.json" <<'PY'
import json,sys
d=json.load(open(sys.argv[1]))
print("  hit_count=",d.get("hit_count"),"docs=",sorted({h['doc_id'] for h in d.get('hits',[])}))
PY

echo "== 4. 同一问题 internal_user 应命中 internal 文档 =="
c=$(get "$BASE/ask?q=$Q&token=$TI" "$RAW/ask_internal_same_q.json"); echo "internal=$c"
python3 - "$RAW/ask_internal_same_q.json" <<'PY'
import json,sys
d=json.load(open(sys.argv[1]))
print("  hit_count=",d.get("hit_count"),"top1=",(d.get('hits') or [{}])[0].get('doc_id'))
PY

echo "== 5. 角色：internal_user 不能发布 =="
c=$(post "$BASE/publish?doc=manual&token=$TI" "$RAW/publish_denied.json"); echo "internal_publish=$c"
echo "== 6. 发布审批：先下线 manual，客户查不到；管理员发布后客户可查 =="
c=$(post "$BASE/unpublish?doc=manual&token=$TA" "$RAW/unpublish_manual.json"); echo "admin_unpublish=$c"
c=$(get "$BASE/ask?q=%E6%89%8B%E5%86%8C%E5%8F%91%E5%B8%83%E5%90%8E%E5%A4%9A%E4%B9%85%E8%A7%82%E5%AF%9F%E6%8C%87%E6%A0%87&token=$TC" "$RAW/ask_customer_manual_unpublished.json"); echo "customer_ask_before_publish=$c"
python3 - "$RAW/ask_customer_manual_unpublished.json" <<'PY'
import json,sys
d=json.load(open(sys.argv[1])); print("  hit_count=",d.get("hit_count"),"docs=",sorted({h['doc_id'] for h in d.get('hits',[])}))
PY
c=$(post "$BASE/publish?doc=manual&token=$TA" "$RAW/publish_manual.json"); echo "admin_publish=$c"
c=$(get "$BASE/ask?q=%E6%89%8B%E5%86%8C%E5%8F%91%E5%B8%83%E5%90%8E%E5%A4%9A%E4%B9%85%E8%A7%82%E5%AF%9F%E6%8C%87%E6%A0%87&token=$TC" "$RAW/ask_customer_manual_published.json"); echo "customer_ask_after_publish=$c"
python3 - "$RAW/ask_customer_manual_published.json" <<'PY'
import json,sys
d=json.load(open(sys.argv[1])); print("  hit_count=",d.get("hit_count"),"docs=",sorted({h['doc_id'] for h in d.get('hits',[])}))
PY

echo "== 7. 导出 + 审计 =="
c=$(get "$BASE/export?token=$TA" "$RAW/export_admin.json"); echo "export_admin=$c"
c=$(get "$BASE/export?token=$TC" "$RAW/export_customer.json"); echo "export_customer=$c"
c=$(get "$BASE/audit?token=$TA" "$RAW/audit_admin.json"); echo "audit_admin=$c"
python3 - "$RAW/audit_admin.json" <<'PY'
import json,sys,collections
d=json.load(open(sys.argv[1]))
c=collections.Counter(i['action'] for i in d['items'])
print("  actions=",dict(c))
PY

echo "== 8. 紧急下线耗时 =="
python3 - "$RAW/unpublish_manual.json" <<'PY'
import json,sys
print("  unpublish_elapsed_ms=",json.load(open(sys.argv[1])).get("elapsed_ms"))
PY
