# ZhkuAgent 单机 2C2G Linux Docker 部署指南（全量 2025 手册受控试点）

本目录提供单台 2 核 2G Linux 云服务器的一键 Docker Compose 编排，面向全量 2025 学生手册（1,281 切片）混合检索与受控网页问答。

## 架构与资源边界

| 服务 | 内存上限 | 网络暴露 | 说明 |
| --- | --- | --- | --- |
| `postgres` (`pgvector:0.8.6-pg16-bookworm`) | `384m` | 仅 `zhku_data` 内部网络 | 单实例同端口双库：`zhkuagent_rulecheck_e2e`（规章/任务/反馈）与 `zhkuagent_rulecheck_identity`（持久身份） |
| `backend` (`ControlledPilotDockerServer`) | `960m` | 仅内网互通（不暴露宿主机端口） | `PRELOADED_FULL_HANDBOOK` + `ONLINE` + `hybrid`，旧 `/rule-check*` 与 `/tasks/runtime` 保持 `denyAll()` 封锁 |
| `frontend` (Nginx) | `96m` | 宿主机 `${ZHKU_WEB_PORT:-80}` | 托管 Vue 静态页面，反代 `/api/zhku/controlled-preview/v2/` 到 `backend` |

---

## 1. 服务器前置准备（2G Swap）

使用 GHCR 预构建镜像（推荐）可免去云服务器现场编译 Maven + Vite 的高内存峰值；但仍建议为 2C2G 机器开启 2G Swap 作为运行期安全缓冲（若改用本地 `docker compose build` 兜底编译则**强烈建议**先配置）：

```bash
sudo fallocate -l 2G /swapfile
sudo chmod 600 /swapfile
sudo mkswap /swapfile
sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
sudo sysctl -w vm.swappiness=20
echo 'vm.swappiness=20' | sudo tee /etc/sysctl.d/99-zhku-swap.conf
```

确认已安装 Docker Engine 与 Compose 插件（`docker compose version`）。

---

## 2. 准备环境变量（`deploy/.env`）

```bash
cp deploy/.env.example deploy/.env
chmod 600 deploy/.env
```

编辑 `deploy/.env`，至少填写：

- `ZHKU_DB_PASSWORD`：强口令（同时供规章库与身份库使用）；
- `DASHSCOPE_API_KEY`：阿里云百炼国内站 API Key；
- `ZHKU_IMAGE_TAG`（可选，默认 `latest`）：GHCR 预构建镜像标签，如需回滚可改为具体 `sha-<short>`；
- `ZHKU_REGISTER_INVITE_CODE`（可选）：公网小范围试用防刷邀请码；留空表示开放自助注册，配置后仅通过内部渠道发放，**严禁写入 Git 或日志**；
- `ZHKU_MIN_PASSWORD_LENGTH`（可选，范围 `8..64`）：不配置时后端默认 `16` 兼容既有核心安全契约，校园试用推荐在 `deploy/.env` 设为 `8`；
- 如前方接入域名与 HTTPS（如 Caddy / 宿主机 Nginx TLS 终结），务必将 `ZHKU_COOKIE_SECURE=true`；纯 HTTP IP 试跑保持 `false`。

> **安全提醒**：`deploy/.env` 已被 `deploy/.gitignore` 忽略，严禁提交到 Git 或在日志中打印密钥或邀请码。

---

## 3. 拉取镜像并启动数据库

### 推荐方式：直接拉取 GHCR 预构建镜像（免编译）

> **首次使用一步确认**：CI 合入 `main` 并首次推送镜像到 GHCR 后，默认可见性可能跟随仓库设置为私有或受限。请在 GitHub Packages 将 `zhkuagent-backend` 与 `zhkuagent-frontend` 两个包设为 **Public**（无需服务器登录即可直接拉取）；若保持私有包，请先在服务器使用具备 `read:packages` 权限的 PAT 执行 `echo "$GHCR_TOKEN" | docker login ghcr.io -u <github-username> --password-stdin`。

```bash
docker compose -f deploy/docker-compose.yml --env-file deploy/.env pull
docker compose -f deploy/docker-compose.yml --env-file deploy/.env up -d postgres
```

### 备选兜底：本机源码编译构建（需先按第 1 节配好 2G Swap）

```bash
docker compose -f deploy/docker-compose.yml --env-file deploy/.env build
docker compose -f deploy/docker-compose.yml --env-file deploy/.env up -d postgres
```

等待数据库进入 `healthy` 状态（首次启动会自动执行 `deploy/postgres-init/01-init-databases.sql` 创建双库并安装 `vector`/`pg_trgm` 扩展）：

```bash
docker compose -f deploy/docker-compose.yml --env-file deploy/.env ps
```

---

## 4. 首次全量 2025 手册入库（一次性命令）

将本地未入库的官方原件 `2025版学生手册2025.9.2.pdf`（或预导出的 `StructuredRuleDocument` JSON）上传到服务器工作目录外或 `deploy/data/`（已被 `.gitignore` 忽略），然后通过后端镜像的 `--ingest` 入口一次性完成 Flyway `V1–V34` 迁移、切分、向量化与 PG16 入库：

