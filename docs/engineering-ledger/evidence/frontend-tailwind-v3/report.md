# 批次 A · Tailwind v3 接入验证

基线为 `defc6c93`，Node 24 下 218 项前端测试全过，学生与回放构建成功。候选在 Linux Node 20.20.2、22.23.5、24.19.0 上分别通过同一组 218 项测试，双入口均构建成功。Node 24 下另在临时目录用两份清单运行 `npm ci`，验证干净安装。

- **令牌**：32 个变量与 DESIGN.md §2.1 完全一致，每个都在主题扩展中映射。六份入口 CSS 均产出 `--za-accent`。
- **隔离**：六份入口 CSS 的既有全局规则与基线一致。新增全局通配选择器仅声明 `--tw-*`，不存在 Preflight 元素重置。生成的单类工具选择器未命中现有静态模板类。
- **回放**：三份候选回放视图 CSS 与基线逐字节一致。共享账号及学生视图产物仍会经过 Autoprefixer，存在占位符和 `user-select` 前缀差异。

验证级别为本地构建、单元测试及 SSR 夹具。浏览器像素、Windows、Alpine 镜像及真实在线 E02/E13 未验证，在线项记作 `PENDING_ONLINE_EVAL`。npm 11 报出既有 esbuild 的安装脚本审批提示，干净安装与双构建均成功。

## 复现

从 `agent/frontend/` 在 Node 20、22 或 24 运行以下命令。依赖已安装时可直接执行大括号内的验证。

```bash
npm ci && {
  node --test tests/*.test.mjs &&
  npm run build -- --outDir dist-student &&
  VITE_ENTRY_MODE=replay npm run build -- --outDir dist-replay &&
  rg -il -- '--za-accent:\s*#173b2e' dist-student/assets/*.css dist-replay/assets/*.css
}
```

解析两个入口 CSS 时，检查新增通配规则只含 `--tw-*`，并核对没有 Preflight 标题重置。基线可在独立检出 `defc6c93` 后执行同一测试及双构建命令。
