# ZhkuAgent 前端设计规范（DESIGN.md）

> **权威性声明**：本文件是 ZhkuAgent 学生端前端（`agent/frontend/`）的唯一视觉、交互、Tailwind 配置与工程护栏真相源。任何前端改造、组件重构或样式调整均须以此为准。
> **核心定位**：可信、克制的数字版《学生手册》查证工作台——**不是**泛娱乐 AI 聊天机器人，**不是**传统教务管理系统。

---

## 1. 适用范围与隔离边界

### 1.1 锁定覆盖范围（4 大模块）
1. **首页空态与输入栏**：`RuleWelcome.vue`、`RuleComposer.vue`、`RuleHeader.vue`（含常规模式、模拟模式、HTTP fixture 模式、模式读取失败态）。
2. **查证工作台全状态**：`RuleCheckView.vue`、`RuleAnswer.vue`、`RuleClarification.vue`、`RuleEvidence.vue`、`RuleLogin.vue`（含加载/轮询/停止、单选澄清、完整/部分/零依据结论、网络异常/受理未知/404-409 双通道撤回、401 会话失效与内嵌登录、最近查证与恢复）。
3. **来源核对 / 原文面板**：`RuleOriginal.vue` 及双栏/抽屉接线（含加载中、逐字 `<mark>` 高亮、安全原件外链与缺失分支、`unknownItems` 说明、网络重试）。
4. **独立认证与账号信息页**：`RuleAccount.vue` 的 `login` / `register` / `account` 三种模式（含保持登录、改密、退出、注册/改密成功与结果未知提示、登录未知锁定态）。

### 1.2 明确排除与隔离红线
* **离线回放页（`RuleCheckReplayView.vue`，`VITE_ENTRY_MODE=replay`）**：本规范**不重构**其布局与业务文案。回放保留既有 `PasswordInput.vue`，并共享 `base.css`、`App.vue` 与 `body.rule-check-page`。全局样式与 Tailwind 引入必须保证对其**零破坏**。
* **后端独立网页（`knowledge/` 下 `/zhku/local-preview` 与 `/zhku/local-admin`）**：由 Spring 直接返回内嵌 HTML，完全不在本规范覆盖范围内。

---

## 2. 技术栈与 Tailwind CSS v3 接入规范

* **工程基线**：保留现有 Vue 3 + Vue Router 4 + Vite 4（`4.5.14`）+ 原生 CSS 令牌架构，不引入重型组件库或 Pinia/Vuex。
* **Tailwind 版本锁定**：使用 **Tailwind CSS v3**（`tailwindcss@^3` + `postcss` + `autoprefixer`）。禁止在 Vite 4 下强行接入 `@tailwindcss/vite` v4 或引入未经 Alpine/Windows 验证的 v4 原生二进制依赖。
* **必须关闭全局 Preflight**：在 `agent/frontend/tailwind.config.js` 中显式配置 `corePlugins: { preflight: false }`，依赖现有 `base.css` 做基础重置，并在学生端容器（`.za-shell`）内做克制局部重置，防止破坏离线回放页与独立表单样式。
* **工程留痕**：首次接入 Tailwind 依赖时，须按根 `AGENTS.md` 记入 Engineering Ledger，并同步更新 `agent/frontend/README.md` 的构建与依赖基线说明。
* **必测视口**：桌面端 `1440×900`、移动端 `390×844`。

### 2.1 `agent/frontend/src/styles/tokens.css`（唯一令牌源）

所有组件与 Tailwind 主题扩展均引用以下 CSS 变量，**严禁在组件内硬编码旧科技蓝 `#2f6fe4`、账号深青色 `#205b78` 或任意临时色值**。

