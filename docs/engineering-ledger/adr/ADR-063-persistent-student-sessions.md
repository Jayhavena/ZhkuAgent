# ADR-063 学生端持久化查证会话与历史证据重验

## Context & Constraints

基于 `main`（`87ffbea`）审查发现，学生端历史记录仅保留 5 条、约 15 分钟且退出/换浏览器即丢失，由三个独立约束叠加造成：

1. 前端 [`rule-task-history.js`](../../../agent/frontend/src/state/rule-task-history.js) 仅写 `sessionStorage`，并硬性限制 `.slice(0, 5)` 与 `900000ms`（15 分钟），退出登录或关闭标签页即清空。
2. 服务端 [`RuleAgentWebSupport.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentWebSupport.java) 将实时任务 `Owner` 绑定为 `(actor.userId(), sessionNonce)`，其中 `sessionNonce` 按 HTTP 会话随机生成，因此重新登录或换浏览器访问 `/tasks/{taskId}` 会返回 `404`。
3. 实时任务预算 `RuleAgentContract.DEFAULT_BUDGET` 保持 `taskTtlMillis=900000`、`maxTasksPerActor=8`；但代码库内没有任何路径执行 `DELETE FROM rule_agent_task`，`rule_agent_task` 本身已长期保存 `question`、`status`、`snapshot_json` 与 `owner_actor_id`。

约束条件：
- 不放宽实时任务执行租约、容量锁、幂等键与取消/恢复契约（保留 `ADR-001` / `ADR-015` / `ADR-020` 不变量）。
- 绝不允许跨账号读取历史，也绝不把历史会话伪装成多轮对话记忆。
- 旧回答打开时若关联来源已被撤回、降级、变更版本或校验和，不得继续作为有效证据展示。
- 不修改 PDF 入库、评测工作台、`RuleCheckReplayView.vue`、`HybridOnlineRuleAgentPipeline.java`、`RuleAgentTaskStore.java` 与 `RuleAgentContract.java`。
- 兼容双数据库运行与测试：真实 PostgreSQL 16（Flyway `V38`）与 H2 PostgreSQL 兼容模式离线测试。

## Options Considered

| 方案 | 账号隔离与跨浏览器恢复 | 旧证据失效防伪 | 改动面与契约风险 |
| --- | --- | --- | --- |
| 仅调大 `sessionStorage` 条数与 TTL，并放宽 `/tasks/{id}` 为仅按 `userId` 访问 | 换浏览器仍丢失缓存；放宽实时任务会破坏单会话 `sessionNonce` 边界与澄清续办隔离 | 无实时重验，撤回文档后仍直接展示旧 `snapshot_json` | 低，但无法满足跨浏览器与失效拦截要求 |
| 新建会话主表并复制整份 `snapshot_json` 归档 | 支持跨浏览器恢复 | 需要双写并维持与 `rule_agent_task` 的一致性 | 中高，存储冗余且增加双写失败面 |
| 独立 `student_rule_session` + `student_rule_session_item`（按 `owner_actor_id` 隔离）关联 `rule_agent_task` + 读取时 fail-closed 重验（采纳） | 同账号多浏览器/重登录后按 `owner_actor_id` 游标分页恢复，实时任务继续保持 `sessionNonce` 隔离 | 每次读取与打开原文均经 [`RuleAgentSessionEvidenceValidator`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentSessionEvidenceValidator.java) 实时核验，失效即拦截并返回 `snapshot: null` | 最小且不破坏既有可靠性、容量与回放契约 |

## Decision

1. **存储模型（`V38__create_student_rule_sessions.sql`）**：新增 `student_rule_session`（`session_id`、`owner_actor_id`、`title`、`user_renamed`、`version` 乐观锁、`last_activity_at`、`created_at`、`updated_at`）与 `student_rule_session_item`（`task_id` PK、`session_id` FK `ON DELETE CASCADE`、`owner_actor_id`、`seq`、`created_at`）。不在迁移中对 `preview_identity` 或 `rule_agent_task` 建跨表外键，以兼容 H2 最小化测试库；写入使用可移植的 `AND NOT EXISTS` 加 `DuplicateKeyException` 捕获，避免依赖 PG 专有 `ON CONFLICT`。
2. **复用实时任务表**：[`JdbcStudentRuleSessionRepository`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcStudentRuleSessionRepository.java) 直接按 `(task_id, owner_actor_id)` 连接 `rule_agent_task`，不复制 `snapshot_json`。列表按 `(last_activity_at DESC, session_id DESC)` 游标分页；重命名使用 `expectedVersion` CAS；删除执行硬删除并级联清理明细，且 `attachTaskIfExists` 不会复活已删除会话或覆盖 `user_renamed=true` 标题。
3. **只读会话接口**：新增 [`StudentRuleSessionController`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/StudentRuleSessionController.java)（`/zhku/controlled-preview/v2/sessions`），支持列表、创建、详情、重命名、删除与历史原文定位（`GET /sessions/{id}/items/{taskId}/originals/{token}`），纳入 `PreviewSecurityConfiguration`（`hasRole("USER")`）与 `RuleAgentRequestLimitFilter`（`POST`/`PATCH` JSON 与 64KB 限制）。`POST /tasks` 支持可选 `sessionId`：先校验归属再扣配额建任务，未传且非重复创建时自动建会话。
4. **Fail-Closed 历史证据重验**：[`RuleAgentSessionEvidenceValidator`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentSessionEvidenceValidator.java) 实时逐条核验来源 `effective_status='ACTIVE'`、`StudentSourceVisibility.SQL`、`COMPLETE_NOTICE_GROUP_SQL`、校验和、`chunk.doc_version == source.doc_version == proof.revision`、UTF-16 `Span` 精确匹配（兼容 PR #48 混合来源回答各自真实版本，同时直接拒绝版本被错误覆写的历史旧快照），以及 `RuleCheckOriginalEvidenceService.locate` 返回 `FOUND`。任一项不满足即返回 `INVALIDATED` / `UNAVAILABLE` 且 `snapshot: null`；跨浏览器或过期的 `WAITING_USER` 绝不回传 `continuationToken`。
5. **前端最小闭环与诚实边界**：前端在 `sessionsEnabled` 时使用持久化会话列表（回退保留旧 5 条 `recentTasks` 兼容桩）；URL 通过 `?session=<uuid>` 同步（不写入 Web Storage 白名单外键）；历史记录明确标注“历史记录”与“历史记录仅供阅读，不会作为多轮对话记忆。”；每行保留单一溢出菜单提供内联重命名与两步删除确认；身份 `epoch` 变化同步清空全部会话状态。

## Rejected Rationale

- **不延长 `rule_agent_task` 的 15 分钟 `taskTtlMillis` 或放宽 `sessionNonce`**：延长实时执行租约与跨会话续办会破坏澄清 `continuationToken` 隔离和任务容量模型，且无法解决多浏览器恢复与旧证据撤回。
- **不把历史记录伪造为多轮上下文记忆**：当前检索与回答管线仍按单题独立查证设计，UI 与文案必须诚实说明历史记录仅供阅读。
- **不复制 `snapshot_json`**：现有表从未删除任务行，直接关联避免双写漂移与额外存储膨胀。
- **不引入新前端状态库或修改 `RuleCheckReplayView.vue`**：继续沿用现有 Vue composable、Tailwind v3（`preflight: false`）、Lucide 图标与令牌配色。

## Revisit Trigger

- 若未来引入 `rule_agent_task` 定时归档/清理任务，必须在清理前将待保留历史快照迁出或改为软引用归档表。
- 若业务需要基于历史会话进行真正的多轮指代消解或上下文记忆，需另立 ADR 设计跨轮检索/权限边界与评测集。
- 若单一账号会话数长期突破万级，再评估归档分区、搜索过滤或独立索引。

## Evidence Links

- [persistent-student-sessions 实证报告](../evidence/persistent-student-sessions/report.md)
- [metrics.json](../evidence/persistent-student-sessions/metrics.json)
- [cases.json](../evidence/persistent-student-sessions/cases.json)
