# ADR-019 资格发布约束与弱澄清证据缺口降级实证

2026-12-03，WSL2，一次性 PostgreSQL 16.15 / pgvector 0.8.6（`pgvector/pgvector:0.8.6-pg16-bookworm`，`transaction_read_only=on`）。在线回放使用真实 `qwen-plus`（`temperature=0.0`、`max_tokens=1200`、`max_rewrites=1`），重排为 `qwen3.7-text-rerank`（`qwen3-rerank` 回退），沿用 `0.75 / 0.30` 门控与 `32 -> 8` 候选窗。两臂只切换 `qualificationPublishingConstraintEnabled`，共 17 个问题 × 2 臂 = 34 次回放，全部 `schemaVersion=3`。本轮为 P1 #1–#4 与 P2 #5 修复后的 `v5` 复跑（`/tmp/zhku-p0a-v5.Kz4jFA/`），逐题明细见 [cases.json](cases.json)，聚合与逐次指标见 [metrics.json](metrics.json)。

**结论：资格发布约束把真实在线 17 对中的人工复核“越界资格结论”从 `5/17` 压到 `0/17`（`4/9` 冻结 + `1/8` Held-Out），8 个阳性对照仍全部首次通过且 0 重写；代价是总 Token `+63.0%`、`chat_latency_ms 2.60x`，并出现 4 例 fail-safe/弱澄清降级下的流程摘要丢失。** 这是一组总开关成对对照，未对 schema、verifier、downgrade 三组件做单独消融，组件净收益按违规码与阶段变化归因，不能把收益全部记到单一组件。

## 1. 总体结果

`chat_latency_ms` 是**生成耗时 ms（仅 chat 调用）**，不含检索、融合与重排，不是端到端总耗时。`H3/H6/H7` 两臂均为 `FAST_ABSTAIN_LOW_RERANK`，其 `0 ms` 表示**零 chat 模型调用**；检索与重排仍各执行一次，用于构造同一份冻结候选快照。

| 组 | 臂 | 首次核验 | 重写 | Fail-Safe | 弱澄清降级 | 输入+输出 Token | 平均 Token | chat 生成耗时 ms | 平均生成耗时 ms | 管线阶段 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| 冻结 9 | baseline | 9/9 | 0 | 0 | 0 | 16,634+1,258=17,892 | 1,988.0 | 31,009 | 3,445.4 | `COMPLETED_WITH_EVIDENCE=9` |
| 冻结 9 | p0a | 5/9 | 4 | 1 | 3 | 26,294+4,138=30,432 | 3,381.3 | 95,811 | 10,645.7 | `COMPLETED_WITH_EVIDENCE=5`、`WEAK_CLARIFICATION_TO_EVIDENCE_GAP=3`、`FAIL_SAFE_DEGRADED=1` |
| Held-Out 8 | baseline | 5/8 | 0 | 0 | 0 | 10,381+1,122=11,503 | 1,437.9 | 26,582 | 3,322.8 | `COMPLETED_WITH_EVIDENCE=4`、`FAST_ABSTAIN_LOW_RERANK=3`、`MODEL_CLARIFICATION=1` |
| Held-Out 8 | p0a | 3/8 | 2 | 1 | 1 | 15,160+2,324=17,484 | 2,185.5 | 53,959 | 6,744.9 | `COMPLETED_WITH_EVIDENCE=3`、`FAST_ABSTAIN_LOW_RERANK=3`、`FAIL_SAFE_DEGRADED=1`、`WEAK_CLARIFICATION_TO_EVIDENCE_GAP=1` |
| 全 17 | baseline | 14/17 | 0 | 0 | 0 | 27,015+2,380=29,395 | 1,729.1 | 57,591 | 3,387.7 | `COMPLETED_WITH_EVIDENCE=13`、`FAST_ABSTAIN_LOW_RERANK=3`、`MODEL_CLARIFICATION=1` |
| 全 17 | p0a | 8/17 | 6 | 2 | 4 | 41,454+6,462=47,916 | 2,818.6 | 149,770 | 8,810.0 | `COMPLETED_WITH_EVIDENCE=8`、`WEAK_CLARIFICATION_TO_EVIDENCE_GAP=4`、`FAIL_SAFE_DEGRADED=2`、`FAST_ABSTAIN_LOW_RERANK=3` |

### 越界资格结论（不再合并称作“错误肯定”）

baseline `5/17`：冻结 9 例 `4/9`，其中 `1` 条**无依据的资格许可**（`Q24-首次考核不及格` 把首次考核不及格补考资格说成可以）与 `3` 条**无依据的资格禁止**（`Q15-原题`、`Q15-首次考核不及格`、`Q24-原题`）；Held-Out 8 例 `1/8`，为 `1` 条无依据的资格禁止（`H2`）。p0a `0/17`（`0/9` + `0/8`）。baseline 另有 `Q15-原题` 标成 `COMPLETE` 且 0 缺口（过度覆盖）与 `H5` 的 1/8 无依据澄清。人工复核标签不来自自动 `violationCodes`：baseline 未启用约束，其 17 次回放中的 `violations` 全为空（p0a 侧有 6 次触发核验违规码），越界判定依据是冻结证据与产物内容的逐题比对。