```css
:root {
  /* 表面层级（Surface Hierarchy） */
  --za-bg-canvas: #F7F5F0;         /* L0：暖纸页面底色 */
  --za-bg-surface: #FFFFFF;        /* L1：独立圆角主卡片 */
  --za-bg-subtle: #F2EFE9;         /* L2：条文摘录、次级容器、输入框静默底 */
  --za-bg-hover: #ECE8DF;          /* 轻量交互悬停态 */

  /* 墨色层级（Ink） */
  --za-ink-primary: #181A18;       /* 主标题、核心结论 */
  --za-ink-secondary: #4A504B;     /* 正文、摘录、标签 */
  --za-ink-muted: #767D77;         /* 弱化备注、页脚免责、占位符 */
  --za-ink-inverse: #FAF9F6;       /* 深色按钮文字 */

  /* 品牌强调色（严格控制全屏面积占比 < 3%） */
  --za-accent: #173B2E;            /* 主强调：深林绿（主按钮、激活态、焦点环） */
  --za-accent-hover: #1F4E3D;      /* 主强调悬停 */
  --za-accent-soft: #E8F0EC;       /* 极浅林绿底（行内引用、选中指示） */

  /* 语义状态色（低饱和克制态，禁止高饱和大色块） */
  --za-status-ok-fg: #173B2E;
  --za-status-ok-bg: #E8F0EC;
  --za-status-warn-fg: #7A4F10;    /* 部分确认 / 暂时无法确认 / 资料缺口 */
  --za-status-warn-bg: #FBF6EC;
  --za-status-warn-border: #E8D5B0;
  --za-status-danger-fg: #8E2C24;  /* 失败 / 撤回 / 退出登录 */
  --za-status-danger-bg: #FDF2F1;
  --za-status-danger-border: #EBC8C4;
  --za-mark-bg: #F6E9C3;           /* 原文逐字高亮底色（深墨字高对比） */

  /* 边框与极轻阴影 */
  --za-border-hairline: rgba(24, 26, 24, 0.08);
  --za-border-strong: rgba(24, 26, 24, 0.16);
  --za-shadow-card: 0 1px 2px rgba(24, 26, 24, 0.04), 0 4px 16px rgba(24, 26, 24, 0.03);
  --za-shadow-popover: 0 8px 24px rgba(24, 26, 24, 0.08);

  /* 排版 */
  --za-font-sans: "Plus Jakarta Sans", "Inter", "Noto Sans SC", -apple-system, BlinkMacSystemFont, sans-serif;
  --za-font-mono: "JetBrains Mono", ui-monospace, SFMono-Regular, monospace;

  /* 布局与动效 */
  --za-max-width: 1240px;
  --za-radius-sm: 8px;
  --za-radius-md: 12px;
  --za-radius-lg: 16px;
  --za-ease: cubic-bezier(0.22, 1, 0.36, 1);
  --za-duration: 280ms;            /* 严格处于 260ms~320ms 区间 */
}

/* 统一键盘焦点：深林绿焦点环，禁用浏览器默认蓝框 */
.za-shell :focus-visible,
.za-account-shell :focus-visible,
.za-portal:focus-visible,
.za-portal :focus-visible {
  outline: 2px solid var(--za-accent);
  outline-offset: 2px;
}

@media (prefers-reduced-motion: reduce) {
  .za-shell *, .za-account-shell *, .za-portal, .za-portal * {
    animation-duration: 0.01ms !important;
    transition-duration: 0.01ms !important;
    scroll-behavior: auto !important;
  }
}
```

### 2.2 `tailwind.config.js` 令牌映射规范
在 `theme.extend` 中将上述变量映射为语义类（如 `border-default`、`ring-accent`、`bg-canvas`、`bg-surface`、`bg-subtle`、`text-ink`、`text-ink-secondary`、`text-ink-muted`、`bg-accent`、`text-accent`、`border-hairline`、`shadow-card`、`max-w-za`、`ease-za`、`duration-za`），禁止在模板中使用 Tailwind 默认调色板（如 `bg-blue-600`、`text-amber-500`、`bg-slate-100`）。

### 2.3 学生端 UI 原语与 Portal

