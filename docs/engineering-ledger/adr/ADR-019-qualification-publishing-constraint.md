# ADR-019 资格发布约束与弱澄清证据缺口降级

- **状态**：已实施。默认开启，可用 `withQualificationPublishingConstraint(false)` 成对回退
- **日期**：2026-12-03
- **关联代码**：[`HybridOnlinePipelineConfig.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java)、[`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java)、[`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)、[`PassageSpanIndexerTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/PassageSpanIndexerTest.java)、[`RuleAgentApplicabilityExperimentTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentApplicabilityExperimentTest.java)、[`HybridOnlineRuleAgentPipelineTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipelineTest.java)

## 1. Context & Constraints

- **业务目标**：
  1. 在 [ADR-016](ADR-016-span-id-citation-backfill-and-applicability-experiment.md) 已确认「词面引文通过但适用前提越界」无法靠 `quote` 稳定性解决后，补齐资格结论的发布约束：模型只能发布与所引条文**动作一致、结论方向一致、考核阶段一致、课程类型一致、适用前提有原文支撑**的 `ELIGIBILITY_AFFIRM` / `ELIGIBILITY_DENY`；流程、后果与缺口分别落到 `PROCESS_GUIDE` / `EVIDENCE_GAP`。
  2. 消除冻结 9 例中 baseline 仍存在的 **4/9 越界资格结论**：`Q24-首次考核不及格` 的 **1 条无依据资格许可**，以及 `Q15-原题`、`Q15-首次考核不及格`、`Q24-原题` 的 **3 条无依据资格禁止**；同时消除 `Q15-原题` 的 **`COMPLETE` 过度覆盖**。消除 Held-Out 8 例中 `H2` 的 **1/8 无依据资格禁止**与 `H5` 的 **1/8 无依据澄清**。许可与禁止不再合并称作“错误肯定”。
  3. 弱澄清不得把学生卡在 `WAITING_USER`：重试耗尽后仍只有 `UNSUPPORTED_CLARIFICATION` / `INVALID_CLARIFICATION` 时，收口为 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`，把可回答的流程细节与真实缺口分开。
- **硬约束**：
  - 严禁修改既定 `0.75 / 0.30` 重排门控、`32 -> 8` 候选窗、文档切片、检索/融合策略、`RuleAgentContract`（`schemaVersion=3`）、`agent/` 与 `agent/frontend/`；本任务不新增数据库迁移。
  - 必须完整保留 `DeterministicCitationVerifier` 既有终检不变量（片段白名单、条款号一致、跨年级隔离、statement 条款归因、UTF-16 精确对齐与 `4096` 字符上限），以及至多 1 次有界重写与 `FAIL_SAFE_DEGRADED` 仅原文降级。
  - 不得把 ADR-016 的实验性 `CANDIDATE_INSTRUCTION` 注入生产 Prompt；P0-A 必须是独立配置开关，在线两臂除 `qualificationPublishingConstraintEnabled` 外完全同配置。
  - WSL2 下复用本机审核手册与已有 1024 维向量缓存；在线回放使用一次性只读 PG16，凭证只注入运行进程，台账只保存条款依据与汇总指标。

## 2. Options Considered

| 候选方案 | 越界资格抑制能力 | 正常可答与阳性对照风险 | Token、延迟与契约影响 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（弃选）：仅强化 Prompt 文字约束，保留自由文本资格结论** | ADR-016 阶段二已实测：Prompt 约束臂把错误肯定 `2/9 -> 3/9`、错误否定 `2/9 -> 3/9`，并未消除外推；`v5` baseline 仍有 `5/17` 越界资格结论（`1` 条无依据许可 + `4` 条无依据禁止） | 无法确定性拦截「词面有引文、前提不匹配」的结论；模型仍可把缺考/补考不及格禁则代入首次不及格或取消资格 | 不增加结构化字段，Token 较低；但不可验证，发布前无法给出稳定拒绝码 | 高，但等于放弃可验证性 |
| **方案 B（弃选）：纯规则抑制或直接拒答所有资格类问题** | 可机械压掉越界资格，但无法区分「有据的资格否定」与「越界否定」 | 8 个阳性对照（`Q15-补考不及格`、`Q15-无故缺考`、`Q24-补考不及格`、`Q24-无故缺考`、`Q24-流程阳性对照`、`H1`、`H4`、`H8`）会被一并误拒，流程细节也无法保留 | 无生成成本，但把可答问题变成全量拒答，违背查证助手目标 | 高，但产品不可接受 |
| **方案 C（选型）：窄口径资格发布约束 + 四种 `ConclusionType` + 确定性「动作-方向-阶段-课程-前提」门控 + 弱澄清降级 `EVIDENCE_GAP`** | 真实在线 17 对：越界资格结论 `5/17 -> 0/17`；冻结 9 例 `4/9 -> 0/9`、Held-Out 8 例 `1/8 -> 0/8`；违规码可定位到 `MISSING_APPLICABILITY_CONDITION`、`UNSUPPORTED_ELIGIBILITY_CONCLUSION`、`INVALID_CONCLUSION_TYPE`、`UNSUPPORTED_CLARIFICATION` | 8/8 阳性对照首次核验通过、0 重写；`Q15-补考不及格`、`Q15-无故缺考`、`Q24-补考不及格`、`Q24-无故缺考`、`Q24-流程阳性对照`、`H1`、`H4`、`H8` 均保留有据结论或完整流程 | 新增 `conclusion_type` 与 `applicability_condition` 两个字段并触发 6 次重写；17 对总 Token `29,395 -> 47,916`（**+63.0%**），`chat_latency_ms` 合计 `57,591 -> 149,770 ms`（**2.60x**）；`schemaVersion=3` 不变 | 极高：一个布尔开关即可回退，未改迁移、前端与公共契约 |
| **方案 D（弃选）：LLM-as-a-Judge 二次审核资格结论** | 可补充语义判断，但仍是同源模型盲区，无法保证确定性拒绝码 | 可能放行同类外推，也可能误杀阳性对照；结果随模型版本漂移 | 每题增加一次生成调用，Token 与延迟显著高于确定性核验；无法离线复现 | 中，行为不可完全复现 |

## 3. Decision

采用 **方案 C**。相对 ADR-016 阶段二，本次不是再改 Prompt 文案，而是把资格发布拆成「结构化标签 + 确定性门控 + 缺口降级」三部分：

1. **可回退配置开关**：在 [`HybridOnlinePipelineConfig.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java) 的 record 组件中加入 `qualificationPublishingConstraintEnabled`（第 8–17 行）；7 参数兼容构造器默认 `true`（第 50–55 行），`withQualificationPublishingConstraint(boolean)`（第 57–60 行）只复制当前阈值与候选窗配置，保证在线两臂只差这一位。原有 `0.75 / 0.30`、`32`、`8`、`1` 次重写常量未改。
2. **结构化发布协议**：在 [`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 增加 `CONSTRAINED_SYSTEM_PROMPT`（第 102–129 行），要求每条 `ANSWER` claim 填写 `conclusion_type`（`ELIGIBILITY_AFFIRM | ELIGIBILITY_DENY | PROCESS_GUIDE | EVIDENCE_GAP`）与 `applicability_condition`；`systemPrompt()` 按开关切换 baseline / constrained Prompt（第 151–153 行），审计写入 `qualification_guard_enabled`（第 200 行），核验调用把开关、用户问题与已声明条件一并传入 `verifyWithSpans(...)`（第 436–438 行）。
3. **确定性资格门控**：在 [`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 增加 `ConclusionType`（第 48–50 行）与 `RawClaim` / `VerifiedClaim` 的结论类型、适用前提字段（第 80–85、112–117 行）。`verifyEligibility(...)`（第 634–723 行）把结论解析为「动作 + 肯定/否定 + 考核阶段 + 课程类型」，要求每条资格结论必须由所引原文中**同动作、同方向、同阶段、同课程类型**的规则支撑；`supports(...)`、`groundedConditionForTarget(...)`、`matchesException(...)` 分别处理通用重修条款、适用前提与「但……除外」例外。`verifyEvidenceGapLabel(...)` 只允许纯缺口，禁止 `EVIDENCE_GAP` 或 `PROCESS_GUIDE` 夹带资格决定。相关拒绝码为 `MISSING_APPLICABILITY_CONDITION`、`UNSUPPORTED_ELIGIBILITY_CONCLUSION`、`INVALID_CONCLUSION_TYPE`。
4. **弱澄清降级与缺口分离**：`verifyClarification(...)`（第 876–906 行）要求澄清条件未声明、`spanIds` 非空且所引句段真实体现规则分叉，否则报 `UNSUPPORTED_CLARIFICATION` / `INVALID_CLARIFICATION`。管线在最后一轮仍只有这两类违规时返回 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`（第 524–533 行），不再停留 `WAITING_USER`；对已通过的 `EVIDENCE_GAP` claim，只把缺口写入 `unaddressed_gaps` / `DATA_GAP` issue，不把空引文条目放进 `claims`（第 486–511 行），保持 `schemaVersion=3` 的 Evidence/Relation 契约。
5. **复审后加固的不变量（P1 #1–#4、P2 #5）**：
   - **已声明条件合并**：`assessmentStatus` / `courseType` 等已声明条件进入发布结果的 `when`；claim 不得用隐藏前提静默替换阶段或课程范围，否则报 `UNSUPPORTED_ELIGIBILITY_CONCLUSION`（`declaredConditionsCannotBeOverriddenByHiddenApplicabilityPremises`）。
   - **`unaddressed_gaps` 资格检查**：缺口槽只能承载“未知/缺口”描述；把可执行资格结论放进 `PROCESS_GUIDE`、`EVIDENCE_GAP` 或 `unaddressed_gaps` 均按 `INVALID_CONCLUSION_TYPE` 拦截（`processGuideAndUnaddressedGapSlotsCannotSmuggleEligibilityDecisions`）。
   - **但书作用域与否定前提保留**：但书只修饰紧邻禁则，跨句借例外被拒；`且未违纪` 等否定性前提不得从肯定结论中消失（`exceptionScopingAndNegativePrerequisitesSurviveEligibilityDenialAndAffirmation`）。
   - **规则分叉澄清**：`NEED_CLARIFICATION` 必须引用真实规则分叉（不同条件对应不同处理），每个 `allowed_values` 都要在所引句段有出处（`modelClarificationMustCiteRealRuleDivergenceAndGroundEveryOption`）；进入 `WAITING_USER` 的 `Evidence` 只使用模型实际引用并通过核验的句段坐标，不再回退前两条候选（`modelClarificationEvidenceUsesVerifiedSpanCoordinatesBeyondTheFirstTwoPassages`）。
   - **终态审计**：`WEAK_CLARIFICATION_TO_EVIDENCE_GAP` 的审计详情写入 `clarification_downgrade_violation_codes`，只保留末轮违规码，避免把首轮 `INVALID_CLARIFICATION` 误当成最终拒答原因（`terminalWeakClarificationAuditKeepsFinalRejectionCodes`）。
6. **测试与实证**：
   - [`PassageSpanIndexerTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/PassageSpanIndexerTest.java) 覆盖四种结论类型、但书例外、标签混装、伴随重修路径、括注否定阶段、缺口分句边界、复学流程、编号子项坐标、肯定动作回退，以及上述已声明条件、缺口槽、例外作用域、澄清分叉加固（该类 18 项全过）。
   - [`RuleAgentApplicabilityExperimentTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentApplicabilityExperimentTest.java) 新增离线 P0-A 门控用例与真实 PG16 冻结对照 `onlineP0aFrozenAndHeldOutComparison`；离线 4 项在排除 online 组后全过。
   - [`HybridOnlineRuleAgentPipelineTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipelineTest.java) 覆盖 `EVIDENCE_GAP_ABSTAIN`、弱澄清降级、`schemaVersion=3` 信封、澄清 Evidence 句段坐标与终态审计违规码（该类 14 项全过）。
   - 定向 P0-A 回归 `87/87`：`PassageSpanIndexerTest` 18、`HybridOnlineRuleAgentPipelineTest` 14、`RuleAgentApplicabilityExperimentTest` 4、`RuleAgentTaskReliabilityJdbcTest` 17、`RuleAgentTaskStoreTest` 26、`RuleAgentTraceInspectCliTest` 8；默认离线门禁 `42 + 1,736 = 1,778`，核心回归 `346 / 21`。
