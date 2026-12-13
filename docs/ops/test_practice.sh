#!/bin/bash
# 刷题闭环端到端测试（含状态码强断言）
set -euo pipefail

B="${QUIZ_BACKEND_URL:-http://127.0.0.1:8080}"

echo "=== 1. 登录 ==="
if [ -z "${QUIZ_TEST_USER:-}" ] || [ -z "${QUIZ_TEST_PASS:-}" ]; then
  echo "请先通过环境变量设置测试账号：QUIZ_TEST_USER / QUIZ_TEST_PASS" >&2
  exit 1
fi
TOKEN=$(python3 -c 'import json,os; print(json.dumps({"username":os.environ["QUIZ_TEST_USER"],"password":os.environ["QUIZ_TEST_PASS"]}))' \
  | curl -fsS -X POST "$B/api/auth/login" -H 'Content-Type: application/json' --data-binary @- \
  | python3 -c 'import sys,json; print(json.load(sys.stdin).get("token",""))')
echo "token 长度: ${#TOKEN}"
if [ -z "$TOKEN" ]; then echo "登录失败" >&2; exit 1; fi
AUTH_CFG=$(mktemp)
chmod 600 "$AUTH_CFG"
trap 'rm -f "${AUTH_CFG:-}"' EXIT
printf 'header = "Authorization: Bearer %s"\n' "$TOKEN" > "$AUTH_CFG"

echo "=== 2. 开始章节练习（章节 40，限 5 题）==="
START=$(curl -fsS -X POST "$B/api/practice/start" -K "$AUTH_CFG" \
  -H 'Content-Type: application/json' -d '{"mode":"chapter","target":"40","limit":5}')
echo "$START"
SID=$(echo "$START" | python3 -c 'import sys,json; print(json.load(sys.stdin).get("sessionId",""))')
if [ -z "$SID" ]; then echo "建会话失败" >&2; exit 1; fi

echo "=== 3. 取第一题 ==="
NEXT=$(curl -fsS -K "$AUTH_CFG" "$B/api/practice/$SID/next")
echo "${NEXT:0:260}"
QID=$(echo "$NEXT" | python3 -c 'import sys,json; d=json.load(sys.stdin); print(d["question"]["id"] if d.get("kind")=="question" else "")')
if [ -z "$QID" ]; then echo "取题失败" >&2; exit 1; fi
echo "questionId=$QID"

echo "=== 4. 提交作答 A ==="
curl -fsS -X POST "$B/api/practice/$SID/answer" -K "$AUTH_CFG" \
  -H 'Content-Type: application/json' -d "{\"questionId\":$QID,\"answer\":\"A\"}"
echo

echo "=== 5. 复盘（应只在作答后可读）==="
REVIEW_BODY=$(curl -fsS -K "$AUTH_CFG" "$B/api/practice/$SID/review/$QID")
printf '%.200s\n' "$REVIEW_BODY"

echo "=== 6. 交卷 ==="
curl -fsS -X POST "$B/api/practice/$SID/finish" -K "$AUTH_CFG"
echo

echo "=== 7. 未登录访问（应返回 HTTP 401）==="
ANON_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$B/api/practice/$SID/next")
echo "HTTP $ANON_CODE"
if [ "$ANON_CODE" != "401" ]; then
  echo "[FAIL] 未登录访问期望返回 401，实际返回 $ANON_CODE" >&2
  exit 1
fi
