import test from 'node:test'
import assert from 'node:assert/strict'
import { readdir, readFile } from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const frontendRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const srcRoot = path.join(frontendRoot, 'src')

// 回放入口与历史共享文件保持零破坏隔离，不纳入学生端新样式约束扫描。
const REPLAY_OR_TOKEN_ALLOWLIST = new Set([
  'styles/tokens.css',
  'styles/base.css',
  'views/RuleCheckReplayView.vue',
  'components/RuleCheckFact.vue',
  'components/PasswordInput.vue',
  'App.vue',
])

const STORAGE_ALLOWLIST = new Set([
  'state/rule-task-history.js',
])

const FORBIDDEN_PACKAGES = [
  '@tailwindcss/vite',
  'pinia',
  'vuex',
  'element-plus',
  'ant-design-vue',
  'naive-ui',
  'vuetify',
]

const HEX_COLOR_RE = /#[0-9a-fA-F]{3,8}\b/
const TW_DEFAULT_PALETTE_RE = /\b(?:bg|text|border|ring|from|to|via)-(?:slate|gray|zinc|neutral|stone|red|orange|amber|yellow|lime|green|emerald|teal|cyan|sky|blue|indigo|violet|purple|fuchsia|pink|rose)-\d+\b/
const FORBIDDEN_GLYPH_RE = /[↑↗⌄•←🚀✨]/
const GIANT_ERROR_BOX_RE = /min-height:\s*(?:19\d|[2-9]\d\d)\s*px/i
const STORAGE_ACCESS_RE = /\b(?:localStorage|sessionStorage)\b/
const TARGET_BLANK_TAG_RE = /<(?:a|UiButton)\b[^>]*\btarget="_blank"[^>]*>/gs

// 这些运行时类名、ID 与测试钩子同时被组件脚本、SSR 断言与浏览器验收脚本依赖，禁止误删或改名。
const REQUIRED_HOOKS = [
  { file: 'views/RuleCheckView.vue', tokens: ['conversation-scroll', 'clarification-form', 'answer-title', 'answer-status', 'retry-original', 'login-redirect-card'] },
  { file: 'components/rule-check/RuleComposer.vue', tokens: ['id="question-home"', 'id="question-next"', 'class="composer composer--hero"', 'class="composer-bottom"', 'class="composer composer--bottom"', 'class="composer-note"', 'aria-label="提交问题"', 'aria-label="提交新问题"'] },
  { file: 'components/rule-check/RuleClarification.vue', tokens: ['clarification-form'] },
  { file: 'components/rule-check/RuleAnswer.vue', tokens: ['answer-title', 'answer-status', 'no-claim', 'inline-ref', 'issue-next-step'] },
  { file: 'components/rule-check/RuleEvidence.vue', tokens: ['evidence-panel--selected', 'evidence-quote', 'open-original'] },
  { file: 'components/rule-check/RuleOriginal.vue', tokens: ['original-panel', 'original-mark', 'original-page', 'retry-original'] },
  { file: 'components/rule-check/RuleHeader.vue', tokens: ['identity-button', 'data-testid="logout"'] },
  { file: 'views/RuleAccount.vue', tokens: ['account-card', 'account-username', 'account-password', 'confirm-password', 'current-password', 'class="remember"', 'role="status"', '<dt>用户 ID</dt>', 'data-testid="logout"', 'type="submit"'] },
  { file: 'router/index.js', tokens: ['rule-check-page'] },
]

function checkPackageJson(pkg) {
  const violations = []
  const allDeps = { ...(pkg.dependencies || {}), ...(pkg.devDependencies || {}) }
  const twVersion = String(allDeps.tailwindcss || '')
  if (!/^\^?3\./.test(twVersion)) {
    violations.push('TAILWIND_VERSION_NOT_V3')
  }
  for (const banned of FORBIDDEN_PACKAGES) {
    if (Object.prototype.hasOwnProperty.call(allDeps, banned)) {
      violations.push(`FORBIDDEN_DEPENDENCY:${banned}`)
    }
  }
  return violations
}

function checkTailwindConfig(config) {
  const violations = []
  if (config?.corePlugins?.preflight !== false) {
    violations.push('TAILWIND_PREFLIGHT_MUST_BE_FALSE')
  }
  return violations
}

function stripTemplateComments(text) {
  return text.replace(/<!--[\s\S]*?-->/g, '')
}