### 方式 A：直接从 PDF 原件入库（推荐）

```bash
docker compose -f deploy/docker-compose.yml --env-file deploy/.env run --rm \
  -v /path/to/2025版学生手册2025.9.2.pdf:/input/handbook.pdf:ro \
  backend --ingest \
  --input /input/handbook.pdf \
  --profile-id zhku-handbook-2025-1024 \
  --vector-cache-dir /var/zhku/vector-cache \
  --expected-sha256 dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653
```

### 方式 B：从已导出的 `StructuredRuleDocument` JSON 入库

```bash
docker compose -f deploy/docker-compose.yml --env-file deploy/.env run --rm \
  -v /path/to/handbook_2025_chunks.json:/input/handbook.json:ro \
  backend --ingest \
  --input /input/handbook.json \
  --profile-id zhku-handbook-2025-1024 \
  --vector-cache-dir /var/zhku/vector-cache
```

说明：
- `/var/zhku/vector-cache` 挂载在命名卷 `vector_cache`，重跑或换库重建时可复用已计算的 1024 维向量，避免重复调用 DashScope 计费；
- 同一 `(doc_family, doc_version, source_sha256)` 已有完整有效索引时会自动幂等跳过（输出 `INGEST_SKIPPED`）；仅在确认需要覆盖同版本内容时才追加 `--force`。

---

## 5. 启动全站与日常运维

完成入库后启动后端与前端：

```bash
# 启动 / 更新（拉取最新预构建镜像后重启变更容器）
docker compose -f deploy/docker-compose.yml --env-file deploy/.env pull
docker compose -f deploy/docker-compose.yml --env-file deploy/.env up -d

# 查看状态与健康检查
docker compose -f deploy/docker-compose.yml --env-file deploy/.env ps

# 查看后端日志（验证 CONTROLLED_PILOT_SERVER_READY 及 activeVectors）
docker compose -f deploy/docker-compose.yml --env-file deploy/.env logs -f --tail=100 backend

# 优雅停止（向 backend PID 1 发送 SIGTERM，最长等待 35s 排空任务）
docker compose -f deploy/docker-compose.yml --env-file deploy/.env stop

# 停止并移除容器（保留 pgdata 与 vector_cache 命名卷）
docker compose -f deploy/docker-compose.yml --env-file deploy/.env down
```

### 导出一周点踩错题复盘单（JSONL + Markdown，零 PII）

PG16 仅在 `zhku_data` 内网运行且不暴露宿主机端口；可直接在宿主机执行以下一行命令，从运行中的 PG16 容器联表导出最近 7 天点踩错题（含用户原话、AI 回答、核验引用与检索 Top-K 条款，自动剥离 `actor_hash` 等身份字段）：

```bash
mkdir -p deploy/backups && docker compose -f deploy/docker-compose.yml --env-file deploy/.env exec -T postgres psql -U "${ZHKU_DB_USER:-zhkuagent}" -d zhkuagent_rulecheck_e2e --no-psqlrc -tA -c "$(python3 -B knowledge/scripts/export_weekly_bad_cases.py --print-sql --include-details --days 7)" | python3 -B knowledge/scripts/export_weekly_bad_cases.py --input-json - --include-details --days 7 --out "deploy/backups/bad-cases-$(date +%Y%m%d).jsonl" --markdown-out "deploy/backups/bad-cases-$(date +%Y%m%d).md"
```

### 数据备份（规章/任务/反馈库 + 持久身份库）

```bash
mkdir -p deploy/backups
docker compose -f deploy/docker-compose.yml --env-file deploy/.env exec -T postgres \
  pg_dump -U "${ZHKU_DB_USER:-zhkuagent}" -Fc --no-owner --no-privileges zhkuagent_rulecheck_e2e \
  > "deploy/backups/rules-$(date +%Y%m%d-%H%M%S).dump"

docker compose -f deploy/docker-compose.yml --env-file deploy/.env exec -T postgres \
  pg_dump -U "${ZHKU_DB_USER:-zhkuagent}" -Fc --no-owner --no-privileges zhkuagent_rulecheck_identity \
  > "deploy/backups/identity-$(date +%Y%m%d-%H%M%S).dump"
```

---

## 6. 兼容性说明

- 既有 Windows 本机受控演示入口（`PersistentRuleCheckLocalHost` 与 `knowledge/scripts/start-controlled-manual-demo.cmd`）保持独立且不受本编排影响；
- `agent/frontend/Dockerfile` 默认 `ZHKU_CONTROLLED_BACKEND_HOST=host.docker.internal`，本编排中显式覆写为 `backend`；若仍使用历史 `agent/frontend/compose.preview.yaml` 直接挂载 `nginx.conf`，需同步在环境中提供 `ZHKU_CONTROLLED_BACKEND_HOST=host.docker.internal` 并放宽 `NGINX_ENVSUBST_FILTER`。
