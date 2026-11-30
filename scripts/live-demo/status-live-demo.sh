#!/usr/bin/env bash
set -euo pipefail

# 单行输出隔离 PG16、入库向量数、前后端健康状态与访问入口。

CACHE_DIR="${ZHKU_LIVE_DEMO_CACHE_DIR:-$HOME/.cache/zhku-live-demo}"
BACKEND_PID_FILE="$CACHE_DIR/backend.pid"
FRONTEND_PID_FILE="$CACHE_DIR/frontend.pid"
CONTAINER_NAME="zhku-live-demo-pg16"
BACKEND_PORT="${ZHKU_LIVE_DEMO_PORT:-8124}"
FRONTEND_PORT="${ZHKU_LIVE_DEMO_FRONTEND_PORT:-3000}"

pg_desc="UNKNOWN"
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  c_state="$(docker inspect --format '{{.State.Status}}' "$CONTAINER_NAME" 2>/dev/null || true)"
  if [ -z "$c_state" ]; then
    pg_desc="ABSENT"
  elif [ "$c_state" = "running" ]; then
    vec_cnt="$(docker exec "$CONTAINER_NAME" sh -c 'PGPASSWORD="$POSTGRES_PASSWORD" psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tAc "SELECT count(*) FROM retrieval_index_entry WHERE profile_id = '\''zhku-live-demo-online-1024'\'' AND embedding_1024 IS NOT NULL"' 2>/dev/null | tr -d '[:space:]' || echo "?")"
    chk_cnt="$(docker exec "$CONTAINER_NAME" sh -c 'PGPASSWORD="$POSTGRES_PASSWORD" psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tAc "SELECT count(*) FROM knowledge_chunk"' 2>/dev/null | tr -d '[:space:]' || echo "?")"
    pg_desc="running(vectors=${vec_cnt:-?}/chunks=${chk_cnt:-?})"
  else
    pg_desc="$c_state"
  fi
else
  pg_desc="DOCKER_UNAVAILABLE"
fi

b_code="$(curl -sS -o /dev/null -w '%{http_code}' --max-time 2 "http://127.0.0.1:${BACKEND_PORT}/api/zhku/controlled-preview/v2/auth/csrf" 2>/dev/null || true)"
b_pid=""
if [ -f "$BACKEND_PID_FILE" ]; then
  b_pid="$(tr -d '[:space:]' < "$BACKEND_PID_FILE" 2>/dev/null || true)"
fi
if [ -z "$b_pid" ] || ! kill -0 "$b_pid" 2>/dev/null; then
  b_pid="$(pgrep -f 'livedemo\.ZhkuLiveDemoHost --serve' | head -n 1 || true)"
fi
if [ "$b_code" = "200" ]; then
  b_desc="UP(pid=${b_pid:-?})"
else
  b_desc="DOWN"
fi

f_code="$(curl -sS -o /dev/null -w '%{http_code}' --max-time 2 "http://127.0.0.1:${FRONTEND_PORT}/rules" 2>/dev/null || true)"
f_pid=""
if [ -f "$FRONTEND_PID_FILE" ]; then
  f_pid="$(tr -d '[:space:]' < "$FRONTEND_PID_FILE" 2>/dev/null || true)"
fi
if [ -z "$f_pid" ] || ! kill -0 "$f_pid" 2>/dev/null; then
  f_pid="$(pgrep -f 'agent/frontend/node_modules/vite/bin/vite\.js' | head -n 1 || true)"
fi
if [ "$f_code" = "200" ]; then
  f_desc="UP(pid=${f_pid:-?})"
else
  f_desc="DOWN"
fi

ts_ip="$(tailscale ip -4 2>/dev/null | head -n 1 | tr -d '[:space:]' || true)"
ts_url="N/A"
if [ -n "$ts_ip" ]; then
  ts_url="http://${ts_ip}:${FRONTEND_PORT}/rules"
fi

echo "PG16=${pg_desc} | Backend:${BACKEND_PORT}=${b_desc} | Frontend:${FRONTEND_PORT}=${f_desc} | Local=http://127.0.0.1:${FRONTEND_PORT}/rules | Tailscale=${ts_url}"
