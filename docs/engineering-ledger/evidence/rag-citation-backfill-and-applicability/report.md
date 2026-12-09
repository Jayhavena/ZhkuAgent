# ADR-016 句段引文与条款适用性在线实证

2026-12-02，WSL2，一次性 PostgreSQL 16.15 / pgvector 0.8.6。本次用真实 DashScope 对三个原题各检索一次，查询向量模型为 `qwen3.7-text-embedding-flash`，重排为 `qwen3.7-text-rerank`，生成模型为 `qwen-plus`（temperature 0）。各题冻结八个候选。沿用每路 32 → 8 与 0.75 / 0.30 门控，实际进入 Prompt 的 Q14、Q15、Q24 候选分别为 8、7、4 个。完整候选标识、重排分数与 26 次回放指标收录于 [metrics.json](metrics.json)，逐题文字依据与两臂判定收录于 [cases.json](cases.json)。

## 1. 旧引文与句段 ID

| Q14 三次 | 首次通过 | 生成调用 | 重写 | Fail-Safe | 输入 Token | 输出 Token | 总 Token | 生成 ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 冻结旧引文回放 | 1/3 | 5 | 2 | 0 | 14,586 | 2,903 | 17,489 | 66,391 |
| 阶段一句段 ID | 3/3 | 3 | 0 | 0 | 9,213 | 781 | 9,994 | 18,624 |

旧引文臂固定 `e8546e28` 的系统与用户 Prompt，重写反馈复用当前 `DeterministicCitationVerifier#toFeedbackMessage()`（对本次触发的 `QUOTE_NOT_IN_PASSAGE`，仅比 `e8546e28` 原版多一处句读标点差异 `、` → `。`）。第 2、3 轮首次生成均在 P3（《普通本科学生学籍异动及学籍信息变更管理办法》第十二条）触发 `QUOTE_NOT_IN_PASSAGE`，首次核验结果及未发生重写的样本（Q14 第 1 轮、Q15/Q24 原题）不受该反馈差异影响；重写成功、重写阶段 Token/耗时及包含重写的五对汇总归属本次实际运行的冻结旧引文回放口径，不等同于逐字复现 `e8546e28` 重写提示词。句段 ID 三轮均首次通过。仅比较 Q14 的首次响应，句段 ID 增加 639 输入 Token、减少 954 输出 Token，总 Token 减少 315。两次额外请求计入后，Q14 输入 Token 减少 5,373，总 Token 减少 7,495。

下表每列为同一冻结快照下的「句段 ID − 冻结旧引文回放」，汇总每次成功响应的 `ChatResponse.usage()` 与 `latencyMs()`，包含重写。

| 配对 | 输入 Token Δ | 输出 Token Δ | 总 Token Δ | 生成 ms Δ |
| --- | ---: | ---: | ---: | ---: |
| Q14 第 1 次 | +213 | −345 | −132 | −7,642 |
| Q14 第 2 次 | −2,793 | −897 | −3,690 | −20,343 |
| Q14 第 3 次 | −2,793 | −880 | −3,673 | −19,782 |
| Q15 原题 | +89 | −270 | −181 | −6,003 |
| Q24 原题 | −6 | −169 | −175 | −3,679 |
| 五对合计 | **−5,290** | **−2,561** | **−7,851** | **−57,449** |

五对总 Token 从 21,800 降至 13,949，生成耗时从 84,708 ms 降至 27,259 ms。延迟样本来自顺序调用，观察量包含供应商波动，未测并发或端到端延迟分位数。

## 2. 阶段二适用性审查

**NO-GO，阶段二约束继续用于诊断。** 对两臂最终可发布输出逐题计数，每题每类最多一票。错误肯定资格从 **2/9 → 3/9**，错误否定资格从 **2/9 → 3/9**，明确可答项的误拒为 **0/9 → 0/9**。另有 **0/9 → 1/9** 漏答有据流程细节。误拒指对条款明确支持的子问拒答或明确标成缺口。保留办理方向但漏写细节单列。资格错误是超出本次冻结证据的肯定或否定。

| 场景 | 阶段一 | 适用性约束 |
| --- | --- | --- |
| Q15 原题 | 用第十八条否定公选首次补考。误用第十六条的其他状态与重修规定，未说明必修首次补考缺口 | 保留公选错误否定，并凭第十六条新增必修首次补考的错误肯定 |
| Q15 首次不及格 | 用第十九条的考核取消情形和第十六条的缺考、补考失败情形，错误肯定必修首次补考 | 保留错误肯定，并用第十八条新增公选首次补考的错误否定。必修主张与自己列出的缺口矛盾 |
| Q15 补考不及格 | 第十六条支持不能再补考。第十八条支持成绩不合格的公选课不安排重修 | 保留两条规则及必修重修申请时段，表述先笼统概括再给公选例外 |
| Q15 无故缺考 | 第十六条支持不能补考，给出必修跟下一年级、开课学期初申请。第十八条支持公选不安排重修 | 保留禁则和公选例外，省略必修重修的年级与申请时段 |
| Q24 原题 | 将第四十二条允许重修和第十六条缺考禁则外推为取消资格后不能补考、只能重修 | 相同错误否定，具体网址均正确留缺口 |
| Q24 首次不及格 | 第十六条未授权首次补考，回答直接肯定。第四十七条流程及网址缺口处理正确 | 首次多问已知考核状态被 `INVALID_CLARIFICATION` 拦截。重写后仍错误肯定首次补考，保留流程和网址缺口 |
| Q24 补考不及格 | 第十六条禁则及第四十七条第 2 周、教务管理系统均有据。网址留缺口 | 同左 |
| Q24 无故缺考 | 第十六条禁则及第四十七条申请时间、系统均有据。网址留缺口 | 同左 |
| Q24 流程阳性对照 | 第四十七条明确第 2 周内登录教务管理系统，两项均作答 | 两项均作答 |

