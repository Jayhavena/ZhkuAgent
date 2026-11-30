# 批次 C1 原语迁移实证

在 Linux/WSL2 上从 `f7acd38b` 冻结回放视图 CSS，基线 225 项全过。候选在 Node 20.20.2、22.23.5、24.19.0 分别通过 230 项测试和两个入口的构建。回放视图的 CSS 为 6,685 字节，候选与基线通过 `cmp`。

| 改动 | 检查结果与取舍 |
| --- | --- |
| 原生 JS 原语与 CVA | 新增五组 SSR 用例覆盖七个原语。已有工作台 SSR 断言完整通过。 |
| Radix 浮层 | 内置 Chromium 158 在 1440×900 和 390×844 均测得三个顶栏控件高 34px、字号 13px。最近查证提示 12px，面板白底、圆角 12px、入场动画 280ms。身份与历史互斥，Escape 关闭并恢复键盘焦点，点击外部关闭。 |
| 独立账号与内嵌登录 | 用同源 HTTP 夹具覆盖注册、登录、改密、退出和回放同步查证。两个视口验证三种账号模式、原生复选框、原始 UUID 和复制后图标。会话过期后验证内嵌登录的密码显隐图标、原生输入事件与提交。 |
| 共享入口代价 | 回放构建的账号路由 JS 为 34,508 gzip 字节，基线为 4,412 字节。共享入口 CSS 由 4,927 增至 10,093 字节。按 Node 24 构建产物统计，gzip 使用 Python `gzip.compress(..., compresslevel=6, mtime=0)`。 |

验收级别为 `LOCAL_FRONTEND_BUILD + LOCAL_CHROMIUM_FIXTURE + PENDING_ONLINE_EVAL`。浏览器使用现有学生任务与回放 HTTP 响应、合成账号和本机接口替身。未访问真实数据库、真实账号或外部模型，未实测 Windows 与 Alpine 构建。截图使用本机加载的 Noto Sans CJK SC 补足验收浏览器的中文字形，不改产品字体资源。

## 复现

在仓库根执行以下命令。切换 Node 20、22、24 时重复执行同一组。

```bash
root=$(pwd)
baseline=$(mktemp -d)
candidate=$(mktemp -d)
git archive f7acd38b agent/frontend \
  knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentContract.java \
  knowledge/src/test/resources/ruleagent/contract-v3-fixtures.json | tar -x -C "$baseline"
(cd "$baseline/agent/frontend" && npm ci && node --test tests/*.test.mjs && VITE_ENTRY_MODE=replay npm run build)
cd "$root/agent/frontend" && npm ci && node --test tests/*.test.mjs && npm run build
VITE_ENTRY_MODE=replay npm run build -- --outDir "$candidate"
cmp "$baseline"/agent/frontend/dist/assets/RuleCheckReplayView-*.css "$candidate"/assets/RuleCheckReplayView-*.css
```

浏览器复核使用 [用例记录](cases.json) 列出的两个现有 fixture 响应。学生构建以登录后的完整任务形成对话和最近记录，依次检查三个按钮、双浮层、三种账号路由及剪贴板。回放构建以同源登录后提交任一合成问题，确认同步结果和回放 CSS。两个视口各保留本地截图。
