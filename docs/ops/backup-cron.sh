#!/bin/bash
# 本地 PostgreSQL 备份：每日全库原子导出 + 归档目录校验 + SHA256 摘要 + 保留 14 天
# 每周日额外备份题目图片 + 保留 4 周
set -euo pipefail

DIR=/opt/quiz-backups
BACKUP_GROUP=quizbackup
mkdir -p "$DIR"
if getent group "$BACKUP_GROUP" >/dev/null 2>&1; then
  chown postgres:"$BACKUP_GROUP" "$DIR" 2>/dev/null || true
  chmod 750 "$DIR" 2>/dev/null || true
  FILE_MODE=640
else
  chown postgres:postgres "$DIR" 2>/dev/null || true
  chmod 700 "$DIR" 2>/dev/null || true
  FILE_MODE=600
fi

LOG=/var/log/quiz-backup.log
LOCKFILE=/var/lock/quiz-backup.lock
exec 9>"$LOCKFILE"
if ! flock -n 9; then
  echo "[$(date '+%F %T')] 跳过: 已有备份任务正在运行" >> "$LOG"
  exit 0
fi

TS=$(date +%Y%m%d-%H%M)
TMP_DUMP="$DIR/.quiz-$TS.dump.tmp"
FINAL_DUMP="$DIR/quiz-$TS.dump"

echo "[$(date '+%F %T')] 开始 pg_dump" >> "$LOG"
if sudo -u postgres pg_dump -d quiz -Fc -f "$TMP_DUMP" >> "$LOG" 2>&1 \
   && [ -s "$TMP_DUMP" ] \
   && pg_restore -l "$TMP_DUMP" >/dev/null 2>>"$LOG"; then
  if getent group "$BACKUP_GROUP" >/dev/null 2>&1; then
    chgrp "$BACKUP_GROUP" "$TMP_DUMP" 2>/dev/null || true
  fi
  chmod "$FILE_MODE" "$TMP_DUMP" 2>/dev/null || true
  mv -f "$TMP_DUMP" "$FINAL_DUMP"
  sha256sum "$FINAL_DUMP" | awk '{print $1}' > "$FINAL_DUMP.sha256"
  if getent group "$BACKUP_GROUP" >/dev/null 2>&1; then
    chgrp "$BACKUP_GROUP" "$FINAL_DUMP.sha256" 2>/dev/null || true
  fi
  chmod "$FILE_MODE" "$FINAL_DUMP.sha256" 2>/dev/null || true
  echo "[$(date '+%F %T')] 完成: quiz-$TS.dump ($(du -h "$FINAL_DUMP" | cut -f1))" >> "$LOG"
else
  rm -f "$TMP_DUMP"
  echo "[$(date '+%F %T')] 失败: pg_dump 或归档完整性校验未通过，已清理临时文件" >> "$LOG"
  exit 1
fi

find "$DIR" \( -name 'quiz-2*.dump' -o -name 'quiz-2*.dump.sha256' \) -mtime +14 -delete 2>/dev/null || true
find "$DIR" -name '.*.tmp' -mtime +1 -delete 2>/dev/null || true

# 每周日备份题目图片（/opt/quiz-assets，约 42MB），保留 28 天
if [ "$(date +%u)" = "7" ]; then
  TMP_ASSETS="$DIR/.assets-$TS.tar.gz.tmp"
  FINAL_ASSETS="$DIR/assets-$TS.tar.gz"
  if tar -czf "$TMP_ASSETS" -C /opt quiz-assets >> "$LOG" 2>&1 \
     && [ -s "$TMP_ASSETS" ] \
     && tar -tzf "$TMP_ASSETS" >/dev/null 2>>"$LOG"; then
    if getent group "$BACKUP_GROUP" >/dev/null 2>&1; then
      chgrp "$BACKUP_GROUP" "$TMP_ASSETS" 2>/dev/null || true
    fi
    chmod "$FILE_MODE" "$TMP_ASSETS" 2>/dev/null || true
    mv -f "$TMP_ASSETS" "$FINAL_ASSETS"
    sha256sum "$FINAL_ASSETS" | awk '{print $1}' > "$FINAL_ASSETS.sha256"
    if getent group "$BACKUP_GROUP" >/dev/null 2>&1; then
      chgrp "$BACKUP_GROUP" "$FINAL_ASSETS.sha256" 2>/dev/null || true
    fi
    chmod "$FILE_MODE" "$FINAL_ASSETS.sha256" 2>/dev/null || true
    echo "[$(date '+%F %T')] 图片备份完成: assets-$TS.tar.gz ($(du -h "$FINAL_ASSETS" | cut -f1))" >> "$LOG"
  else
    rm -f "$TMP_ASSETS"
    echo "[$(date '+%F %T')] 图片备份失败，已清理临时文件" >> "$LOG"
    exit 1
  fi
  find "$DIR" \( -name 'assets-*.tar.gz' -o -name 'assets-*.tar.gz.sha256' \) -mtime +28 -delete 2>/dev/null || true
fi