function stripCssComments(text) {
  return text.replace(/\/\*[\s\S]*?\*\//g, '')
}

function checkStudentFileContent(relPath, content) {
  const violations = []
  const ext = path.extname(relPath)

  if (!STORAGE_ALLOWLIST.has(relPath) && STORAGE_ACCESS_RE.test(content)) {
    violations.push(`UNAUTHORIZED_WEB_STORAGE:${relPath}`)
  }

  if (REPLAY_OR_TOKEN_ALLOWLIST.has(relPath)) {
    return violations
  }

  if (ext === '.vue') {
    const templateMatch = content.match(/<template>([\s\S]*?)<\/template>/)
    const template = templateMatch ? stripTemplateComments(templateMatch[1]) : ''
    const styleBlocks = [...content.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)].map(m => stripCssComments(m[1])).join('\n')

    if (HEX_COLOR_RE.test(template) || HEX_COLOR_RE.test(styleBlocks)) {
      violations.push(`HARDCODED_HEX_COLOR:${relPath}`)
    }
    if (TW_DEFAULT_PALETTE_RE.test(template)) {
      violations.push(`TAILWIND_DEFAULT_PALETTE:${relPath}`)
    }
    if (FORBIDDEN_GLYPH_RE.test(template)) {
      violations.push(`FORBIDDEN_TEXT_GLYPH_OR_EMOJI:${relPath}`)
    }
    if (GIANT_ERROR_BOX_RE.test(styleBlocks)) {
      violations.push(`GIANT_ERROR_BOX:${relPath}`)
    }
    for (const match of template.matchAll(TARGET_BLANK_TAG_RE)) {
      const tag = match[0]
      if (!/rel="[^"]*\bnoopener\b[^"]*\bnoreferrer\b[^"]*"/.test(tag) || !/referrerpolicy="no-referrer"/.test(tag)) {
        violations.push(`UNSAFE_EXTERNAL_LINK:${relPath}`)
      }
    }
  } else if (ext === '.css') {
    const css = stripCssComments(content)
    if (HEX_COLOR_RE.test(css)) {
      violations.push(`HARDCODED_HEX_COLOR:${relPath}`)
    }
    if (GIANT_ERROR_BOX_RE.test(css)) {
      violations.push(`GIANT_ERROR_BOX:${relPath}`)
    }
  }

  return violations
}

function checkTokensCss(css) {
  const violations = []
  if (!css.includes('prefers-reduced-motion: reduce')) {
    violations.push('MISSING_REDUCED_MOTION_RULE')
  }
  if (!css.includes(':focus-visible') || !css.includes('var(--za-accent)')) {
    violations.push('MISSING_ACCENT_FOCUS_RING')
  }
  return violations
}

async function listSourceFiles(dir, base = dir) {
  const entries = await readdir(dir, { withFileTypes: true })
  const files = []
  for (const entry of entries) {
    const full = path.join(dir, entry.name)
    if (entry.isDirectory()) {
      files.push(...(await listSourceFiles(full, base)))
    } else if (/\.(vue|css|js)$/.test(entry.name)) {
      files.push(path.relative(base, full).replaceAll(path.sep, '/'))
    }
  }
  return files.sort()
}

test('package.json locks Tailwind v3 and excludes heavyweight UI/store libraries', async () => {
  const pkg = JSON.parse(await readFile(path.join(frontendRoot, 'package.json'), 'utf8'))
  assert.deepEqual(checkPackageJson(pkg), [])
})

test('tailwind.config.js explicitly disables Preflight to protect replay view', async () => {
  const mod = await import(pathToFileURL(path.join(frontendRoot, 'tailwind.config.js')).href)
  assert.deepEqual(checkTailwindConfig(mod.default), [])
})

test('student source files follow token-only colors, Lucide icons, safe external links and storage isolation', async () => {
  const files = await listSourceFiles(srcRoot)
  const violations = []
  for (const rel of files) {
    const content = await readFile(path.join(srcRoot, rel), 'utf8')
    violations.push(...checkStudentFileContent(rel, content))
  }
  const tokensCss = await readFile(path.join(srcRoot, 'styles/tokens.css'), 'utf8')
  violations.push(...checkTokensCss(tokensCss))
  assert.deepEqual(violations, [])
})

test('all required runtime selectors and test hooks remain intact across student modules', async () => {
  const missing = []
  for (const { file, tokens } of REQUIRED_HOOKS) {
    const content = await readFile(path.join(srcRoot, file), 'utf8')
    for (const token of tokens) {
      if (!content.includes(token)) {
        missing.push(`${file} missing ${token}`)
      }
    }
  }
  assert.deepEqual(missing, [])
})

