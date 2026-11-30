#!/usr/bin/env bash
set -euo pipefail

# 一键幂等启动 1,281 条全量 ONLINE 前后端联调环境（只操作独立容器 zhku-live-demo-pg16，绝不触碰共享开发库）。

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

CACHE_DIR="${ZHKU_LIVE_DEMO_CACHE_DIR:-$HOME/.cache/zhku-live-demo}"
CLASSES_DIR="$CACHE_DIR/classes"
CP_FILE="$CACHE_DIR/cp.txt"
DB_PW_FILE="$CACHE_DIR/db.pw"
BACKEND_PID_FILE="$CACHE_DIR/backend.pid"
FRONTEND_PID_FILE="$CACHE_DIR/frontend.pid"
BACKEND_LOG="$CACHE_DIR/backend.log"
FRONTEND_LOG="$CACHE_DIR/frontend.log"

CONTAINER_NAME="zhku-live-demo-pg16"
PG_IMAGE="pgvector/pgvector:0.8.6-pg16-bookworm"
DB_PORT="55466"
DB_NAME="zhkuagent_live_demo"
DB_USER="zhkuagent"
BACKEND_PORT="${ZHKU_LIVE_DEMO_PORT:-8124}"
FRONTEND_PORT="${ZHKU_LIVE_DEMO_FRONTEND_PORT:-3000}"

FORCE_RESTART=0
FORCE_REBUILD=0

for arg in "$@"; do
  case "$arg" in
    --restart)
      FORCE_RESTART=1
      ;;
    --rebuild)
      FORCE_REBUILD=1
      ;;
    -h|--help)
      cat <<'EOF'
用法: start-live-demo.sh [--restart] [--rebuild]
  --restart  强制重启已运行的后端(8124)与前端(3000)进程
  --rebuild  强制重新构建 knowledge classpath 与 ZhkuLiveDemoHost.class
EOF
      exit 0
      ;;
    *)
      echo "未知参数: $arg" >&2
      exit 2
      ;;
  esac
done

mkdir -p "$CACHE_DIR" "$CLASSES_DIR" "$CACHE_DIR/vectors"