`src/components/ui/` 使用 Vue SFC 和 JavaScript，学生端全量页面（顶栏、首页、输入栏、查证工作台、原文面板、认证与账号页）统一通过以下原语与 `@lucide/vue` 线性图标渲染，禁用纯字符图标（`↑`、`↗`、`⌄`、`•`、`←`）。业务组件继续管理权限、任务状态和账号状态；`.rule-app` 仅通过零特异性 `:where(.rule-app :is(button, input, textarea)) { font-family: inherit; }` 继承字体族，避免覆盖 Tailwind 原语的字重与字号。

| 原语 | 用法 |
| --- | --- |
| `UiButton` | `primary / secondary / ghost / danger / link` 与 `sm / md / icon / icon-sm`。默认产生 `type="button"` 的原生按钮，表单显式传 `type="submit"`；通过 `element` 访问底层元素。 |
| `UiBadge` | `neutral / accent / ok / warn / danger`，用于简短状态、适用条件、问题标签与身份标签。 |
| `UiNotice` | `info / warn / danger / ok`，使用 Lucide 状态图标并支持 `role` 和 `#action`。 |
| `UiDisclosure` | 原生 `details` 和直接子元素 `summary`，摘要放在 `#summary`；保留 `open`、`toggle` 与 `element`，覆盖依据区、校验详情与原文说明。 |
| `UiPopover` | Radix Vue v1 管理定位、外部点击、Escape 和焦点恢复。用 `#trigger` 提供一个可聚焦控件，`v-model:open` 控制状态，`align` 和 `width` 调整位置与宽度；顶栏协调两块浮层的互斥。 |
| `UiInput`、`UiTextarea` | 原生字段属性和事件透传，支持 `value`、`v-model` 与 `element`（供 `RuleComposer` 自动测高与表单自动化赋值）。内嵌登录通过 `UiInput` 与 `UiButton` 保留密码显隐并统一 `16px` 输入字号。 |

Radix 将内容挂到 `body`，浮层根节点用 `.za-portal` 恢复学生端的 `14px/1.6` 排版、深林绿键盘焦点和减少动态效果设置。面板使用白色表面、12px 圆角及 `--za-shadow-popover`，由 Radix 的碰撞定位限制在可用视口内。

---

## 3. 四大模块页面与全状态交互规格

### 3.1 全局顶栏（`RuleHeader.vue`）
* 高度 `60px`，最大宽 `1240px`，底边 `1px solid var(--za-border-hairline)`，首页、查证工作台与账号页视觉统一。
* **左区**：`28×28px` 深林绿圆角方标（白字 `Z`）+ `ZhkuAgent` + 弱化副标 `校园规则查证`。
* **右区**统一为 `34px` 高、`13px` 字号，使用同一细边框与悬停反馈。
  1. **「最近查证」轻量下拉入口**：有记录时展示文字按钮与计数徽标（如 `最近查证 2`）。点击展开 L1 浮层（`max-width: 320px`），列出最多 5 条记录。同会话原题仅存于内存，列表按字素簇以 16 个字符为显示上限（不截断组合 emoji），超长加 `…` 并以 `title` 提供全文。跨刷新显示 `查证记录 · HH:mm`。“本标签页约 15 分钟有效、退出或换号清除、不跨设备”集中在浮层底部，以 `12px` 弱化文字展示一次。
  2. **「新提问」按钮**：仅对话态显示，细线 `<button>`，任务忙时禁用。
  3. **身份按钮**：保留 `identity-button` 与 `aria-label="账号信息：学生查证身份"`，默认不平铺「退出登录」，点击浮层内提供当前账号、进入 `/account` 与「退出登录」。

### 3.2 首页空态与输入栏（`RuleWelcome.vue` + `RuleComposer.vue`）
* **页头 1+1 铁律**：首屏顶部仅保留「`<h1>` 主标题 + 单句短副标题（≤ 28 字）」，彻底删除无意义蓝色菱形/`+` 图标与多余眉标。
  * 主标题：`校园规则，直接问。`
  * 副标题：`查选课、学分与毕业规定，每条结论附《学生手册》依据。`
