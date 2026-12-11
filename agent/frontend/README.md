# 仲园 Agent 前端（`agent/frontend/`）

学生端规则查证前端，基于 Vue 3.5.14 + Vite 4.5.14 + Vue Router 4 + Tailwind CSS v3.4.19（关闭 Preflight）+ Radix Vue v1 + `@lucide/vue`。

## 页面路由与双入口模式

- **默认学生入口（`student`）**：提供 `/rules`（规则查证工作台与原文面板）、`/login`、`/register`（支持后端可选邀请码与可配置密码长度下限策略）、`/account`；其余历史实验路由自动引导回 `/rules`。
- **离线回放入口（`VITE_ENTRY_MODE=replay`）**：保留既有 `RuleCheckReplayView.vue`，与学生端 CSS 严格隔离（CI 通过 [`verify_replay_css.py`](../../knowledge/scripts/verify_replay_css.py) 逐字节拦截漂移与样式泄漏）。
- **设计规范与自动护栏**：视觉排版与契约红线见根目录 [`DESIGN.md`](../../DESIGN.md)，自动化拦截测试位于 [`tests/design-guardrails.test.mjs`](tests/design-guardrails.test.mjs)。

## 安装、测试与双入口构建

在 `agent/frontend/` 目录执行（先用 `npm ci` 按 `package-lock.json` 安装依赖）：

```bash
npm ci
node --test tests/*.test.mjs

# 1. 构建默认学生端产物
npm run build

# 2. 构建离线回放产物并校验双入口 CSS 隔离
VITE_ENTRY_MODE=replay npm run build -- --outDir ../../target/frontend-replay-dist
python3 ../../knowledge/scripts/verify_replay_css.py \
  --student-dist dist \
  --replay-dist ../../target/frontend-replay-dist
```

> `tests/controlled-browser-fixture.mjs` 为显式离线测试夹具，不进入生产构建。

## 本地预览与部署

- **Windows 本机 Nginx 预览**：`.\start-nginx-preview.cmd -BackendPort <端口>`（仅检查配置加 `-Action Check`，停止加 `-Action Stop`，切回模式时需重新构建且不传 `-SkipBuild`）。
- **Linux Docker 一体化部署**：容器镜像配置了 `${ZHKU_CONTROLLED_BACKEND_HOST}` 与 `${ZHKU_CONTROLLED_BACKEND_PORT}`，完整三件套编排见 [`../../deploy/README.md`](../../deploy/README.md)。
