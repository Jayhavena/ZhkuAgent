# ZhkuAgent 前端设计规范（DESIGN.md）

> **权威性声明**：本文件是 ZhkuAgent 学生端前端（`agent/frontend/`）的唯一视觉、交互、Tailwind 配置与工程护栏真相源。任何前端改造、组件重构或样式调整均须以此为准。
> **核心定位**：可信、克制的数字版《学生手册》查证工作台——**不是**泛娱乐 AI 聊天机器人，**不是**传统教务管理系统。

---

## 1. 适用范围与隔离边界

### 1.1 锁定覆盖范围（4 大模块）
1. **首页空态与输入栏**：`RuleWelcome.vue`、`RuleComposer.vue`、`RuleHeader.vue`（含常规模式、模拟模式、HTTP fixture 模式、模式读取失败态）。
2. **查证工作台全状态**：`RuleCheckView.vue`、`RuleAnswer.vue`、`RuleClarification.vue`、`RuleEvidence.vue`、`RuleLogin.vue`（含加载/轮询/停止、单选澄清、完整/部分/零依据结论、网络异常/受理未知/404-409 双通道撤回、401 会话失效与内嵌登录、最近查证与恢复）。
3. **来源核对 / 原文面板**：`RuleOriginal.vue` 及双栏/抽屉接线（含加载中、逐字 `<mark>` 高亮、安全原件外链与缺失分支、`unknownItems` 说明、网络重试）。
4. **独立认证与账号信息页**：`RuleAccount.vue` 的 `login` / `register` / `account` 三种模式及共用 `PasswordInput.vue`（含保持登录、改密、退出、注册/改密成功与结果未知提示、登录未知锁定态）。

### 1.2 明确排除与隔离红线
* **离线回放页（`RuleCheckReplayView.vue`，`VITE_ENTRY_MODE=replay`）**：本规范**不重构**其布局与业务文案，但因为共享 `base.css`、`App.vue`、`PasswordInput.vue` 和 `body.rule-check-page`，所有全局样式与 Tailwind 引入必须保证对其**零破坏**。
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
.za-account-shell :focus-visible {
  outline: 2px solid var(--za-accent);
  outline-offset: 2px;
}

