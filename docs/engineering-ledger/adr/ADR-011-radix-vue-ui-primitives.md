# ADR-011 学生端 JavaScript UI 原语与 Radix Vue 浮层

## Context & Constraints

批次 C1 统一顶栏、独立认证、账号和内嵌登录的外观及原生交互接口。Vue 3.5.14、Vite 4.5.14、Tailwind 3.4.19 与关闭 Preflight 是现有 Linux/WSL2、Windows 和 Node 20 Alpine 构建约束。单人维护需要依赖锁和可局部回退的实现。账号路由由两个入口共用，离线回放视图的样式和业务契约需要保留。

## Options Considered

| 方案 | 效果及资源 | 维护与可逆性 |
| --- | --- | --- |
| 原生按钮与手写浮层 | JS 增量最小，可沿用现有页面状态 | 每个使用方需要维护焦点、点击外部、Escape 和视口边界，重复验证成本高 |
| Radix Vue v1 加本地 JS 原语 | Vue 3.5.14 满足 peer，沿用 Vite 4 和 Tailwind 3；Radix 浮层及合并工具增加前端构建体积 | 框架底座无需迁移；原语和页面迁移可随本批次一起回退 |
| 当前 Reka UI 加 shadcn-vue 工具链 | 提供更广的组件与 registry 支持；当前 Reka 的 Vue 最低版本高于锁定基线 | 需迁移 Vue 编译器与运行时，额外审查 v3 样式兼容和 CLI 的 Node 约束 |

## Decision

采用 Radix Vue v1 和 Lucide。按钮、徽标、提示、原生折叠、浮层和两类输入组件放在 [UI 原语目录](../../../agent/frontend/src/components/ui/)。保留原生表单 API 和底层 DOM 引用，用 CVA 定义变体，`cn` 合并工具类。浮层挂载到 `body`，用 `.za-portal` 恢复排版、键盘焦点和减少动态效果设置。顶栏用一个受控状态维护两个浮层互斥。

由两个入口共用的账号路由会构建原语依赖，回放视图的独立 CSS 产物保持基线字节内容。内嵌登录在宿主内适配共享密码控件。

## Rejected Rationale

- 手写浮层适合无依赖的最小页面。C1 同时需要键盘焦点恢复、窄屏贴边和互斥，继续分散实现会留下多处事件与坐标逻辑。
- Reka UI 与 shadcn-vue 的迁移需要超出 C1 的运行时、CLI 和构建矩阵验证范围。

## Revisit Trigger

仓库计划升级到 Reka 所需的 Vue 版本时重新比较。继续迁移到复杂菜单或对话框前，核对共享账号入口的包体与目标浏览器焦点行为；若新增浮层底座导致共享登录路由的 gzip JS 超过当前候选水平，先测量按用处分包的收益。

## Evidence Links

[实证报告与复现命令](../evidence/frontend-radix-vue-c1/report.md) · [指标](../evidence/frontend-radix-vue-c1/metrics.json) · [关键用例](../evidence/frontend-radix-vue-c1/cases.json)