7. **真实在线对照结果**（17 个问题 × 2 臂 = 34 次回放，全部 `schemaVersion=3`；详细数据见证据包）：
   - 冻结 9 例：越界资格结论 baseline `4/9`、p0a `0/9`；首次核验 `9/9 -> 5/9`，重写 `0 -> 4`，Fail-Safe `0 -> 1`（`Q24-原题`），弱澄清降级 `0 -> 3`（`Q15-原题`、`Q15-首次考核不及格`、`Q24-首次考核不及格`）；阳性对照 `5/5` 首次通过、0 重写。
   - Held-Out 8 例：越界资格结论 baseline `1/8`、p0a `0/8`；首次核验 `5/8 -> 3/8`，重写 `0 -> 2`，Fail-Safe `0 -> 1`（`H2`），弱澄清降级 `0 -> 1`（`H5`）；阳性对照 `3/3` 首次通过、0 重写；`H3/H6/H7` 两臂均为 `FAST_ABSTAIN_LOW_RERANK`（0 Token、`chat_latency_ms=0`，即零 chat 调用）。
   - 全 17 对：越界资格结论 `5/17 -> 0/17`；阳性对照 `8/8` 首次通过、0 重写；总 Token `29,395 -> 47,916`（`+63.0%`），`chat_latency_ms` 合计 `57,591 -> 149,770 ms`（`2.60x`）。
   - 已知代价：`Q24-原题`、`H2` 在 fail-safe 下降级为 `VERIFIED_RULE_ONLY` / 缺口；`Q15-首次考核不及格`、`Q24-首次考核不及格` 在弱澄清下降级为证据缺口，四者的流程摘要因此丢失（冻结 9 例 `3/9`，加 `H2` 共 `4/17`）。`v5` 比 `v4` 多丢 `Q15-首次考核不及格`：P1 #4 收紧澄清必须引用真实分叉后，该题追问句段只展示共享结果，重试耗尽即降级；`Q15-原题` 同样降级但 baseline 的“流程摘要”与越界否定混写、不可独立发布，故只计入越界资格结论，不重复计入摘要丢失。