* **首屏前 40% 聚焦**：居中 L1 输入卡（`max-width: 760px`，`padding: 20px 24px`，`radius: 16px`），多行文本域（`maxlength=2048`，裸 Enter 提交、Shift+Enter 换行）。
* **发送按钮**：首页与对话共用 `.send-button`，首页为 `44×44px` 正圆，对话底栏为 `36×36px` 正圆。箭头居中，`padding: 0`，深林绿填充，空白或禁用时降透明度。
* **例题引导**：输入框下方单行自然排列例题胶囊（随内容宽度伸缩，禁止拉伸为等宽方块）；点例题填入草稿不直接强发。模拟模式 / HTTP fixture 披露与模式读取失败提示采用单行紧凑 `InlineStatusNotice`，不占大块高度。
* **底部免责**：页面最底 `<footer>` 单行 `12px` 弱化文字，全页仅此一处。

### 3.3 查证工作台全状态（`RuleCheckView.vue` / `RuleAnswer.vue` / `RuleClarification.vue` / `RuleEvidence.vue` / `RuleLogin.vue`）

问题标题、状态胶囊、结论、正文与依据直接排在 L0 暖纸画布上，以字重、`24px / 28px` 留白和分区间的发丝线组织结构。问题栏保留去首尾空白的完整原题，单行视觉省略，`title` 提供原文。报告滚动区的顶部 `16px` 与底部 `24px` 以渐隐衔接边缘，起止处预留等量内边距。

报告区的 L1 浮起表面用于澄清选择卡、输入卡与原文面板。常规卡片圆角为 `14–16px`，普通按钮、标签与轻区块为 `10px`，徽标与单选芯片为 `999px`。底部输入栏采用 `26px` 圆角，单行为 `52px` 高，多行按内容增长至约 `140px`，随后在文本域内滚动。终态输入栏下方显示「新问题将独立查证，不会自动沿用上一题条件。」与全局免责声明，两条说明紧凑相邻。

| 工作台状态 | 视觉与交互规范 |
|---|---|
| **无身份 / 会话失效 / 非 USER** | 复用内嵌 `RuleLogin.vue` 独立 L1 居中卡（`max-width: 440px`），风格与 `RuleAccount.vue` 完全一致；核对中、登录未确认、退出未确认与非 `USER` 限制均用单行紧凑提示条，不霸屏。 |
| **加载、轮询与停止中** | 提交或轮询（`ACTIVE`）时，展示单行呼吸点与「正在查证相关规则…」，右侧附细线按钮「停止本次查证」。**严禁伪造进度条、百分比或阶段打点**。收到停止回执后切换为「正在停止… / 已收到停止请求，正在确认本轮状态…」，直至服务端快照确认终态。 |
| **等待澄清（`WAITING_USER`）** | 存在待确认条件时渲染白色 L1 `.clarification-form`，保留原生 `<input type="radio">` 语义但视觉隐藏默认圆点，改用自绘深林绿选中环与随内容宽度换行的单选芯片，提供 `UiButton` 驱动的「确认并继续」与「改问其他问题」。未选、忙或有待确认请求时禁用「确认并继续」。表单可自动滚入视野，活跃期间收起底部输入栏。 |
| **完整 / 部分 / 零依据结论** | 顶部 `UiBadge` 状态胶囊（带 `@lucide/vue` 线性图标：`已找到依据` 深林绿 / `部分确认` 与 `尚无法确认` 淡琥珀）与 `<h2>` 核心结论。`answer-title` 钩子位于纯文本 span，浅林绿 `UiButton` `inline-ref` 角标紧随句末不掉行。点击直接展开并定位对应依据。结论正文与条文摘录行高为 `1.7`。多主张共享的 `claim.when` **保序去重**，以 `UiBadge` 行内标签展示。 |
| **资料缺口与下一步** | 资料缺口、处理失败、范围限制、冲突与回放未覆盖均保留说明和「下一步」，合并为单一轻提示块（标签使用 `UiBadge` + Lucide 图标）。活跃澄清表单接管重复的 `CLARIFICATION` 说明，其他状态仍展示该说明。`publishedVersion` 旧版与 `ENGINEERING_REPLAY` 提示以弱化标签呈现。 |
| **依据与原文区** | 有证据时统一通过 `UiDisclosure`（底层原生 `<details>/<summary>`）呈现为 **「依据与原文（N 条）」**，零证据时省略该区域。每条显示依据编号、`UiBadge` 版本与用途、暖灰色逐字摘录（`evidence-quote`）与 `UiButton` 动作「在原文中定位」（带 `ArrowUpRight` 图标，`open-original`）。条目间留 `16px` 并用 `1px` 发丝线分隔，选中条目使用深林绿细描边、4% 暖绿底和 `12px` 圆角。`原文位置（第 X–Y 字符）`、`校验摘要` 与校验说明收进默认折叠的 `UiDisclosure`「校验详情」。 |
| **网络故障 / 受理未知 / 409-422** | 全部使用紧凑 `UiNotice`（单行/双行高度，严禁 `min-height: 190px` 级大框）+ `UiButton` 细线操作按钮：查询未确认与超时提供「继续查询」；写请求未知锁定新提交，提供「查询原请求」与「不再等待本次结果」；409/422 给出明确原因短句。 |
| **404 / 409 双通道撤回** | 快照 404/409 回到欢迎页并展示单行 `UiNotice` 撤回提示「旧结果已撤回，请重新查证」；原文 404/409 自动关闭原文面板，在结果区替换为紧凑 `UiNotice` 警告条「依据已变化 / 上一轮结果已暂停展示」，仅当存在 `lastQuestion` 时提供「用原问题重新查证」。 |
| **恢复最近查证** | 点击恢复立即关闭右侧原文面板、置忙并禁用输入与历史按钮；成功时同会话未刷新显示内存原题，跨刷新显示明确状态标识「已恢复的查证任务」；404/409 移除过期条目并给单行提示，其他失败保留条目提示稍后重试。 |

