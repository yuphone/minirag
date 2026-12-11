#!/usr/bin/env bash
# D1b 百炼连通性探测：生成 / 嵌入 / 重排各一次。
#
# 设计约束：
# - 只把 .env 的键值读进环境变量，不打印 Key、不落日志；
# - 先生成、再嵌入、再重排；兼容接口失败时自动回退原生接口；
# - 失败只输出 http_code 与截断后的原始错误，不猜测原因。
#
# 用法：bash spikes/d1-probe.sh
set -u

cd "$(dirname "$0")/.." || exit 1
[ -f .env ] || { echo "缺少 .env"; exit 1; }
set -a
# shellcheck disable=SC1091
. ./.env
set +a

: "${BAILIAN_API_KEY:?BAILIAN_API_KEY 为空}"
: "${BAILIAN_BASE_URL:?BAILIAN_BASE_URL 为空}"
LLM_MODEL_ID="${LLM_MODEL_ID:-qwen4-max}"
EMBEDDING_MODEL_ID="${EMBEDDING_MODEL_ID:-text-embedding-v4}"
RERANK_MODEL_ID="${RERANK_MODEL_ID:-gte-rerank-v2}"

BASE="${BAILIAN_BASE_URL%/}"
ORIGIN="$(printf '%s' "$BASE" | awk -F/ '{print $1"//"$3}')"

# show：解析响应文件，打印 model、token 或向量维度等关键字段
show() { # label file code time
  python3 - "$1" "$2" "$3" "$4" <<'PY'
import json,sys
label,path,code,t=sys.argv[1:5]
try:
    d=json.load(open(path))
except Exception as e:
    print(f"{label}: http={code} time={t}s 解析失败: {e}"); sys.exit()
model=d.get("model") or (d.get("output") or {}).get("model") or "-"
u=d.get("usage") or (d.get("output") or {}).get("usage") or {}
if u:
    print(f"{label}: http={code} time={t}s model={model} in={u.get('input_tokens',u.get('prompt_tokens','?'))} out={u.get('output_tokens',u.get('completion_tokens','?'))}")
else:
    data=d.get("data") or []
    dims=len(data[0].get("embedding") or []) if data and isinstance(data[0],dict) else 0
    res=(d.get("output") or {}).get("results") or []
    print(f"{label}: http={code} time={t}s model={model} dims={dims} results={len(res)}")
PY
}

# call：发一次请求并调用 show 输出；同时把临时文件与 http_code 留给调用方判断
call() { # label url json
  local label="$1" url="$2" data="$3" tmp; tmp="$(mktemp)"
  local out code tm
  out=$(curl -s -o "$tmp" -w '%{http_code} %{time_total}' --max-time 40 \
        -H "Authorization: Bearer $BAILIAN_API_KEY" -H 'Content-Type: application/json' \
        -d "$data" "$url")
  code="${out%% *}"; tm="${out##* }"
  show "$label" "$tmp" "$code" "$tm"
  echo "$code" > "$tmp.code"
  LAST_TMP="$tmp"; LAST_CODE="$code"
}

echo "== 生成 =="
call "生成(compatible)" "$BASE/chat/completions" \
  "{\"model\":\"$LLM_MODEL_ID\",\"messages\":[{\"role\":\"user\",\"content\":\"用一句话说明什么是知识库\"}],\"max_tokens\":64}"
if [ "$LAST_CODE" != "200" ]; then
  call "生成(native)" "$ORIGIN/api/v1/services/aigc/text-generation/generation" \
    "{\"model\":\"$LLM_MODEL_ID\",\"input\":{\"messages\":[{\"role\":\"user\",\"content\":\"用一句话说明什么是知识库\"}]},\"parameters\":{\"max_tokens\":64}}"
fi

echo "== 嵌入 =="
call "嵌入(compatible)" "$BASE/embeddings" \
  "{\"model\":\"$EMBEDDING_MODEL_ID\",\"input\":[\"知识库是什么\",\"召回与重排的区别\"],\"dimensions\":1024}"
if [ "$LAST_CODE" != "200" ]; then
  call "嵌入(native)" "$ORIGIN/api/v1/services/embeddings/text-embedding/text-embedding" \
    "{\"model\":\"$EMBEDDING_MODEL_ID\",\"input\":{\"texts\":[\"知识库是什么\",\"召回与重排的区别\"]},\"parameters\":{\"dimension\":1024}}"
fi

echo "== 重排 =="
call "重排(native)" "$ORIGIN/api/v1/services/rerank/text-rerank/text-rerank" \
  "{\"model\":\"$RERANK_MODEL_ID\",\"input\":{\"query\":\"如何申请退款\",\"documents\":[\"退款流程说明\",\"服务器采购流程\",\"发票开具说明\"]},\"parameters\":{\"return_documents\":false,\"top_n\":2}}"

echo "== 失败原始返回（截断 300 字） =="
for f in /tmp/d1_*.json; do
  [ -f "$f" ] || continue
  if grep -q '"error"\|"code"' "$f" 2>/dev/null; then
    echo "--- $(basename "$f")"
    head -c 300 "$f"; echo
  fi
done
