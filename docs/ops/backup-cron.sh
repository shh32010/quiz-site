#!/bin/bash
# 本地 PostgreSQL 备份：每日全库原子导出 + 归档目录校验 + SHA256 摘要 + 保留 14 天
# 每周日额外备份题目图片 + 保留 4 周
set -euo pipefail

DIR=/opt/quiz-backups
BACKUP_GROUP=quizbackup
if getent group "$BACKUP_GROUP" >/dev/null 2>&1; then
  HAS_BACKUP_GROUP=1
  DUMP_UMASK=027
  FILE_MODE=640
else
  HAS_BACKUP_GROUP=0
  DUMP_UMASK=077
  FILE_MODE=600
fi
# 在创建任何临时文件/锁文件前统一收口 umask，消除 0644 世界可读时间窗
umask "$DUMP_UMASK"

mkdir -p "$DIR"
if [ "$HAS_BACKUP_GROUP" -eq 1 ]; then
  chown postgres:"$BACKUP_GROUP" "$DIR"
  chmod 750 "$DIR"
else
  chown postgres:postgres "$DIR"
  chmod 700 "$DIR"
fi

LOG=/var/log/quiz-backup.log
LOCKFILE=/run/quiz-backup.lock
exec 9>"$LOCKFILE"
if ! flock -n 9; then
  echo "[$(date '+%F %T')] 跳过: 已有备份任务正在运行" >> "$LOG"
  exit 0
fi

cleanup() {
  rm -f "${TMP_DUMP:-}" "${TMP_SHA:-}" "${TMP_ASSETS:-}" "${TMP_ASSETS_SHA:-}"
}
trap cleanup EXIT

TS=$(date +%Y%m%d-%H%M)
TMP_DUMP="$DIR/.quiz-$TS.dump.tmp"
TMP_SHA="$DIR/.quiz-$TS.dump.sha256.tmp"
FINAL_DUMP="$DIR/quiz-$TS.dump"

echo "[$(date '+%F %T')] 开始 pg_dump" >> "$LOG"
if sudo -u postgres bash -c 'umask "$1" && exec pg_dump -d quiz -Fc -f "$2"' _ "$DUMP_UMASK" "$TMP_DUMP" >> "$LOG" 2>&1 \
   && [ -s "$TMP_DUMP" ] \
   && pg_restore -l "$TMP_DUMP" >/dev/null 2>>"$LOG"; then
  sha256sum "$TMP_DUMP" | awk '{print $1}' > "$TMP_SHA"
  if [ "$HAS_BACKUP_GROUP" -eq 1 ]; then
    chgrp "$BACKUP_GROUP" "$TMP_DUMP" "$TMP_SHA"
  fi
  chmod "$FILE_MODE" "$TMP_DUMP" "$TMP_SHA"
  # 严格原子发布顺序：先落盘 .sha256，再公开 .dump，消除无摘要窗口
  mv -f "$TMP_SHA" "$FINAL_DUMP.sha256"
  mv -f "$TMP_DUMP" "$FINAL_DUMP"
  echo "[$(date '+%F %T')] 完成: quiz-$TS.dump ($(du -h "$FINAL_DUMP" | cut -f1))" >> "$LOG"
else
  rm -f "$TMP_DUMP" "$TMP_SHA"
  echo "[$(date '+%F %T')] 失败: pg_dump 或归档完整性校验未通过，已清理临时文件" >> "$LOG"
  exit 1
fi

find "$DIR" -maxdepth 1 -type f \( -name 'quiz-2*.dump' -o -name 'quiz-2*.dump.sha256' \) -mtime +14 -delete 2>/dev/null || true
find "$DIR" -maxdepth 1 -type f -name '.*.tmp' -mtime +1 -delete 2>/dev/null || true

# 每周日备份题目图片（/opt/quiz-assets，约 42MB），保留 28 天
if [ "$(date +%u)" = "7" ]; then
  TMP_ASSETS="$DIR/.assets-$TS.tar.gz.tmp"
  TMP_ASSETS_SHA="$DIR/.assets-$TS.tar.gz.sha256.tmp"
  FINAL_ASSETS="$DIR/assets-$TS.tar.gz"
  if tar -czf "$TMP_ASSETS" -C /opt quiz-assets >> "$LOG" 2>&1 \
     && [ -s "$TMP_ASSETS" ] \
     && tar -tzf "$TMP_ASSETS" >/dev/null 2>>"$LOG"; then
    sha256sum "$TMP_ASSETS" | awk '{print $1}' > "$TMP_ASSETS_SHA"
    if [ "$HAS_BACKUP_GROUP" -eq 1 ]; then
      chgrp "$BACKUP_GROUP" "$TMP_ASSETS" "$TMP_ASSETS_SHA"
    fi
    chmod "$FILE_MODE" "$TMP_ASSETS" "$TMP_ASSETS_SHA"
    mv -f "$TMP_ASSETS_SHA" "$FINAL_ASSETS.sha256"
    mv -f "$TMP_ASSETS" "$FINAL_ASSETS"
    echo "[$(date '+%F %T')] 图片备份完成: assets-$TS.tar.gz ($(du -h "$FINAL_ASSETS" | cut -f1))" >> "$LOG"
  else
    rm -f "$TMP_ASSETS" "$TMP_ASSETS_SHA"
    echo "[$(date '+%F %T')] 图片备份失败，已清理临时文件" >> "$LOG"
    exit 1
  fi
  find "$DIR" -maxdepth 1 -type f \( -name 'assets-*.tar.gz' -o -name 'assets-*.tar.gz.sha256' \) -mtime +28 -delete 2>/dev/null || true
fi