### 3.4 来源核对 / 原文面板（`RuleOriginal.vue`）
* **桌面端（`≥ 1024px`）**：
  * 关闭原文时：主工作台居中（`max-width: 820px`）。
  * 打开原文后：平滑过渡（`280ms var(--za-ease)`）为 `max-width: 1240px` 的平衡双栏网格（左 `minmax(0, 1.3fr)`、右 `minmax(360px, 0.9fr)`，`gap: 24px`）。
  * **独立滚动**：工作台使用 `100dvh` 内扣除顶栏与页脚后的空间。左侧 `.conversation-scroll` 独立滚动，输入栏固定在左列底部。原文 L1 卡片顶端对齐，加载、错误和短原文按内容定高，长原文在可用高度内独立滚动。
* **移动端（`< 1024px`，重点验证 `390×844`）**：
  * 切换为 **Bottom Sheet 底部抽屉**（`height: 82dvh`，顶部圆角 `16px`，轻暗遮罩，右上「关闭」按钮）。文档名（限两行）下方用紧凑 1–2 行内排版本、单行省略的条款定位、记录页码与单行省略的条款标题，超长元信息提供默认折叠的「展开完整定位信息」；打开后必要时自动将 `<mark>` 滚入可见区域，保证首屏约七成留给含 `<mark>` 的正文，元信息继续使用 `<dl>` 与 `original-page` 钩子。
* **生命周期强绑定**：新提问、恢复另一任务、404/409 撤回、退出或换号时**必须同步关闭面板**并使旧任务在途请求失效。
* **内部层级**：顶行「来源核对 · 原文」与「关闭」，其后依次为文档名、元信息、L2 摘录正文。桌面元信息采用两列布局。正文用 `--za-mark-bg` 高亮 `<mark>`（`original-mark`）。校验通过的安全 HTTPS 链接以「打开原件」展示（`rel="noopener noreferrer"` 与 `referrerpolicy="no-referrer"`）。`unknownItems` 收在底部默认折叠说明（`original-notes`）。加载和失败都用紧凑内联态，失败时提供「重试原文」。