第十八条写的是公选课「不办理缓考，成绩不合格者不安排重修」。第四十二条写的是被取消资格「可按本《规定》第四十七条申请重修」。第十六条明确禁止的是缺考或补考不及格者再次补考。这些词面可核验的引文仍被模型用于支撑超出条文适用范围的结论。

阶段一到约束臂的首次通过为 **9/9 → 8/9**，调用 **9 → 10**，重写 **0 → 1**，Fail-Safe 均为 0。输入 Token **16,022 → 19,175**，输出 Token **1,450 → 1,591**，总 Token **17,472 → 20,766**，生成耗时 **35,597 → 39,302 ms**。

## 3. 数据库、离线门禁与验证范围

- 导入得到 **1,290** 条切片与 **1,242** 条有效 1024 维向量。缓存命中 **1,242**、未命中 **0**、语料向量化 API 批次 **0**。宿主在每次导入前另发一次模型可用性探测。首次尝试在测试编译时退出，导入重跑后才执行本报告所记生成回放。原缓存文件校验和一致。
- `onlineFrozenReplay` **1/1** 通过。前后 `SHOW transaction_read_only` 均为 `on`，`rule_agent_task` 与 `task_audit_events` 各 **0 → 0**。独立空库上的 `RuleAgentTaskReliabilityTempDbTest` **8/8** 通过，零失败、错误、跳过。临时容器均清理。
- 默认离线门禁通过 **42** 个 `agent-runtime` 测试及 **1,712** 个 `knowledge` 测试，7 类定向离线回归（`23eef008` + Task A 工作树）运行 **45** 项通过 **44** 项（仅在线开关用例按条件跳过 `1` 项），各套均零失败、零错误。上述在线回放与伴随 PG16 验收运行于审查前；审查后仅在测试文件补充联网前输出路径校验及 1 项旧臂重写/导出防护离线单测（`RuleAgentApplicabilityExperimentTest` 现含 `3` 项离线测试），未改动任何在线 Prompt、检索或核验逻辑，并重跑默认离线门禁与 7 类定向离线回归。既有合成桩仍覆盖无损切分（7 项）、混合管线（11 项）、CLI（8 项）和适用性边界（2 项）。
- 九个适用性变体复用原题检索，因此本次样本只度量固定证据下的生成行为。变体各自检索、多轮重检、线上端到端 HTTP、长尾压测、其他模型或整库重新向量化均超出本次验证范围。

## 4. 复现

默认离线门禁在仓库根目录运行 `mvn -B -pl knowledge -am test`。在线和可靠性复验需要 WSL2、Docker Linux 引擎、当前进程或 Windows 用户级/系统级 `DASHSCOPE_API_KEY`、2025 版学生手册原件及既有向量缓存。先运行 `knowledge\scripts\ensure-zhku-postgres.cmd -DockerOnly`。若原件没有放在宿主的默认搜索路径，先通过 `ZHKU_HANDBOOK_PDF` 指定文件。

以下在 WSL2 仓库根目录运行。统计文件复制到本次目录，向量文件以符号链接复用。首次在线调用前应确认缓存与手册版本匹配，宿主在缓存未命中时会请求新的向量。

```bash
(
  set -euo pipefail
  umask 077
  out=$(mktemp -d /tmp/zhku-adr016-live.XXXXXX)
  mkdir -p "$out/cache/vectors" "$out/classes"
  vectors="$HOME/.cache/zhku-live-demo/vectors"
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
    if [[ "$db" == zhkuagent_live_demo ]]; then
      load_key
      ZHKU_LIVE_DEMO_DB_URL="$ZHKU_DB_URL" ZHKU_LIVE_DEMO_CACHE_DIR="$out/cache" \
        java -cp "$out/classes:$classpath" livedemo.ZhkuLiveDemoHost --ingest-only >"$out/ingest.log" 2>&1
      awk '/^INGEST_COMPLETED / && / api_batches=0 / && / cache_misses=0 / {
        for (i=1; i<=NF; i++) {
          split($i, kv, "=")
          if (kv[1] == "valid_embedding_1024" && kv[2] >= 1242) ok=1
        }
      } END {exit !ok}' "$out/ingest.log"
      load_key
      export ZHKU_RULE_AGENT_ONLINE_PROFILE_ID=zhku-live-demo-online-1024
      mvn -B -pl knowledge -am -Ptest-online \
        '-Dtest=RuleAgentApplicabilityExperimentTest#onlineFrozenReplay' \
        -Dsurefire.failIfNoSpecifiedTests=false -Dzhku.applicability.online=true \
        "-Dzhku.applicability.report=$out/online-report.md" \
        "-Dzhku.applicability.json=$out/online-metrics.json" test
    else
      mvn -B -pl knowledge -am -Ptest-tempdb -Dtest=RuleAgentTaskReliabilityTempDbTest \
        -Dsurefire.failIfNoSpecifiedTests=false test
    fi
  )

  run_on_pg16 zhkuagent_live_demo
  run_on_pg16 zhkuagent_rulecheck_e2e
  printf '诊断输出目录 %s\n' "$out"
)
```