## 4. Rejected Rationale

- **否决方案 A**：ADR-016 阶段二已实测 Prompt 约束从 `2/9` 升到 `3/9` 错误肯定与 `3/9` 错误否定；`v5` baseline 在 17 对中仍有 `5/17` 越界资格结论（`1` 条无依据许可 + `4` 条无依据禁止）。仅靠文字约束无法提供确定性拒绝码，也无法保证换模型后不回退。
- **否决方案 B**：8 个阳性对照明确可答且本次 baseline 已能答对；全量抑制或拒答会把 `Q15-补考不及格`、`Q15-无故缺考`、`Q24-补考不及格`、`Q24-无故缺考`、`Q24-流程阳性对照`、`H1`、`H4`、`H8` 一并误杀，违背“保留可答流程细节”的业务目标。
- **否决方案 D**：二次 LLM 审核仍与学生回答同源，无法消除同一套语义盲区；额外调用会增加 Token/延迟，且无法像确定性核验一样在离线门禁中逐条复现拒绝码。

## 5. Revisit Trigger

1. 当人工标注反事实集从 17 对扩展到更多年级、课程类型与考核状态，或引入多模型、多次重复运行时，重新评估 `0/17` 越界资格结论是否稳定；若出现新的无依据禁止或漏答流程，优先检查是否应把「只发缺口」改为「缺口 + 可保留流程」的部分发布策略。
2. 若 `Q24-原题`、`H2` 这类 fail-safe 降级占比升高，或 `dropped_procedural_summary` 超过当前 `4/17`，评估对 `PROCESS_GUIDE` 做独立发布白名单，避免为拦截一个越界资格而丢掉有据的办理时间、系统与审批步骤。
3. 若新增 `ACTION`（如更多学籍异动、学位、评优动作）导致 `ELIGIBILITY` 正则或 `Stage` / `CourseType` 词表维护成本明显上升，评估把规则表外置为可审阅配置，但必须保留确定性核验与离线可复现。
4. 若前端需要区分展示 `EVIDENCE_GAP`、弱澄清降级或 `FAIL_SAFE_DEGRADED`，必须先升级契约版本并完成前端契约测试；在此之前不得改变 `schemaVersion=3` 的 Evidence/Relation 结构。
5. 若结构化 JSON 与重写导致的总 Token/延迟超出产品预算，评估压缩 `conclusion_type` 说明、减少重复 Prompt 前缀，或仅对资格类 claim 启用约束，而不是放宽核验门控。