### 3.5 独立认证与账号信息页（`RuleAccount.vue`）
* 复用统一顶栏气质，在 L0 暖纸底面居中呈现 L1 卡片（`max-width: 480px`，`padding: 32px`），保留顶部细线返回入口「← 返回规则查证」。
* **统一交互规范**：所有输入框高 `42px`、圆角 `10px`、带清晰 placeholder 与深林绿 `:focus-visible`；主按钮（「登录」「注册」「修改密码」）采用深林绿 `--za-accent` 填充（宽 `100%`）；错误与结果提示统一展示在表单内紧凑 `p.feedback[role="status"]` 或标题下紧凑单行条（覆盖 `registered=1`、`changed=1`、`changeUnknown=1`）。
* **异常锁定态**：登录结果未知时锁定重复提交，内联呈现「核对登录状态」；退出未知呈现「重试退出」。
* **账号信息与 UUID 降噪（`accountMode: account`）**：
  * 顶部突出展示「账号名」；`用户 ID（UUID）` 保留在首个 `<dl>` 的相邻 `<dt>用户 ID</dt><dd>` 中（兼容 `persistent-login-browser.mjs` 严格文本校验），通过 `12px` 等宽浅灰字与一键复制图标降噪，下沉至信息区次要行。
  * 「退出登录」与「修改密码」物理分离：独立放在卡片最底部带 `1px` 分割线的危险操作区，采用克制的危险细线按钮（`--za-status-danger-fg` + 细边框），严禁紧贴主按钮左下角。

---

## 4. Coding Agent 硬护栏（严禁逾越）

### 4.1 数据、安全与隐私不可变红线
1. **后端与 V3 契约不动**：严禁改动 `knowledge/` 下的后端接口与证据重验逻辑；保留 `rule-agent-contract.js` 全部 V3 字段校验、UTF-16 跨度校验、完整 `checksum` 校验与安全 URL 白名单。
2. **本地缓存隐私红线**：`rule-task-history.js` 严禁将用户提问正文或 `originalToken` 写入 `sessionStorage` / `localStorage`。同标签页未刷新时的原题展示只允许使用随退出/换账号即刻清空的纯内存 Map。
3. **禁止伪造业务与置信度**：禁止前端拦截“你好”等闲聊硬编回复；禁止编造进度百分比、置信度分数（数字、进度条、标尺均禁）或虚构条文。

### 4.2 测试钩子与运行时类名保护规则
基于现有测试套件扫描结果，切换 Tailwind v3 时必须遵守以下两条规则：

* **规则 A（保留运行时与定位钩子）**：以下选择器/属性参与运行时行为或自动化定位，**禁止删除或改名**：
  * 运行时 JS 依赖：`.conversation-scroll`、`.clarification-form`、`.evidence-panel--selected`、`body.rule-check-page`
  * 输入与表单 ID：`#question-home`、`#question-next`、`#account-username`、`#account-password`、`#confirm-password`、`#current-password`、`label.remember input[type=checkbox]`、`p.feedback[role=status]`、首个 `<dl>` 的 `<dt>/<dd>`（`账号`、`用户 ID`）
  * 核心语义/测试钩子：`answer-title`、`answer-status`、`evidence-quote`、`no-claim`、`open-original`、`original-mark`、`original-page`、`identity-button`、`inline-ref`、`retry-original`、`data-testid="logout"`，以及提交按钮含「提交」的 `aria-label`、账号卡 `.account-card form button[type=submit]` 与内嵌登录 `.rule-login button[type=submit]`。
* **规则 B（处理全串 `class="..."` SSR 断言）**：`agent/frontend/tests/rule-task-page.test.mjs` 对 `composer composer--hero`、`conversation-scroll`、`composer-bottom`、`composer composer--bottom`、`composer-note`、`clarification-form`、`issue-next-step`、`original-panel` 使用了完整 `class` 串匹配。
  * **默认做法**：通过 CSS 规则（或 `@apply`）为这些精确语义类名挂样式，不在模板中污染其 `class` 属性。
  * **同步更新要求**：凡按本规范执行「隐藏零证据空折叠区」「合并资料与证据区」「删除冗余的『自然语言提问即可』提示」等结构/文案升级时，**必须在同一提交中同步更新** `agent/frontend/tests/rule-task-page.test.mjs` 与 `knowledge/src/test/browser/rule-agent-e02-page-live.mjs` 的对应断言，**严禁跳过、注释或弱化安全/契约断言**。