test('mobile viewport, rounded notices, copy conclusion, and draft preservation regressions stay guarded', async () => {
  const indexHtml = await readFile(path.join(frontendRoot, 'index.html'), 'utf8')
  const noticeVue = await readFile(path.join(srcRoot, 'components/ui/UiNotice.vue'), 'utf8')
  const answerVue = await readFile(path.join(srcRoot, 'components/rule-check/RuleAnswer.vue'), 'utf8')
  const memoryVue = await readFile(path.join(srcRoot, 'components/rule-check/StudentMemory.vue'), 'utf8')
  const checkView = await readFile(path.join(srcRoot, 'views/RuleCheckView.vue'), 'utf8')
  const headerVue = await readFile(path.join(srcRoot, 'components/rule-check/RuleHeader.vue'), 'utf8')
  const accountView = await readFile(path.join(srcRoot, 'views/RuleAccount.vue'), 'utf8')
  const optionsVue = await readFile(path.join(srcRoot, 'components/rule-check/QuestionOptions.vue'), 'utf8')
  const originalVue = await readFile(path.join(srcRoot, 'components/rule-check/RuleOriginal.vue'), 'utf8')
  const tokensCss = await readFile(path.join(srcRoot, 'styles/tokens.css'), 'utf8')

  assert.match(indexHtml, /viewport-fit=cover/)
  assert.doesNotMatch(noticeVue, /border-l-\[3px\]/)
  assert.match(answerVue, /data-testid="copy-answer"/)
  assert.match(answerVue, /data-testid="citation-preview"/)
  assert.doesNotMatch(memoryVue, /draft\.value\s*=\s*null/)
  assert.match(checkView, /if\s*\(state\.ticket\s*\|\|\s*state\.pending\)/)
  assert.match(checkView, /import '\.\.\/styles\/rule-check\.css'/)
  assert.doesNotMatch(checkView, /<style src="\.\.\/styles\/rule-check\.css">/)
  assert.match(checkView, /data-testid="toggle-question-expand"/)
  assert.match(headerVue, /<BrandMark/)
  assert.doesNotMatch(headerVue, />Z<\/span>/)
  assert.match(accountView, /<BrandMark/)
  assert.match(accountView, /<RuleHeader v-if="mode === 'account'"/)
  assert.match(optionsVue, /data-testid="chip-cohort"/)
  assert.match(originalVue, /data-testid="original-pager"/)
  assert.match(tokensCss, /--za-radius-xs:/)
  assert.match(tokensCss, /--za-radius-lg:/)
  assert.match(tokensCss, /--za-text-2xl:/)
  assert.match(tokensCss, /--za-duration-fast:/)
})

test('negative cases: guardrails catch every targeted design and security violation', () => {
  assert.deepEqual(
    checkPackageJson({ devDependencies: { tailwindcss: '^4.0.0', '@tailwindcss/vite': '^4.0.0' }, dependencies: { pinia: '^2.0.0' } }),
    ['TAILWIND_VERSION_NOT_V3', 'FORBIDDEN_DEPENDENCY:@tailwindcss/vite', 'FORBIDDEN_DEPENDENCY:pinia']
  )
  assert.deepEqual(checkTailwindConfig({ corePlugins: { preflight: true } }), ['TAILWIND_PREFLIGHT_MUST_BE_FALSE'])
  assert.deepEqual(checkTailwindConfig({}), ['TAILWIND_PREFLIGHT_MUST_BE_FALSE'])

  const badVue = `
<template>
  <div class="bg-blue-600">↑ 欢迎 🚀</div>
  <a href="https://example.com" target="_blank">打开</a>
</template>
<script setup>
localStorage.setItem('q', 'secret')
</script>
<style scoped>
.err { color: #2f6fe4; min-height: 196px; }
</style>
`
  assert.deepEqual(checkStudentFileContent('views/BadSample.vue', badVue), [
    'UNAUTHORIZED_WEB_STORAGE:views/BadSample.vue',
    'HARDCODED_HEX_COLOR:views/BadSample.vue',
    'TAILWIND_DEFAULT_PALETTE:views/BadSample.vue',
    'FORBIDDEN_TEXT_GLYPH_OR_EMOJI:views/BadSample.vue',
    'GIANT_ERROR_BOX:views/BadSample.vue',
    'UNSAFE_EXTERNAL_LINK:views/BadSample.vue',
  ])

  assert.deepEqual(checkTokensCss(':root { --za-accent: #173B2E; }'), [
    'MISSING_REDUCED_MOTION_RULE',
    'MISSING_ACCENT_FOCUS_RING',
  ])
})
