# Issue Tracker & Wayfinding

- **PRs as a request surface: no.** 本仓不把外部 PR 当作需求 triage 入口，Issue 与规格统一通过 `gh` CLI 维护。
- **标签边界**：仓库实际标签以 `gh label list` 为准；Triage 角色标签（`needs-triage`、`needs-info`、`ready-for-agent`、`ready-for-human`、`wontfix`）与 `/wayfinder` 标签（`wayfinder:map` / `research` / `prototype` / `grilling` / `task`）互相独立，禁止混用或擅自发明额外标签。
- **Wayfinding 协议**：单个 `wayfinder:map` Issue 承载 Notes / Decisions-so-far / Fog，子任务通过 GitHub sub-issue 关联（无权限时回退为 map 任务清单 + 子 Issue 顶部 `Part of #<map>`）；认领首个写操作必须执行 `--add-assignee @me`，解决后评论结论、关闭并把要点链接追加至 map 的 Decisions-so-far。
- **GitHub Dependencies API 暗坑**：写入原生阻塞依赖 `POST repos/<owner>/<repo>/issues/<child>/dependencies/blocked_by -F issue_id=<blocker-db-id>` 时，必须传 blocker 的**数字数据库 `.id`**（`gh api repos/<owner>/<repo>/issues/<n> --jq .id`），绝不能传 `#number` 或 `node_id`；不可用时回退在子 Issue 顶部写 `Blocked by: #<n>`。