@media (prefers-reduced-motion: reduce) {
  .za-shell *, .za-account-shell * {
    animation-duration: 0.01ms !important;
    transition-duration: 0.01ms !important;
    scroll-behavior: auto !important;
  }
}
```

### 2.2 `tailwind.config.js` 令牌映射规范
在 `theme.extend` 中将上述变量映射为语义类（如 `bg-canvas`、`bg-surface`、`bg-subtle`、`text-ink`、`text-ink-secondary`、`text-ink-muted`、`bg-accent`、`text-accent`、`border-hairline`、`shadow-card`、`max-w-za`、`ease-za`、`duration-za`），禁止在模板中使用 Tailwind 默认调色板（如 `bg-blue-600`、`text-amber-500`、`bg-slate-100`）。

---

## 3. 四大模块页面与全状态交互规格

### 3.1 全局顶栏（`RuleHeader.vue`）
* 高度 `60px`，最大宽 `1240px`，底边 `1px solid var(--za-border-hairline)`，首页、查证工作台与账号页视觉统一。
* **左区**：`28×28px` 深林绿圆角方标（白字 `Z`）+ `ZhkuAgent` + 弱化副标 `校园规则查证`。
* **右区**：
  1. **「最近查证」轻量下拉入口**：**彻底移除页面顶部悬浮的黄色 `.mode-notice` 胶囊**。空列表时不渲染；有记录时展示克制文字按钮 + 计数徽标（如 `最近查证 2`）。点击展开 L1 浮层（`max-width: 320px`），列出最多 5 条记录（同会话未刷新显示纯内存缓存的原题前 16 字，跨刷新显示 `查证记录 · HH:mm`）；“本标签页约 15 分钟有效、退出或换号清除、不跨设备”收敛为浮层底部 `12px` 弱化备注，全页只出现一次。
  2. **「新提问」按钮**：仅对话态显示，细线 `<button>`，任务忙时禁用。
  3. **身份按钮**：保留 `identity-button` 与 `aria-label="账号信息：学生查证身份"`，默认不平铺「退出登录」，点击浮层内提供当前账号、进入 `/account` 与「退出登录」。

### 3.2 首页空态与输入栏（`RuleWelcome.vue` + `RuleComposer.vue`）
* **页头 1+1 铁律**：首屏顶部仅保留「`<h1>` 主标题 + 单句短副标题（≤ 28 字）」，彻底删除无意义蓝色菱形/`+` 图标与多余眉标。
  * 主标题：`校园规则，直接问。`
  * 副标题：`查选课、学分与毕业规定，每条结论附《学生手册》依据。`
* **首屏前 40% 聚焦**：居中 L1 输入卡（`max-width: 760px`，`padding: 20px 24px`，`radius: 16px`），多行文本域（`maxlength=2048`，裸 Enter 提交、Shift+Enter 换行）。
* **发送按钮修复**：首页态与对话底栏共用 `.send-button`，严格 `44×44px` 正圆（`padding: 0`，flex 居中箭头图标，深林绿填充，空白或禁用时降透明度，彻底杜绝椭圆变形）。
* **例题引导**：输入框下方单行自然排列例题胶囊（随内容宽度伸缩，禁止拉伸为等宽方块）；点例题填入草稿不直接强发。模拟模式 / HTTP fixture 披露与模式读取失败提示采用单行紧凑 `InlineStatusNotice`，不占大块高度。
* **底部免责**：页面最底 `<footer>` 单行 `12px` 弱化文字，全页仅此一处。

### 3.3 查证工作台全状态（`RuleCheckView.vue` / `RuleAnswer.vue` / `RuleClarification.vue` / `RuleEvidence.vue` / `RuleLogin.vue`）

弱化聊天气泡感，改用**结构化核对报告流**：上方轻质问题标题栏（L2 底色或左对齐提问头），下方展开独立 L1 主查证卡片，以 `24px / 32px` 间距组织层次，能用 `gap` 分开的避免多余 `1px` 内部分割线。

| 工作台状态 | 视觉与交互规范 |
|---|---|
| **无身份 / 会话失效 / 非 USER** | 复用内嵌 `RuleLogin.vue` 独立 L1 居中卡（`max-width: 440px`），风格与 `RuleAccount.vue` 完全一致；核对中、登录未确认、退出未确认与非 `USER` 限制均用单行紧凑提示条，不霸屏。 |
| **加载、轮询与停止中** | 提交或轮询（`ACTIVE`）时，在 L1 卡片内展示克制单行呼吸点 +「正在查证相关规则…」，右侧附细线按钮「停止本次查证」。**严禁伪造进度条、百分比或阶段打点**。收到停止回执后切换为「正在停止… / 已收到停止请求，正在确认本轮状态…」，直至服务端快照确认终态。 |
| **等待澄清（`WAITING_USER`）** | 在主卡内直接呈现问题与单选 Radio 芯片组（随内容宽度换行，禁止全宽拉伸）；未选、忙或有待确认请求时禁用「确认并继续」；右侧提供次级文字按钮「改问其他问题」。保留 `.clarification-form` 供移动端自动滚入视野。 |
| **完整 / 部分 / 零依据结论** | 顶部状态胶囊（`已找到依据` 深林绿 / `部分确认` 与 `尚无法确认` 淡琥珀）+ `<h2>` 核心结论（`answer-title`）。正文行内引用 `inline-ref` 使用浅林绿小角标，点击直接展开并滚动定位到对应依据。多主张共享的 `claim.when` 严格**保序去重**，以行内轻量标签展示，不在正文与下方重复堆砌。 |
| **资料缺口与下一步** | 存在 `issues`（资料缺口、澄清、处理失败、范围限制、冲突、回放未覆盖）时，合并为单一淡琥珀左侧细线提示块（`border-left: 3px solid var(--za-status-warn-border)`），内含说明与简洁「下一步」，禁止嵌套多层卡片；`publishedVersion` 旧版与 `ENGINEERING_REPLAY` 提示用单行弱化标签呈现。 |
| **依据与原文区（精简结构）** | **零证据时不渲染任何空折叠面板**（同步更新 E13 与 SSR 断言）。有依据时将原「本次使用的资料」与「证据详情」合二为一为单一区块 **「依据与原文（N 条）」**，条目间用紧凑行高 + `gap` 排列（不套重边框子卡），首屏仅展示：条文来源与版本 + L2 逐字摘录（`evidence-quote`）+ 单一动作「在原文中定位 ↗」（`open-original`）。`原文位置（第 X–Y 字符）`、`校验摘要` 与 `服务端按字符跨度校验` 全部收进每条依据底部的默认折叠 `<details>`「校验详情」。 |
| **网络故障 / 受理未知 / 409-422** | 全部使用紧凑 **InlineStatusNotice**（单行/双行高度，严禁 `min-height: 190px` 级大框）+ 细线操作按钮：查询未确认与超时提供「继续查询」；写请求未知锁定新提交，提供「查询原请求」与「不再等待本次结果」；409/422 给出明确原因短句。 |
| **404 / 409 双通道撤回** | 快照 404/409 回到欢迎页并展示单行撤回提示「旧结果已撤回，请重新查证」；原文 404/409 自动关闭原文面板，在结果区替换为紧凑警告条「依据已变化 / 上一轮结果已暂停展示」，仅当存在 `lastQuestion` 时提供「用原问题重新查证」。 |
| **恢复最近查证** | 点击恢复立即关闭右侧原文面板、置忙并禁用输入与历史按钮；成功时同会话未刷新显示内存原题，跨刷新显示明确状态标识「已恢复的查证任务」；404/409 移除过期条目并给单行提示，其他失败保留条目提示稍后重试。 |

### 3.4 来源核对 / 原文面板（`RuleOriginal.vue`）
* **桌面端（`≥ 1024px`）**：
  * 关闭原文时：主工作台居中（`max-width: 820px`）。
  * 打开原文后：平滑过渡（`280ms var(--za-ease)`）为 `max-width: 1240px` 的平衡双栏网格（左 `minmax(0, 1.3fr)`、右 `minmax(360px, 0.9fr)`，`gap: 24px`）。
  * **单一滚动归属**：工作台外层锁定 `height: calc(100dvh - 60px)`，仅左侧对话滚动区（`.conversation-scroll`）与右侧原文 L1 卡片内部独立滚动，底部输入栏固定于左列底部，消灭第三条页面滚动条。
* **移动端（`< 1024px`，重点验证 `390×844`）**：
  * 切换为 **Bottom Sheet 底部抽屉**（`height: 82dvh`，顶部圆角 `16px`，轻暗遮罩，右上明确「关闭」按钮），不与底部输入栏争夺纵向高度，不触发软键盘下的 `100vh` 裁切。
* **生命周期强绑定**：新提问、恢复另一任务、404/409 撤回、退出或换号时**必须同步关闭面板**并使旧任务在途请求失效。
* **内部层级**：顶行「来源核对 · 原文」+ 细线「关闭」；文档名 + 2 列紧凑元信息（规则版本、条款定位、条款标题、**记录页码** `original-page`）；L2 摘录正文与 `--za-mark-bg` 高亮 `<mark>`（`original-mark`）；校验通过的安全 HTTPS 链接以细线外链按钮展示「打开原件」（`rel="noopener noreferrer"` + `referrerpolicy="no-referrer"`）；`unknownItems` 收敛为底部默认折叠小项或 `12px` 弱化脚注；加载中与失败态均用紧凑内联态 +「重试原文」按钮。

### 3.5 独立认证与账号信息页（`RuleAccount.vue`）
* 复用统一顶栏气质，在 L0 暖纸底面居中呈现 L1 卡片（`max-width: 480px`，`padding: 32px`），保留顶部细线返回入口「← 返回规则查证」。
* **统一交互规范**：所有输入框高 `42px`、圆角 `8px`、带清晰 placeholder 与深林绿 `:focus-visible`；主按钮（「登录」「注册」「修改密码」）采用深林绿 `--za-accent` 填充（宽 `100%`）；错误与结果提示统一展示在表单内紧凑 `p.feedback[role="status"]` 或标题下紧凑单行条（覆盖 `registered=1`、`changed=1`、`changeUnknown=1`）。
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
- [ ] **非纯文字 + 1px 横线目录**：核心结论、原文核对、账号表单均用独立圆角卡片（L1）、明暗表面层级与 `24px / 32px` 间距组织，未靠密集 1px 横线堆砌纯文字列表？
- [ ] **非窄列单流 / 失衡留白**：桌面主内容区不超过 `1240px`（`--za-max-width`），展开原文后为视觉重量平衡的双栏工作台，账号页居中卡片比例舒展？
- [ ] **非同质化多联卡片**：首页与工作台无“通用线性图标 + 等字数宣传废话”的并列卡，模块按查证权重清晰区分主次？
- [ ] **拒绝廉价科幻与无关装饰**：已彻底剔除旧科技蓝 `#2f6fe4`、账号深青 `#205b78`、悬浮黄色最近查证胶囊、无意义蓝色 `+` 图标、霓虹渐变、重毛玻璃及无关 Emoji（如 🚀、✨）？
- [ ] **拒绝巨型报错框霸屏**：网络失败、503、404/409 撤回、受理未知与原文失败均采用局部轻量 `InlineStatusNotice` + 细线重试入口，无 `min-height: 190px` 级别整块高盒？
- [ ] **动效克制且合规**：动画控制在 `260ms~320ms`、`cubic-bezier(0.22, 1, 0.36, 1)`，且完整支持 `prefers-reduced-motion: reduce`？
- [ ] **样式与克制底线**：Tailwind v3 已关闭 `preflight` 且离线回放页零回归？组件仅使用 `tokens.css` 映射令牌？卡片内能用 `gap` 分开的已去除多余分割线？深林绿强调色面积 `< 3%`？键盘焦点统一为森林绿 `:focus-visible`？首页与对话 `.send-button` 实测均为 `44×44px` 正圆？

