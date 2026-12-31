# ZhkuAgent 前端设计规范（DESIGN.md）

> **核心定位**：学生端前端（`agent/frontend/`）是可信、克制的数字版《学生手册》查证工作台——**不是**泛娱乐 AI 聊天机器人，**不是**传统教务管理系统。

## 1. 源码真相源与自动化门禁

以下具体定义直接以代码和自动化测试为准，本文不再重复罗列：

- **设计令牌与主题映射**：[`agent/frontend/src/styles/tokens.css`](agent/frontend/src/styles/tokens.css)、[`agent/frontend/tailwind.config.js`](agent/frontend/tailwind.config.js)
- **UI 原语与学生端页面**：`agent/frontend/src/components/ui/`、`agent/frontend/src/components/rule-check/`、`agent/frontend/src/views/`
- **已自动化的硬护栏**（CI 必跑）：
  - [`agent/frontend/tests/design-guardrails.test.mjs`](agent/frontend/tests/design-guardrails.test.mjs)：锁定 Tailwind v3 与 `preflight: false`、禁止重型 UI/状态库、禁止硬编码色值/Tailwind 默认调色板/字符伪图标/装饰 Emoji/巨型报错框、校验外链 `noopener noreferrer` + `no-referrer`、存储隔离、`prefers-reduced-motion` 与全部运行时/测试钩子。
  - [`agent/frontend/tests/rule-agent-contract.test.mjs`](agent/frontend/tests/rule-agent-contract.test.mjs) & [`rule-task-history.test.mjs`](agent/frontend/tests/rule-task-history.test.mjs)：强制 V3 契约、UTF-16 跨度、`checksum` 与原题/`originalToken` 不入 `sessionStorage`/`localStorage`。
  - [`knowledge/scripts/verify_replay_css.py`](knowledge/scripts/verify_replay_css.py)：逐字节校验离线回放页（`RuleCheckReplayView.vue`）CSS 零破坏与入口隔离。

## 2. 不可替代的设计与业务红线

- **技术选型背景**：在 Vite 4 下继续锁定 Tailwind CSS v3（关闭 Preflight），规避 v4 原生二进制在 Alpine / Windows 下的兼容性风险及对离线回放页的全局重置破坏。
- **页头 1+1 与首屏聚焦**：首页顶部只保留 `<h1>` 主标题 + 单句短副标题（≤ 28 字），首屏前 40% 留给核心输入或查证结论，不堆叠眉标、横幅或同质化多联功能卡。
- **清透瓷白与统一圆角克制排版**：结论与依据沿清透瓷白画布排布，提示条与原文高亮统一四边圆角柔和底（不用左直角硬竖线），动效克制在 `260ms–320ms`；失败/撤回/受理未知统一用紧凑内联提示，不霸屏；最近查证留存说明、原文 `unknownItems` 与账号 UUID 下沉或折叠展示；账号页采用顶部身份锚点 + 分组列表，默认折叠「修改密码」，并将「退出登录」置于底部危险项。
- **范围隔离与业务诚实底线**：前端改造严禁改动 `knowledge/` 后端接口与证据重验逻辑；严禁拦截闲聊硬编回复，严禁伪造加载进度百分比、置信度打分或虚构条文；必测 `1440×900` 与 `390×844` 双视口可用性。
- **测试断言纪律**：随布局或文案升级同步调整前端/浏览器测试时，严禁跳过、注释或弱化安全与 V3 契约断言。