## 6. Evidence Links

- 实证数据包：[`metrics.json`](../evidence/qualification-publishing-constraint/metrics.json) · [`cases.json`](../evidence/qualification-publishing-constraint/cases.json) · [`report.md`](../evidence/qualification-publishing-constraint/report.md)
- 离线定向 P0-A 回归（实测 `87/87`；`PassageSpanIndexerTest` 18、`HybridOnlineRuleAgentPipelineTest` 14、`RuleAgentApplicabilityExperimentTest` 4、`RuleAgentTaskReliabilityJdbcTest` 17、`RuleAgentTaskStoreTest` 26、`RuleAgentTraceInspectCliTest` 8）：
  ```bash
  mvn -B -pl knowledge -am -DexcludedGroups=online \
    -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=HybridOnlineRuleAgentPipelineTest,PassageSpanIndexerTest,RuleAgentApplicabilityExperimentTest,RuleAgentTraceInspectCliTest,RuleAgentTaskReliabilityJdbcTest,RuleAgentTaskStoreTest test
  ```
- 默认离线门禁（实测 `agent-runtime 5 套 42 项` + `knowledge 225 套 1,736 项` = `1,778`；核心回归 `346 / 21`）：
  ```bash
  mvn -B -pl knowledge -am clean test
  PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_core_regression.py \
    --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json
  PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_offline_gate.py \
    --agent-runtime-reports agent-runtime/target/surefire-reports \
    --knowledge-reports knowledge/target/surefire-reports \
    --min-agent-runtime 42 --min-knowledge 1700 \
    --summary target/offline-gate-summary.json
  ```
