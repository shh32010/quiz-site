#!/usr/bin/env bash
# 生产环境健康与观测巡检脚本（systemd 服务、内存、磁盘、open 反馈、PostgreSQL Top 慢查询）
set -euo pipefail

echo "=== 1. 核心服务状态 ==="
systemctl is-active quiz-backend quiz-frontend nginx postgresql redis-server

echo "=== 1b. Redis 连通性 ==="
if command -v redis-cli >/dev/null 2>&1; then
  if (
    if [ -r /opt/quiz-site/.backend.env ]; then
      REDIS_PW=$(awk -F= '/^(SPRING_DATA_REDIS_PASSWORD|REDIS_PASSWORD)=/{sub(/^[^=]*=/,""); print; exit}' /opt/quiz-site/.backend.env | tr -d '\r')
      if [ -n "${REDIS_PW:-}" ]; then export REDISCLI_AUTH="$REDIS_PW"; fi
    fi
    redis-cli -h 127.0.0.1 -p 6379 --no-auth-warning ping
  ); then
    echo "redis_ok=1"
  else
    echo "[WARN] Redis PING 探测失败" >&2
  fi
fi

echo "=== 1c. 本机 HTTP 存活探活 ==="
curl -fsS --max-time 5 http://127.0.0.1:8080/api/health
echo
FRONTEND_CODE=$(curl -fsS -o /dev/null -w '%{http_code}' --max-time 5 http://127.0.0.1:3100/ || echo "000")
echo "frontend_http=$FRONTEND_CODE"
if [ "$FRONTEND_CODE" != "200" ]; then
  echo "[WARN] 前端 HTTP 3100 返回异常: $FRONTEND_CODE" >&2
fi

echo "=== 2. 内存、磁盘余量与备份新鲜度 ==="
free -m
df -h /
DISK_PCT=$(df -P / | awk 'NR==2 {gsub("%",""); print $5}')
if [ -n "${DISK_PCT:-}" ] && [ "$DISK_PCT" -ge 85 ]; then
  echo "[WARN] 根分区磁盘使用率已达 ${DISK_PCT}%（阈值 85%）" >&2
fi

LATEST_DUMP=$(find /opt/quiz-backups -maxdepth 1 -type f -name 'quiz-*.dump' -printf '%T@ %p\n' 2>/dev/null | sort -nr | head -1 || true)
if [ -z "$LATEST_DUMP" ]; then
  echo "[WARN] /opt/quiz-backups 下未发现 quiz-*.dump 备份文件" >&2
else
  LATEST_TS=${LATEST_DUMP%% *}
  LATEST_TS=${LATEST_TS%.*}
  NOW_TS=$(date +%s)
  AGE_HOURS=$(( (NOW_TS - LATEST_TS) / 3600 ))
  echo "latest_dump=${LATEST_DUMP#* } age_hours=$AGE_HOURS"
  if [ "$AGE_HOURS" -gt 36 ]; then
    echo "[WARN] 最新数据库备份已超过 36 小时未更新（${AGE_HOURS}h）" >&2
  fi
fi

echo "=== 3. 待处理用户反馈（open） ==="
sudo -u postgres psql -d quiz -Atc "SELECT 'open_feedback=' || count(*) FROM feedback WHERE status='open';"

echo "=== 4. PostgreSQL Top 5 慢查询（按总耗时排序） ==="
STAT_REL=$(sudo -u postgres psql -d quiz -Atc "
SELECT coalesce(
  (SELECT 'extensions.pg_stat_statements' WHERE to_regclass('extensions.pg_stat_statements') IS NOT NULL),
  (SELECT 'public.pg_stat_statements' WHERE to_regclass('public.pg_stat_statements') IS NOT NULL),
  ''
);")
if [ -n "$STAT_REL" ]; then
  sudo -u postgres psql -d quiz -c "
  SELECT calls,
         round(total_exec_time::numeric, 1) AS total_ms,
         round(mean_exec_time::numeric, 2)  AS mean_ms,
         left(regexp_replace(query, '\s+', ' ', 'g'), 100) AS query_snippet
    FROM $STAT_REL
   WHERE dbid = (SELECT oid FROM pg_database WHERE datname = 'quiz')
   ORDER BY total_exec_time DESC
   LIMIT 5;
  "
else
  echo "pg_stat_statements 未安装，已跳过慢查询统计"
fi
