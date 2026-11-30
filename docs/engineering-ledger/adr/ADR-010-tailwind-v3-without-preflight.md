# ADR-010 Tailwind CSS v3 与全局重置隔离

## Context & Constraints

批次 A 为学生端接入可离线编译的设计令牌和工具类。保留 Vue 3、Vite 4、Node 20/22/24 基线，兼顾普通 Windows 终端、Linux/WSL2 与 Node 20 Alpine 镜像。学生端、回放和账号页共享入口样式，回放的布局、验收钩子和后端接口属于兼容边界。依赖锁用于单人维护和复现。

## Options Considered

| 方案 | 能力与运行成本 | 维护与回退 |
| --- | --- | --- |
| 保留原生 CSS | 无新增构建依赖，继续手写组件样式 | 维护简单，缺少设计令牌到标准工具类的映射 |
| Tailwind v3 + PostCSS，关闭 Preflight | 编译期生成工具类，浏览器仅加载静态 CSS；沿用 Vite 4 | 新增构建依赖与扫描规则，可整体回退 |
| Tailwind v4 | 独立 PostCSS 路径可评估；专用 Vite 插件要求 Vite 5.2 及以上 | 增加原生依赖、浏览器基线与 Windows/Alpine 验证成本；Vite 升级将扩大回退范围 |

## Decision

采用 [Tailwind v3 配置](../../../agent/frontend/tailwind.config.js) 和 [PostCSS 配置](../../../agent/frontend/postcss.config.cjs)。全局关闭 Preflight，保留原生 `base.css`。`main.js` 依次加载原基础样式、[设计令牌](../../../agent/frontend/src/styles/tokens.css) 与 [Tailwind 入口](../../../agent/frontend/src/styles/tailwind.css)。本批次业务模板和回放布局仍用原样式。

## Rejected Rationale

- 原生 CSS 单独使用无法交付 DESIGN.md 要求的工具类映射。
- v4 专用插件不接受当前 Vite 4，v4 PostCSS 路径仍须为原生依赖及浏览器要求扩展验证矩阵。本批次只接入样式构建基础。

## Revisit Trigger

当仓库计划升级 Vite 并具备 Windows、Linux Alpine 和目标浏览器回归结果时，重新评估 v4。仅在共享入口的隔离方式改变且样式回归矩阵能覆盖时，重新评估重置策略。

## Evidence Links

[实证报告与复现命令](../evidence/frontend-tailwind-v3/report.md) · [指标](../evidence/frontend-tailwind-v3/metrics.json) · [检查用例](../evidence/frontend-tailwind-v3/cases.json)
