# 学生端持久化查证会话实证报告（ADR-063）

## 1. 基线与验证边界

- 分支基线：`main`（`87ffbea`）→ `feat/persistent-student-sessions`。
- 在线模型调用：`0` 次（`online_api_calls=0`）。浏览器 E2E 与 Spring Boot 验收服务均挂载真实临时 PostgreSQL 16.15（`pgvector/pgvector:0.8.6-pg16-bookworm`，Flyway `V38`），使用确定性规则回答桩替身替代公网模型调用，原文定位与历史证据重验走真实 `RuleAgentSessionEvidenceValidator` 与真实 `knowledge_source` / `knowledge_chunk` / `retrieval_index_entry` 数据表。
- 未验证边界：未在本次改动中触发真实 DashScope 在线调用；未修改 PDF 入库、评测工作台及回放视图。

## 2. 真实执行汇总

| 验证层级 | 命令 / 场景 | 结果 | 备注 |
| --- | --- | --- | --- |
| 真实 PG16 临时库 | `StudentRuleSessionTempDbTest`（`zhku-session-tempdb`，PG 16.15） | `2/2` 通过（`2.887 s`） | Flyway 校验 `34` 个迁移，当前 schema 版本 `38`；覆盖 10 条会话游标分页、8 线程并发重命名 CAS、删除防复活与 5 类证据失效场景 |
| 离线 Maven 反应器批次 | `StudentRuleSessionJdbcTest`（`3/3`）、`StudentRuleSessionHttpTest`（`1/1`）、`RuleAgentTaskStoreTest`（`26/26`）、`RuleAgentTaskHttpTest`（`2/2`）、`RuleAgentP0ReliabilityHttpTest`（`1/1`）、`KnowledgeTestLayerContractTest`（`7/7`）、`ArchitectureBoundaryTest`（`8/8`） | `48/48` 通过 | H2 PostgreSQL 模式 + Spring Boot 双独立 Cookie Jar、CSRF、权限与跨账号隔离 |
| 配额与限流回归 | `RuleAgentQuotaAndRateLimitTest` | `4/4` 通过（`5.668 s`） | 补齐 H2 测试脚本 `V38` 迁移 |
| 前端全量测试 | `node --test tests/*.test.mjs`（含 `design-guardrails.test.mjs`、`student-sessions.test.mjs`、`rule-task-history.test.mjs`、`rule-task-workflow.test.mjs`） | `288/288` 通过（`4887.59 ms`） | Tailwind v3 / `preflight: false` / 令牌配色 / 存储隔离 / `REQUIRED_HOOKS` 全过 |
| 离线回放 CSS 守卫 | `verify_replay_css.py` | 通过 | `replayCssBytes=6685`（SHA-256 `49bc675b...`）、`sharedIndexCssBytes=11287`（SHA-256 `8df6d55e...`） |
| 真实 Chromium 三浏览器 E2E | `verify_sessions_browser.mjs`（独立配置档 `b1`/`b2`/`b3` + `vite preview` + `SessionAcceptanceServer` + PG16） | 全项通过，`consoleErrors={"b1":[],"b2":[],"b3":[]}` | 见下节 JSON 输出 |

## 3. 真实 Chromium 三浏览器验收原始输出

```json
{
  "b1SessionCount": 7,
  "b2CrossBrowserRecovered": 7,
  "originalPanelVerified": true,
  "reloadPersistedRename": true,
  "expiredClarificationHonest": true,
  "evidenceInvalidatedWithheld": true,
  "deletePersistedCount": 6,
  "mobileHorizontalOverflow": false,
  "studentBIsolated": true,
  "studentBSessionCount": 0,
  "consoleErrors": {"b1": [], "b2": [], "b3": []}
}
```

视觉检查截图（归档于本次会话交付物目录，未混入仓库二进制）：
- `desktop_sessions_list_and_read.png`（1440×900）：侧栏完整展示 7 条会话，正文标注 `历史记录` 与“历史记录仅供阅读，不会作为多轮对话记忆。”，右侧原文依据面板精确高亮引用。
- `desktop_evidence_invalidated.png`（1440×900）：刷新后保留重命名标题 `公选学分汇总（已重命名）`；来源失效后隐藏旧答案，仅显示 `依据已变化` 与“用原问题重新查证”入口。
- `mobile_read_session.png`（390×844）：无横向溢出，历史提示条与引用徽章清晰可读。
- `mobile_sidebar_sessions.png`（390×844）：删除后侧栏抽屉准确剩余 6 条会话，无横向溢出。
- `desktop_user_isolation.png`（1440×900）：账号 B 侧栏显示 `暂无查证记录`，携带账号 A 的 `?session=<uuid>` 访问显示“未找到该查证会话，可能已被删除或不属于当前账号。”。
