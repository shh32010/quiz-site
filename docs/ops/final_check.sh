#!/bin/bash
# 新站全站验收（含 HTTP 状态码强断言，任一环节异常立即非零退出）
# 建议使用具备 unlimited 角色的专用验收账号，避免消耗普通账号每日 200 题限额。
set -euo pipefail

B="${QUIZ_BACKEND_URL:-http://127.0.0.1:8080}"
F="${QUIZ_FRONTEND_URL:-http://127.0.0.1:3100}"

assert_status() {
  local expected="$1"
  local label="$2"
  local url="$3"
  shift 3
  local code
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 "$@" "$url")
  printf '  %-38s %s\n' "$label" "$code"
  if [ "$code" != "$expected" ]; then
    echo "  [FAIL] $label 期望 HTTP $expected，实际返回 $code ($url)" >&2
    exit 1
  fi
}

echo "=== 一、页面（经前端）==="
for u in / /chapters /chapters/40 /papers /papers/280 /compose /wrong /report /login /admin /practice; do
  assert_status 200 "$u" "$F$u"
done
assert_status 404 "/papers/999999999 (Soft 404 防护)" "$F/papers/999999999"

echo "=== 二、公开接口 ==="
for u in "/api/health" "/api/chapters/tree?subject=4" "/api/courses" "/api/papers" "/api/questions?chapter=40"; do
  assert_status 200 "$u" "$B$u"
done

echo "=== 三、认证与权限 ==="
if [ -z "${QUIZ_TEST_USER:-}" ] || [ -z "${QUIZ_TEST_PASS:-}" ]; then
  echo "  请先通过环境变量设置测试账号：QUIZ_TEST_USER / QUIZ_TEST_PASS" >&2
  exit 1
fi
LOGIN_BODY=$(python3 -c 'import json,os; print(json.dumps({"username":os.environ["QUIZ_TEST_USER"],"password":os.environ["QUIZ_TEST_PASS"]}))')
TOKEN=$(curl -fsS -X POST "$B/api/auth/login" -H 'Content-Type: application/json' \
  -d "$LOGIN_BODY" \
  | python3 -c 'import sys,json; print(json.load(sys.stdin).get("token",""))')
if [ -z "$TOKEN" ]; then
  echo "  [FAIL] 登录未返回有效 token" >&2
  exit 1
fi
echo "  登录 token 长度: ${#TOKEN}"
assert_status 401 "未登录 /api/wrong" "$B/api/wrong"
assert_status 401 "未登录 /api/admin/stats" "$B/api/admin/stats"
assert_status 401 "未登录 /api/admin/questions" "$B/api/admin/questions"
assert_status 200 "已登录 /api/wrong" "$B/api/wrong" -H "Authorization: Bearer $TOKEN"
for admin_ep in /api/admin/stats /api/admin/questions /api/admin/users /api/admin/audit-logs /api/admin/patrol/high-wrong /api/admin/cache/status; do
  assert_status 403 "非管理员 $admin_ep" "$B$admin_ep" -H "Authorization: Bearer $TOKEN"
done

echo "=== 四、完整刷题链路 ==="
SID=$(curl -fsS -X POST "$B/api/practice/start" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"mode":"chapter","target":"40","limit":3}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin).get("sessionId",""))')
if [ -z "$SID" ]; then
  echo "  [FAIL] 创建练习会话失败" >&2
  exit 1
fi
echo "  会话: $SID"
QID=$(curl -fsS -H "Authorization: Bearer $TOKEN" "$B/api/practice/$SID/next" \
  | python3 -c 'import sys,json; d=json.load(sys.stdin); print(d["question"]["id"] if d.get("kind")=="question" else "")')
if [ -z "$QID" ]; then
  echo "  [FAIL] 拉取首题失败" >&2
  exit 1
fi
echo "  取题: $QID"
printf '  提交 A: '; curl -fsS -X POST "$B/api/practice/$SID/answer" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d "{\"questionId\":$QID,\"answer\":\"A\"}"; echo
REVIEW_BODY=$(curl -fsS -H "Authorization: Bearer $TOKEN" "$B/api/practice/$SID/review/$QID")
printf '  复盘:   %.80s\n' "$REVIEW_BODY"
printf '  交卷:   '; curl -fsS -X POST "$B/api/practice/$SID/finish" -H "Authorization: Bearer $TOKEN"; echo

echo "=== 五、组卷 / 报告 / AI ==="
COMPOSE_RESP=$(curl -fsS -X POST "$B/api/compose/start" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"subject":5}')
printf '  组卷:   %s\n' "$COMPOSE_RESP"
CSID=$(printf '%s' "$COMPOSE_RESP" | python3 -c 'import sys,json; print(json.load(sys.stdin).get("sessionId",""))')
if [ -n "$CSID" ]; then
  curl -fsS -X POST "$B/api/practice/$CSID/finish" -H "Authorization: Bearer $TOKEN" > /dev/null
fi
REPORT_BODY=$(curl -fsS -H "Authorization: Bearer $TOKEN" "$B/api/report")
printf '  报告:   %.100s\n' "$REPORT_BODY"
printf '  AI(引导): '; curl -fsS -X POST "$B/api/ai/explain" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d "{\"questionId\":$QID,\"mode\":\"guide\"}" --max-time 60 \
  | python3 -c 'import sys,json; d=json.load(sys.stdin); assert len(d.get("content","")) > 0, "AI 返回内容为空"; print("cached=",d.get("cached"),"len=",len(d.get("content","")))'
echo "=== 验收全部通过 ==="
