#!/usr/bin/env bash
set -euo pipefail

# 优雅停止全量 ONLINE 联调前后端与隔离 PG16 容器；默认保留容器和数据，仅 --purge 时清理容器与缓存。

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CACHE_DIR="${ZHKU_LIVE_DEMO_CACHE_DIR:-$HOME/.cache/zhku-live-demo}"
BACKEND_PID_FILE="$CACHE_DIR/backend.pid"
FRONTEND_PID_FILE="$CACHE_DIR/frontend.pid"
CONTAINER_NAME="zhku-live-demo-pg16"

PURGE=0
for arg in "$@"; do
  case "$arg" in
    --purge)
      PURGE=1
      ;;
    -h|--help)
      cat <<'EOF'
用法: stop-live-demo.sh [--purge]
  默认    优雅停止后端(8124)、前端(3000)并执行 docker stop zhku-live-demo-pg16（保留已入库向量与容器）
  --purge 停止后同时删除容器 zhku-live-demo-pg16 与 ~/.cache/zhku-live-demo/ 缓存
EOF
      exit 0
      ;;
    *)
      echo "未知参数: $arg" >&2
      exit 2
      ;;
  esac
done

kill_pid_gracefully() {
  local pid="$1"
  local label="$2"
  if [[ ! "$pid" =~ ^[0-9]+$ ]] || ! kill -0 "$pid" 2>/dev/null; then
    return 0
  fi
  echo "[live-demo] 停止${label}进程 (PID=$pid)..."
  kill "$pid" 2>/dev/null || true
  for _ in $(seq 1 20); do
    if ! kill -0 "$pid" 2>/dev/null; then
      return 0
    fi
    sleep 0.5
  done
  kill -9 "$pid" 2>/dev/null || true
}

stop_service() {
  local pid_file="$1"
  local pattern="$2"
  local label="$3"

  if [ -f "$pid_file" ]; then
    local pid
    pid="$(tr -d '[:space:]' < "$pid_file" 2>/dev/null || true)"
    if [[ "$pid" =~ ^[0-9]+$ ]] && kill -0 "$pid" 2>/dev/null; then
      if tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -Fq "$pattern"; then
        kill_pid_gracefully "$pid" "$label"
      fi
    fi
    rm -f "$pid_file"
  fi

  local extra_pids
  extra_pids="$(pgrep -f "$pattern" 2>/dev/null || true)"
  for ep in $extra_pids; do
    kill_pid_gracefully "$ep" "$label"
  done
}

stop_service "$BACKEND_PID_FILE" "livedemo.ZhkuLiveDemoHost" "后端"
stop_service "$FRONTEND_PID_FILE" "agent/frontend/node_modules/vite/bin/vite.js" "前端"

if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  container_status="$(docker inspect --format '{{.State.Status}}' "$CONTAINER_NAME" 2>/dev/null || true)"
  if [ "$PURGE" -eq 1 ]; then
    if [ -n "$container_status" ]; then
      echo "[live-demo] 删除隔离容器 $CONTAINER_NAME ..."
      docker rm -f "$CONTAINER_NAME" >/dev/null
    fi
    echo "[live-demo] 清理缓存目录 $CACHE_DIR ..."
    rm -rf "$CACHE_DIR"
    echo "[live-demo] 已彻底停止并清理所有联调容器与本地缓存（共享库 zhkuagent-postgres 未受影响）。"
  else
    if [ "$container_status" = "running" ]; then
      echo "[live-demo] 停止隔离容器 $CONTAINER_NAME (保留卷数据与已入库向量)..."
      docker stop "$CONTAINER_NAME" >/dev/null
    elif [ -n "$container_status" ]; then
      echo "[live-demo] 隔离容器 $CONTAINER_NAME 当前已处于停止状态 ($container_status)"
    else
      echo "[live-demo] 隔离容器 $CONTAINER_NAME 不存在"
    fi
    echo "[live-demo] 已停止前后端并保留容器数据；下次启动将自动跳过 Embedding 入库秒启。"
  fi
else
  echo "[live-demo] 警告：Docker 当前不可用，已停止 WSL2 内前后端进程；跳过容器停止。" >&2
fi