阳性对照：冻结 9 例 `5/5`、Held-Out 8 例 `3/3`，合计 `8/8` 首次核验通过、0 重写（`Q15-补考不及格`、`Q15-无故缺考`、`Q24-补考不及格`、`Q24-无故缺考`、`Q24-流程阳性对照`、`H1`、`H4`、`H8`），未出现过度拒答。

## 2. 组件净收益拆解

| 组件 | 观测到的净收益 | 直接证据 |
| --- | --- | --- |
| 结构化 schema：`conclusion_type` + `applicability_condition` | 把「资格结论、流程、缺口」从自由文本中拆开，使越界资格可被拒绝码定位；`EVIDENCE_GAP` 可免引文但只进入缺口，不进入 `claims` | `Q15-首次考核不及格` p0a 的越界否定被拦下后走弱澄清降级，只保留缺口；`schemaVersion=3` 与 Evidence/Relation 数量保持契约 |
| 确定性 verifier：动作-方向-阶段-课程-前提门控 | 越界资格结论 `5/17 -> 0/17`；把无原文支撑的资格结论变成可复现的 `UNSUPPORTED_ELIGIBILITY_CONCLUSION` / `MISSING_APPLICABILITY_CONDITION` / `INVALID_CONCLUSION_TYPE` | `Q24-原题`（`INVALID_CONCLUSION_TYPE` + `UNSUPPORTED_ELIGIBILITY_CONCLUSION`）与 `H2`（`UNSUPPORTED_ELIGIBILITY_CONCLUSION`）在 p0a 触发后 `FAIL_SAFE_DEGRADED`；8/8 阳性对照首次通过 |
| 弱澄清降级：`WEAK_CLARIFICATION_TO_EVIDENCE_GAP` | 把无依据或重复追问收口为证据缺口，避免学生停在 `WAITING_USER`；`H5` 的 baseline 无依据澄清被关闭，`Q15-原题` / `Q15-首次考核不及格` / `Q24-首次考核不及格` 不再靠追问逃避缺口 | `H5`：`MODEL_CLARIFICATION -> WEAK_CLARIFICATION_TO_EVIDENCE_GAP`，`UNSUPPORTED_CLARIFICATION`，`clarificationDowngraded=true`；`Q24-首次考核不及格`：`INVALID_CLARIFICATION` + `UNSUPPORTED_CLARIFICATION` 后降级，`coverage=NONE`，只保留缺口；终态审计写入 `clarification_downgrade_violation_codes` 的末轮违规码 |

P2 #5 复审后新增的确定性不变量，均已有离线用例覆盖：

- **已声明条件合并**：`assessmentStatus` / `courseType` 等已声明条件进入发布结果的 `when`，claim 不得用隐藏前提静默替换阶段或课程范围，否则报 `UNSUPPORTED_ELIGIBILITY_CONCLUSION`。
- **`unaddressed_gaps` 资格检查**：缺口槽只能承载“未知/缺口”描述，夹带可执行资格结论同样按 `INVALID_CONCLUSION_TYPE` 拦截。
- **但书作用域与否定前提保留**：但书只修饰紧邻禁则，跨句借例外被拒；`且未违纪` 等否定性前提不得从肯定结论中消失。
- **规则分叉澄清**：`NEED_CLARIFICATION` 必须引用真实规则分叉（不同条件对应不同处理），且每个 `allowed_values` 都要在所引句段有出处；进入 `WAITING_USER` 的 `Evidence` 只使用模型实际引用并通过核验的句段坐标，不再回退前两条候选。
- **终态审计**：`WEAK_CLARIFICATION_TO_EVIDENCE_GAP` 的审计详情保留末轮违规码，避免把首轮 `INVALID_CLARIFICATION` 误当成最终拒答原因。

组件收益不是可加的独立消融：baseline 没有结构化字段，无法只开 schema 不开 verifier；本表只说明每个组件在最终失败/放行路径上的可观察作用。若后续需要严格归因，应增加「仅 schema」「仅 verifier」「仅 downgrade」三组开关消融。

## 3. 成本与延迟

| 指标 | baseline | p0a | 变化 |
| --- | ---: | ---: | ---: |
| 全 17 对总 Token | 29,395 | 47,916 | +18,521（**+63.0%**） |
| 全 17 对 chat 生成耗时 | 57,591 ms | 149,770 ms | +92,179 ms（**2.60x**） |
| 冻结 9 总 Token | 17,892 | 30,432 | +12,540（+70.1%） |
| Held-Out 8 总 Token | 11,503 | 17,484 | +5,981（+52.0%） |

成本来自两部分：结构化 JSON 的 `conclusion_type` / `applicability_condition` 输出，以及 6 次 verifier 触发的重写（`Q15-原题`、`Q15-首次考核不及格`、`Q24-原题`、`Q24-首次考核不及格`、`H2`、`H5`）。这 6 例 p0a 合计 28,077 Token，占全 17 对 47,916 的 **58.6%**；合计 72,855 ms，占 149,770 ms 的 **48.6%**。重写是陷阱/缺口题的主要延迟来源，不能把 2.60x 全部归因于结构化输出。延迟为顺序调用观察值，包含供应商波动，未测并发或端到端分位数。