# 1. PATH 与工具链自检（支持 Windows wsl.exe 非交互登录 shell 找到 nvm node）
if ! command -v node >/dev/null 2>&1; then
  for dir in $(ls -d "$HOME"/.nvm/versions/node/*/bin 2>/dev/null | sort -Vr); do
    if [ -x "$dir/node" ]; then
      PATH="$dir:$PATH"
      export PATH
      break
    fi
  done
fi

for cmd in java javac docker curl python3 setsid node; do
  if ! command -v "$cmd" >/dev/null 2>&1; then
    echo "错误：缺少必要命令 '$cmd'，请检查 WSL2 环境安装。" >&2
    exit 1
  fi
done
NODE_BIN="$(command -v node)"

# 2. 凭证检查（绝不打印或写入日志文件）
if [ -z "${DASHSCOPE_API_KEY:-}" ]; then
  if [ -r "$HOME/.zhku-secrets.env" ]; then
    set -a
    # shellcheck disable=SC1091
    source "$HOME/.zhku-secrets.env"
    set +a
  fi
fi
if [ -z "${DASHSCOPE_API_KEY:-}" ]; then
  echo "错误：未检测到环境变量 DASHSCOPE_API_KEY，且 $HOME/.zhku-secrets.env 不可读或未配置该键。" >&2
  echo "请先配置 ~/.zhku-secrets.env（例如 export DASHSCOPE_API_KEY=...）或通过环境注入后重试。" >&2
  exit 1
fi

# 3. 检查前端依赖
FRONTEND_DIR="$REPO_ROOT/agent/frontend"
VITE_JS="$FRONTEND_DIR/node_modules/vite/bin/vite.js"
if [ ! -f "$VITE_JS" ]; then
  echo "错误：缺少前端依赖 $VITE_JS，请先在 agent/frontend 执行 npm install。" >&2
  exit 1
fi

# 4. 等待 Docker daemon 就绪（宿主机刚重启时最多等 30 秒）
echo "[live-demo] 检查 Docker 引擎就绪状态..."
docker_ready=0
for _ in $(seq 1 30); do
  if docker info >/dev/null 2>&1; then
    docker_ready=1
    break
  fi
  sleep 1
done
if [ "$docker_ready" -ne 1 ]; then
  echo "错误：Docker 引擎在 30 秒内未就绪，请先启动 Windows 上的 Docker Desktop 后重试。" >&2
  exit 1
fi

# 5. 编译与 Classpath 缓存（优先离线复用 Windows 侧 .m2/repository）
WIN_M2_REPO="/mnt/c/Users/nangua/.m2/repository"
LINUX_M2_REPO="$HOME/.m2/repository"
MVN_ARGS=()
if [ -d "$WIN_M2_REPO/org/springframework/boot" ]; then
  MVN_ARGS=(-s "$SCRIPT_DIR/maven-offline-settings.xml" "-Dmaven.repo.local=$WIN_M2_REPO")
else
  MVN_ARGS=("-Dmaven.repo.local=$LINUX_M2_REPO")
fi

need_mvn=0
if [ "$FORCE_REBUILD" -eq 1 ] || [ ! -s "$CP_FILE" ] || [ ! -d "$REPO_ROOT/knowledge/target/classes/com/zhku/knowledge" ]; then
  need_mvn=1
elif [ "$REPO_ROOT/pom.xml" -nt "$CP_FILE" ] || [ "$REPO_ROOT/knowledge/pom.xml" -nt "$CP_FILE" ]; then
  need_mvn=1
elif find "$REPO_ROOT/knowledge/src/main" -type f -newer "$CP_FILE" -print -quit | grep -q .; then
  need_mvn=1
fi

if [ "$need_mvn" -eq 1 ]; then
  echo "[live-demo] 编译 knowledge 并缓存运行时 classpath..."
  (
    cd "$REPO_ROOT"
    ./mvnw "${MVN_ARGS[@]}" -pl knowledge -o -DskipTests compile dependency:build-classpath "-Dmdep.outputFile=$CP_FILE"
  )
else
  echo "[live-demo] 复用缓存的 knowledge 编译产物与 classpath"
fi

HOST_JAVA="$SCRIPT_DIR/ZhkuLiveDemoHost.java"
HOST_CLASS="$CLASSES_DIR/livedemo/ZhkuLiveDemoHost.class"
RUNTIME_CP="$CLASSES_DIR:$REPO_ROOT/knowledge/target/classes:$(tr -d '\r\n' < "$CP_FILE")"

need_javac=0
if [ "$FORCE_REBUILD" -eq 1 ] || [ ! -f "$HOST_CLASS" ] || [ "$HOST_JAVA" -nt "$HOST_CLASS" ] || [ "$CP_FILE" -nt "$HOST_CLASS" ]; then
  need_javac=1
fi

if [ "$need_javac" -eq 1 ]; then
  echo "[live-demo] 编译 ZhkuLiveDemoHost.java..."
  javac -encoding UTF-8 -cp "$RUNTIME_CP" -d "$CLASSES_DIR" "$HOST_JAVA"
else
  echo "[live-demo] 复用缓存的 ZhkuLiveDemoHost.class"
fi

# 6. 隔离 PG16 容器幂等启停（只操作 zhku-live-demo-pg16，绝不触碰 zhkuagent-postgres）
container_status="$(docker inspect --format '{{.State.Status}}' "$CONTAINER_NAME" 2>/dev/null || true)"
if [ -n "$container_status" ]; then
  if [ ! -s "$DB_PW_FILE" ]; then
    extracted_pw="$(docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$CONTAINER_NAME" | sed -n 's/^POSTGRES_PASSWORD=//p' | head -n 1)"
    if [ -z "$extracted_pw" ]; then
      echo "错误：容器 $CONTAINER_NAME 已存在但缺少 POSTGRES_PASSWORD，且 $DB_PW_FILE 不存在。" >&2
      exit 1
    fi
    ( umask 077 && printf '%s' "$extracted_pw" > "$DB_PW_FILE" )
    unset extracted_pw
  fi
  if [ "$container_status" != "running" ]; then
    echo "[live-demo] 启动已有隔离容器 $CONTAINER_NAME ..."
    docker start "$CONTAINER_NAME" >/dev/null
  else
    echo "[live-demo] 复用运行中的隔离容器 $CONTAINER_NAME"
  fi
else
  if [ ! -s "$DB_PW_FILE" ]; then
    ( umask 077 && tr -d '\r\n' < /proc/sys/kernel/random/uuid > "$DB_PW_FILE" )
  fi
  echo "[live-demo] 创建隔离 PG16 容器 $CONTAINER_NAME (127.0.0.1:${DB_PORT}->5432) ..."
  (
    POSTGRES_PASSWORD="$(tr -d '\r\n' < "$DB_PW_FILE")"
    export POSTGRES_PASSWORD
    docker run -d \
      --name "$CONTAINER_NAME" \
      -p "127.0.0.1:${DB_PORT}:5432" \
      -e "POSTGRES_DB=${DB_NAME}" \
      -e "POSTGRES_USER=${DB_USER}" \
      -e POSTGRES_PASSWORD \
      "$PG_IMAGE" >/dev/null
  )
fi

pg_ready=0
for _ in $(seq 1 30); do
  if docker exec "$CONTAINER_NAME" pg_isready -U "$DB_USER" -d "$DB_NAME" >/dev/null 2>&1; then
    pg_ready=1
    break
  fi
  sleep 1
done
if [ "$pg_ready" -ne 1 ]; then
  echo "错误：PG16 容器 $CONTAINER_NAME 未能在 30 秒内就绪。" >&2
  exit 1
fi

# 7. 前台执行 Flyway V1-V25 迁移与幂等入库检查（已入库>=1242条直接跳过，0 Embedding Token）
ZHKU_DB_PASSWORD="$(tr -d '\r\n' < "$DB_PW_FILE")"
export ZHKU_DB_PASSWORD
export ZHKU_LIVE_DEMO_CACHE_DIR="$CACHE_DIR"
export ZHKU_LIVE_DEMO_PORT="$BACKEND_PORT"

echo "[live-demo] 执行数据库迁移与幂等入库核验..."
(
  cd "$REPO_ROOT"
  java -cp "$RUNTIME_CP" livedemo.ZhkuLiveDemoHost --ingest-only
)

# 8. 后台进程管理工具函数
read_live_pid() {
  local pid_file="$1"
  local pattern="$2"
  if [ -f "$pid_file" ]; then
    local pid
    pid="$(tr -d '[:space:]' < "$pid_file" 2>/dev/null || true)"
    if [[ "$pid" =~ ^[0-9]+$ ]] && kill -0 "$pid" 2>/dev/null; then
      if tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -Fq "$pattern"; then
        printf '%s' "$pid"
        return 0
      fi
    fi
  fi
  return 1
}

stop_matching_process() {
  local pid_file="$1"
  local pattern="$2"
  local label="$3"
  local pid=""
  if pid="$(read_live_pid "$pid_file" "$pattern")"; then
    echo "[live-demo] 停止已有${label}进程 (PID=$pid) ..."
    kill "$pid" 2>/dev/null || true
    for _ in $(seq 1 20); do
      if ! kill -0 "$pid" 2>/dev/null; then
        break
      fi
      sleep 0.5
    done
    if kill -0 "$pid" 2>/dev/null; then
      kill -9 "$pid" 2>/dev/null || true
    fi
  fi
  rm -f "$pid_file"
}

if [ "$FORCE_RESTART" -eq 1 ]; then
  stop_matching_process "$BACKEND_PID_FILE" "livedemo.ZhkuLiveDemoHost" "后端"
  stop_matching_process "$FRONTEND_PID_FILE" "agent/frontend/node_modules/vite/bin/vite.js" "前端"
fi

# 9. 幂等拉起后端（setsid + nohup 脱离终端并关闭标准输入/管道，确保 wsl.exe 退出后继续存活）
backend_csrf_code="$(curl -sS -o /dev/null -w '%{http_code}' "http://127.0.0.1:${BACKEND_PORT}/api/zhku/controlled-preview/v2/auth/csrf" 2>/dev/null || true)"
if [ "$backend_csrf_code" = "200" ] && [ "$FORCE_RESTART" -eq 0 ]; then
  backend_pid="$(read_live_pid "$BACKEND_PID_FILE" "livedemo.ZhkuLiveDemoHost" || pgrep -f 'livedemo\.ZhkuLiveDemoHost --serve' | head -n 1 || true)"
  if [ -n "$backend_pid" ]; then
    printf '%s\n' "$backend_pid" > "$BACKEND_PID_FILE"
  fi
  echo "[live-demo] 复用运行中的后端 (127.0.0.1:${BACKEND_PORT}, PID=${backend_pid:-unknown})"
else
  if ss -tln 2>/dev/null | grep -qE "127\.0\.0\.1:${BACKEND_PORT}[[:space:]]|:${BACKEND_PORT}[[:space:]]"; then
    echo "错误：端口 ${BACKEND_PORT} 已被非当前联调后端的进程占用。" >&2
    exit 1
  fi
  rm -f "$BACKEND_PID_FILE"
  echo "[live-demo] 后台启动 ONLINE 后端 (127.0.0.1:${BACKEND_PORT}) ..."
  (
    cd "$REPO_ROOT"
    setsid nohup bash -c 'echo "$$" > "$1"; shift; exec "$@"' _ \
      "$BACKEND_PID_FILE" \
      java -cp "$RUNTIME_CP" livedemo.ZhkuLiveDemoHost --serve \
      </dev/null >>"$BACKEND_LOG" 2>&1 &
  )
fi

# 10. 幂等拉起 Vue 前端（允许 Tailscale 与局域网访问）
frontend_code="$(curl -sS -o /dev/null -w '%{http_code}' "http://127.0.0.1:${FRONTEND_PORT}/rules" 2>/dev/null || true)"
if [ "$frontend_code" = "200" ] && [ "$FORCE_RESTART" -eq 0 ]; then
  frontend_pid="$(read_live_pid "$FRONTEND_PID_FILE" "agent/frontend/node_modules/vite/bin/vite.js" || pgrep -f 'agent/frontend/node_modules/vite/bin/vite\.js' | head -n 1 || true)"
  if [ -n "$frontend_pid" ]; then
    printf '%s\n' "$frontend_pid" > "$FRONTEND_PID_FILE"
  fi
  echo "[live-demo] 复用运行中的前端 (0.0.0.0:${FRONTEND_PORT}, PID=${frontend_pid:-unknown})"
else
  if ss -tln 2>/dev/null | grep -qE ":${FRONTEND_PORT}[[:space:]]"; then
    echo "错误：端口 ${FRONTEND_PORT} 已被非当前联调前端的进程占用。" >&2
    exit 1
  fi
  rm -f "$FRONTEND_PID_FILE"
  echo "[live-demo] 后台启动 Vue 前端 (0.0.0.0:${FRONTEND_PORT}) ..."
  (
    cd "$FRONTEND_DIR"
    setsid nohup bash -c 'echo "$$" > "$1"; export VITE_RULE_TASK_PROXY_TARGET="$2"; exec "$3" "$4" --host 0.0.0.0 --port "$5"' _ \
      "$FRONTEND_PID_FILE" \
      "http://127.0.0.1:${BACKEND_PORT}" \
      "$NODE_BIN" \
      "$VITE_JS" \
      "$FRONTEND_PORT" \
      </dev/null >>"$FRONTEND_LOG" 2>&1 &
  )
fi

# 11. 轮询等待前后端健康就绪
echo "[live-demo] 等待后端与前端健康检查通过..."
ready_ok=0
for _ in $(seq 1 45); do
  b_code="$(curl -sS -o /dev/null -w '%{http_code}' "http://127.0.0.1:${BACKEND_PORT}/api/zhku/controlled-preview/v2/auth/csrf" 2>/dev/null || true)"
  f_code="$(curl -sS -o /dev/null -w '%{http_code}' "http://127.0.0.1:${FRONTEND_PORT}/rules" 2>/dev/null || true)"
  if [ "$b_code" = "200" ] && [ "$f_code" = "200" ]; then
    ready_ok=1
    break
  fi
  if [ -f "$BACKEND_PID_FILE" ]; then
    b_pid="$(tr -d '[:space:]' < "$BACKEND_PID_FILE" 2>/dev/null || true)"
    if [[ "$b_pid" =~ ^[0-9]+$ ]] && ! kill -0 "$b_pid" 2>/dev/null; then
      echo "错误：后端进程 (PID=$b_pid) 启动后提前退出，最近日志：" >&2
      tail -n 30 "$BACKEND_LOG" >&2 || true
      exit 1
    fi
  fi
  if [ -f "$FRONTEND_PID_FILE" ]; then
    f_pid="$(tr -d '[:space:]' < "$FRONTEND_PID_FILE" 2>/dev/null || true)"
    if [[ "$f_pid" =~ ^[0-9]+$ ]] && ! kill -0 "$f_pid" 2>/dev/null; then
      echo "错误：前端进程 (PID=$f_pid) 启动后提前退出，最近日志：" >&2
      tail -n 30 "$FRONTEND_LOG" >&2 || true
      exit 1
    fi
  fi
  sleep 1
done

if [ "$ready_ok" -ne 1 ]; then
  echo "错误：等待前后端健康检查超时 (45s)。" >&2
  echo "--- backend.log tail ---" >&2
  tail -n 20 "$BACKEND_LOG" >&2 || true
  echo "--- frontend.log tail ---" >&2
  tail -n 20 "$FRONTEND_LOG" >&2 || true
  exit 1
fi

# 12. 一次真实登录 + /tasks/runtime ONLINE 冒烟核验（使用完立即注销释放会话）
COOKIE_JAR="$(mktemp "$CACHE_DIR/smoke.XXXXXX.cookies")"
trap 'rm -f "$COOKIE_JAR"' EXIT

BASE_API="http://127.0.0.1:${FRONTEND_PORT}/api/zhku/controlled-preview/v2"
CSRF_JSON="$(curl -fsS -c "$COOKIE_JAR" -b "$COOKIE_JAR" "$BASE_API/auth/csrf")"
read -r CSRF_HEADER CSRF_TOKEN < <(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); print(d["headerName"], d["token"])' "$CSRF_JSON")

DEMO_LOGIN_VAL="${ZHKU_DEMO_LOGIN:-demo-student}"
DEMO_PASS_VAL="${ZHKU_DEMO_PASS:-ZhkuLiveDemo2025!!}"

LOGIN_HTTP="$(curl -sS -o /dev/null -w '%{http_code}' \
  -c "$COOKIE_JAR" -b "$COOKIE_JAR" \
  -H "$CSRF_HEADER: $CSRF_TOKEN" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  --data-urlencode "username=$DEMO_LOGIN_VAL" \
  --data-urlencode "password=$DEMO_PASS_VAL" \
  "$BASE_API/auth/login")"
if [ "$LOGIN_HTTP" != "200" ]; then
  echo "错误：登录冒烟失败，HTTP=$LOGIN_HTTP" >&2
  exit 1
fi

RUNTIME_JSON="$(curl -fsS -c "$COOKIE_JAR" -b "$COOKIE_JAR" "$BASE_API/tasks/runtime")"
if ! python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d.get("mode")=="ONLINE", d' "$RUNTIME_JSON"; then
  echo "错误：/tasks/runtime 未返回 ONLINE 模式: $RUNTIME_JSON" >&2
  exit 1
fi

# 获取最新 CSRF 退出登录，不残留多余会话
CSRF_JSON_OUT="$(curl -fsS -c "$COOKIE_JAR" -b "$COOKIE_JAR" "$BASE_API/auth/csrf")"
read -r CSRF_HEADER_OUT CSRF_TOKEN_OUT < <(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); print(d["headerName"], d["token"])' "$CSRF_JSON_OUT")
curl -sS -o /dev/null -c "$COOKIE_JAR" -b "$COOKIE_JAR" -X POST \
  -H "$CSRF_HEADER_OUT: $CSRF_TOKEN_OUT" \
  "$BASE_API/auth/logout" >/dev/null 2>&1 || true

# 13. 汇总卡片输出
TAILSCALE_IP="$(tailscale ip -4 2>/dev/null | head -n 1 | tr -d '[:space:]' || true)"
BACKEND_PID_OUT="$(cat "$BACKEND_PID_FILE" 2>/dev/null || echo "unknown")"
FRONTEND_PID_OUT="$(cat "$FRONTEND_PID_FILE" 2>/dev/null || echo "unknown")"
VECTOR_COUNT="$(docker exec "$CONTAINER_NAME" sh -c 'PGPASSWORD="$POSTGRES_PASSWORD" psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tAc "SELECT count(*) FROM retrieval_index_entry WHERE profile_id = '\''zhku-live-demo-online-1024'\'' AND embedding_1024 IS NOT NULL"' 2>/dev/null | tr -d '[:space:]' || echo "unknown")"
CHUNK_COUNT="$(docker exec "$CONTAINER_NAME" sh -c 'PGPASSWORD="$POSTGRES_PASSWORD" psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tAc "SELECT count(*) FROM knowledge_chunk"' 2>/dev/null | tr -d '[:space:]' || echo "unknown")"

echo ""
echo "======================================================================"
echo "  ZhkuAgent 全量 1,281 条 ONLINE 真机联调环境已就绪"
echo "======================================================================"
echo "  运行模式       : ONLINE (qwen-plus / qwen3-rerank -> qwen3.7-text-rerank)"
echo "  隔离数据库     : $CONTAINER_NAME (127.0.0.1:${DB_PORT}/${DB_NAME})"
echo "  入库数据量     : 切片 ${CHUNK_COUNT} 条 / 有效 1024 维向量 ${VECTOR_COUNT} 条"
echo "  本机浏览器入口 : http://127.0.0.1:${FRONTEND_PORT}/rules"
if [ -n "$TAILSCALE_IP" ]; then
  echo "  Tailscale 手机 : http://${TAILSCALE_IP}:${FRONTEND_PORT}/rules"
else
  echo "  Tailscale 手机 : 未检测到 Tailscale IPv4"
fi
echo "  测试账号 / 密码: ${DEMO_LOGIN_VAL} / ${DEMO_PASS_VAL}"
echo "  进程 PID       : 后端=${BACKEND_PID_OUT} (8124) | 前端=${FRONTEND_PID_OUT} (3000)"
echo "  日志路径       : $BACKEND_LOG"
echo "                   $FRONTEND_LOG"
echo "  停止服务       : $SCRIPT_DIR/stop-live-demo.sh"
echo "======================================================================"