### 二、文案、证据与展示禁区自检
- [ ] **页头 1+1 铁律**：首页顶部仅为「主标题 `<h1>` + 单句短副标题（≤ 28 字）」，杜绝“眉标/胶囊 + 主标题 + 长副标题”三层叠罗汉？
- [ ] **首屏前 40% 干净聚焦**：首屏前 40% 留给核心输入或查证结论，顶部未堆叠黄色长横幅、预设方格或重复控制盒？
- [ ] **零操作说明书废话**：已删除重复输入提示；免责声明与 15 分钟本标签页说明同屏各只出现一次？
- [ ] **边界与免责不前置铺陈**：最近查证限制说明、原文 `unknownItems`、账号 UUID 均已收敛为下拉底部/折叠项或 `12px` 弱化备注，不抢占首屏视觉重心？
- [ ] **列表与依据防过度拆分**：已合并「本次使用的资料」与「证据详情」，主卡内依据用紧凑行高 + `gap` 区分，未套重边框子卡；例题、适用条件与澄清单选项均随内容宽度而非拉伸全宽？
- [ ] **严禁伪造数据与置信度**：绝不伪造加载进度、结论或假条文，完全不渲染任何置信度/得分（数字、百分比、进度条、标尺均禁）；无依据时标示「暂时无法确认」且不渲染空折叠面板？
- [ ] **证据与多端细节不越界**：多主张相同 `claim.when` 已去重；原文 `<mark>` 对比度清晰且与 UTF-16 跨度严格一致；`原文位置 / 校验摘要` 已收进默认折叠「校验详情」；任务切换/恢复时原文面板自动关闭；桌面 `1440×900` 无第三条滚动条，移动端 `390×844` 原文以 Bottom Sheet 呈现且无软键盘裁切？