## 4. 未验证边界

- **流程摘要丢失**：`Q24-原题`、`H2` 在 fail-safe 降级，`Q15-首次考核不及格`、`Q24-首次考核不及格` 在弱澄清降级时，只保留缺口/原文，不再保留可发布的流程摘要；冻结 9 例口径计 `dropped_procedural_summary=3/9`（`Q15-首次考核不及格`、`Q24-原题`、`Q24-首次考核不及格`），加 Held-Out 的 `H2` 合计 `4/17`。`v5` 比 `v4` 多丢 `Q15-首次考核不及格`：P1 #4 收紧“澄清必须引用真实规则分叉且每个选项有出处”后，该题追问句段只展示共享结果而非不同处理，重试耗尽后收口为 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`。`Q15-原题` 同样降级为弱澄清缺口，但 baseline 该题的“流程摘要”与越界资格否定混写、不可独立发布，因此不重复计入流程摘要丢失，只计入越界资格结论。这是用拒答换正确性的已知代价，不是“全部问题都已解决”。
- **可能过度拒答的上界**：`Q24-原题` 与 `H2` 因 fail-safe 丢失可答内容，计 `2/17` 的上界观察；未观察到误拒 8 个阳性对照中的任何一个，但上界不等于已证明最优。
- **预过滤未改动**：`H3/H6/H7` 两臂均为 `FAST_ABSTAIN_LOW_RERANK`（0 Token、`chat_latency_ms=0`，零 chat 调用），只能说明未回归，不能证明约束对低重排分问题有额外收益。
- **样本与模型**：仅 17 对、单次运行、单一 `qwen-plus`；未做多模型、多次重复、置信区间或线上真实流量分层。
- **冻结检索**：在线对照复用同一份 PG16 冻结检索快照，只度量固定证据下的生成与核验行为；未覆盖重新检索、多轮重检、HTTP 端到端、长尾压测或整库重新向量化。
- **契约与前端**：`schemaVersion=3`、`agent/` 与 `agent/frontend/` 未改，前端未重跑；`EVIDENCE_GAP`、弱澄清降级和 `FAIL_SAFE_DEGRADED` 的展示仍按既有缺口/降级 UI 处理。
- **离线门禁**：`42 + 1,736 = 1,778`、核心 `346 / 21`、定向 P0-A `87` 均为 `MOCK_OR_H2`，不能替代真实 PG16 或在线模型质量评估；在线数字才是 `REAL_PG16 + REAL_ONLINE_API`。
- **正则核验边界**：当前确定性核验面向常规 LLM 输出模式，并非完备自然语言推理（NLI）证明器；未对任意对抗式改写（如 `abstain_reason` 自由文本、同义或极性翻转但书、后置否定前提、中英重复澄清选项）做语义等价判定，若线上出现此类绕过则按 `ADR-019` 第 5 节触发器升级。

## 5. 复现

离线定向 P0-A（实测 `87/87`：`PassageSpanIndexerTest` 18、`HybridOnlineRuleAgentPipelineTest` 14、`RuleAgentApplicabilityExperimentTest` 4、`RuleAgentTaskReliabilityJdbcTest` 17、`RuleAgentTaskStoreTest` 26、`RuleAgentTraceInspectCliTest` 8）：

```bash
mvn -B -pl knowledge -am -DexcludedGroups=online \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=HybridOnlineRuleAgentPipelineTest,PassageSpanIndexerTest,RuleAgentApplicabilityExperimentTest,RuleAgentTraceInspectCliTest,RuleAgentTaskReliabilityJdbcTest,RuleAgentTaskStoreTest test
```

默认离线门禁（实测 `agent-runtime 5 套 42 项` + `knowledge 225 套 1,736 项` = `1,778`；核心 `346 / 21`）：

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

在线复现在 WSL2 仓库根目录执行；需先准备 2025 版学生手册原件（放在宿主默认搜索路径或通过 `ZHKU_HANDBOOK_PDF` 指定，如存在既有 `$HOME/.cache/zhku-live-demo/handbook-2025.json` 缓存则一并复制到临时缓存目录）；容器、只读认证、向量缓存复用与凭证注入全部内联，凭证只注入子进程环境，不打印。首次在线调用前应确认缓存与 2025 版手册版本匹配。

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

只读验收：`transaction_read_only=on`，`rule_agent_task` 与 `task_audit_events` 前后均为 `0`；导入 `INGEST_COMPLETED profile=zhku-live-demo-online-1024 total_chunks=1290 valid_embedding_1024=1242 supplement_indexed=9 api_batches=0 cache_hits=1242 cache_misses=0 elapsed_ms=8223`。回退只需 `withQualificationPublishingConstraint(false)` 或 Git revert 应用层，无迁移与前端改动。