- 一次性只读 PG16 + 真实在线 `v5` 冻结对照：以下在 WSL2 仓库根目录运行，前提为 2025 版学生手册原件已位于宿主默认搜索路径或已通过 `ZHKU_HANDBOOK_PDF` 指定（若存在 `$HOME/.cache/zhku-live-demo/handbook-2025.json` 亦会一并复制到临时缓存目录）；容器、只读认证、向量缓存复用与凭证注入全部内联；凭证只注入子进程环境，不打印，台账不记录任何凭证值。复跑产物为 `/tmp/zhku-p0a-v5.Kz4jFA/` 结构相同的 `p0a-report.md` 与 `p0a-metrics.json`。
  ```bash
  (
    set -euo pipefail
    umask 077
    out=$(mktemp -d /tmp/zhku-p0a-v5.XXXXXX)
    mkdir -p "$out/cache/vectors" "$out/classes"
    vectors="$HOME/.cache/zhku-live-demo/vectors"
    [[ -f "$HOME/.cache/zhku-live-demo/handbook-2025.json" ]] && cp "$HOME/.cache/zhku-live-demo/handbook-2025.json" "$out/cache/"
    ln -s "$vectors/embeddings-qwen3.7-text-embedding-flash-1024.json" "$out/cache/vectors/"
    cp "$vectors/ingest-stats-qwen3.7-text-embedding-flash-1024.json" "$out/cache/vectors/"
    mvn -B -pl agent-runtime -am -DskipTests install
    mvn -B -pl knowledge -DskipTests compile dependency:build-classpath "-Dmdep.outputFile=$out/cp.txt"
    classpath="knowledge/target/classes:agent-runtime/target/classes:$(cat "$out/cp.txt")"
    javac -encoding UTF-8 -cp "$classpath" -d "$out/classes" scripts/live-demo/ZhkuLiveDemoHost.java

    load_key() {
      if [[ -z "${DASHSCOPE_API_KEY:-}" ]]; then
        for scope in User Machine; do
          DASHSCOPE_API_KEY=$("/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe" \
            -NoProfile -NonInteractive -Command "[Environment]::GetEnvironmentVariable('DASHSCOPE_API_KEY','$scope')" \
            < /dev/null | tr -d '\r\n')
          if [[ -n "$DASHSCOPE_API_KEY" ]]; then
            break
          fi
        done
      fi
      test -n "${DASHSCOPE_API_KEY:-}"
      export DASHSCOPE_API_KEY
    }

    run_on_pg16() (
      db=$1
      export POSTGRES_PASSWORD="$(openssl rand -hex 32)"
      export ZHKU_DB_PASSWORD="$POSTGRES_PASSWORD"
      container=$(docker run -d --rm --tmpfs /var/lib/postgresql/data -p 127.0.0.1::5432 \
        -e POSTGRES_USER=zhkuagent -e POSTGRES_PASSWORD -e POSTGRES_DB="$db" \
        pgvector/pgvector:0.8.6-pg16-bookworm)
      trap 'docker rm -f "$container" >/dev/null' EXIT
      unset POSTGRES_PASSWORD
      addr=$(docker port "$container" 5432/tcp)
      [[ "$addr" =~ ^127[.]0[.]0[.]1:[0-9]+$ && "$addr" != 127.0.0.1:54329 ]]
      for ((i=0; i<40; i++)); do
        if docker exec "$container" pg_isready -h 127.0.0.1 -U zhkuagent -d "$db" >/dev/null 2>&1; then
          break
        fi
        sleep 1
      done
      (( i < 40 ))
      export ZHKU_DB_URL="jdbc:postgresql://$addr/$db"
      test -n "$ZHKU_DB_PASSWORD"
      load_key
      ZHKU_LIVE_DEMO_DB_URL="$ZHKU_DB_URL" ZHKU_LIVE_DEMO_CACHE_DIR="$out/cache" \
        java -cp "$out/classes:$classpath" livedemo.ZhkuLiveDemoHost --ingest-only >"$out/ingest.log" 2>&1
      awk '/^INGEST_COMPLETED / && / api_batches=0 / && / cache_misses=0 / {
        for (i=1; i<=NF; i++) {
          split($i, kv, "=")
          if (kv[1] == "valid_embedding_1024" && kv[2] >= 1242) ok=1
        }
      } END {exit !ok}' "$out/ingest.log"
      export ZHKU_RULE_AGENT_ONLINE_PROFILE_ID=zhku-live-demo-online-1024
      mvn -B -pl knowledge -am -Ptest-online \
        '-Dtest=RuleAgentApplicabilityExperimentTest#onlineP0aFrozenAndHeldOutComparison' \
        -Dsurefire.failIfNoSpecifiedTests=false \
        -Dzhku.p0a.online=true \
        "-Dzhku.p0a.report=$out/p0a-report.md" \
        "-Dzhku.p0a.json=$out/p0a-metrics.json" test
    )

    run_on_pg16 zhkuagent_live_demo
    printf '诊断输出目录 %s\n' "$out"
  )
  ```
  只读校验标准：`transaction_read_only=on`，`rule_agent_task` 与 `task_audit_events` 前后均为 `0`；导入 `INGEST_COMPLETED profile=zhku-live-demo-online-1024 total_chunks=1290 valid_embedding_1024=1242 supplement_indexed=9 api_batches=0 cache_hits=1242 cache_misses=0 elapsed_ms=8223`。`chat_latency_ms` 只统计 chat 生成调用；`FAST_ABSTAIN_LOW_RERANK` 的 `0 ms` 表示零 chat 调用，检索与重排各执行一次以构造冻结快照。回退只需 `withQualificationPublishingConstraint(false)` 或 Git revert 应用层；无迁移、无前端改动。