---

## 5. 交付前强制自检清单（PR / Checkpoint 必过）

### 一、反 AI 味：布局、视觉与交互自检
- [ ] **暖纸报告流**：问题、状态、结论与依据直接沿暖纸画布，用 `24px / 28px` 留白形成层次？报告区的澄清、输入与原文面板以 L1 白色表面浮起，滚动边缘柔和且首尾内容完整可读？
- [ ] **非窄列单流 / 失衡留白**：桌面主内容区不超过 `1240px`（`--za-max-width`），展开原文后为视觉重量平衡的双栏工作台，账号页居中卡片比例舒展？
- [ ] **非同质化多联卡片**：首页与工作台无“通用线性图标 + 等字数宣传废话”的并列卡，模块按查证权重清晰区分主次？
- [ ] **拒绝廉价科幻与无关装饰**：已彻底剔除旧科技蓝 `#2f6fe4`、账号深青 `#205b78`、悬浮黄色最近查证胶囊、无意义蓝色 `+` 图标、纯字符伪图标（`↑`/`↗`/`⌄`/`•`）、浏览器默认单选圆点、霓虹渐变、重毛玻璃及无关 Emoji（如 🚀、✨）？
- [ ] **拒绝巨型报错框霸屏**：网络失败、503、404/409 撤回、受理未知与原文失败均采用局部轻量 `InlineStatusNotice` + 细线重试入口，无 `min-height: 190px` 级别整块高盒？
- [ ] **动效克制且合规**：动画控制在 `260ms~320ms`、`cubic-bezier(0.22, 1, 0.36, 1)`，且完整支持 `prefers-reduced-motion: reduce`？
- [ ] **控件尺寸与样式隔离**：顶栏三个右侧控件统一为 `34px` 高、`13px` 字号？首页与对话发送按钮分别为 `44×44px` 和 `36×36px` 正圆？单行底栏约 `52px`，多行增长有上限，键盘焦点使用深林绿 `:focus-visible`？Tailwind v3 已关闭 `preflight`，颜色引用现有令牌，离线回放视图 CSS 与基线逐字节一致？

### 二、文案、证据与展示禁区自检
- [ ] **页头 1+1 铁律**：首页顶部仅为「主标题 `<h1>` + 单句短副标题（≤ 28 字）」，杜绝“眉标/胶囊 + 主标题 + 长副标题”三层叠罗汉？
- [ ] **首屏前 40% 干净聚焦**：首屏前 40% 留给核心输入或查证结论，顶部未堆叠黄色长横幅、预设方格或重复控制盒？
- [ ] **澄清与脚注**：活跃澄清态收起底栏且隐藏重复澄清提示，其余 issue 保留？终态独立查证提示与全局免责声明紧凑相邻，最近查证的留存说明仅出现在浮层底部？
- [ ] **边界与免责不前置铺陈**：最近查证限制说明、原文 `unknownItems`、账号 UUID 均已收敛为下拉底部/折叠项或 `12px` 弱化备注，不抢占首屏视觉重心？
- [ ] **列表与引用**：「依据与原文」以发丝线与留白分隔，选中才展示描边；结论末尾角标随句尾换行？原题仅存在内存，问题标题栏保留全文，最近查证的长题摘要带 `…`？
- [ ] **严禁伪造数据与置信度**：绝不伪造加载进度、结论或假条文，完全不渲染任何置信度/得分（数字、百分比、进度条、标尺均禁）；无依据时标示「暂时无法确认」且不渲染空折叠面板？
- [ ] **证据与多端细节**：相同 `claim.when` 保序去重，`<mark>` 与 UTF-16 跨度严格一致，位置和校验摘要默认折叠？切换任务时原文自动关闭？在 `1440×900` 下短原文与 503 面板按内容定高，长原文独立滚动？在 `390×844` 下抽屉元信息紧凑排布，原文占据首屏主要区域且无软键盘裁切？
