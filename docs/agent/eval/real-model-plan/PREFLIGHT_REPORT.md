# 真实模型评测离线预检报告

- **生成时间（UTC）**：`2026-12-29T03:53:43Z`
- **验证级别**：`OFFLINE_PREFLIGHT`（在线模型调用 **`0`** 次，数据库查询 **`0`** 次，未读取未授权答案）
- **基线代码**：branch=`feat/reproducible-real-model-eval-plan` · commit=`87ffbea` · dirty=`True`
- **Flyway 最高迁移版本**：`V37`（仅静态文件盘点，未连库）
- **离线预检结论**：**`PASS`**
- **在线执行就绪度**：**`BLOCKED_PENDING_ENV_AND_APPROVAL`**

## 1. 离线门禁检查结果

| 检查项 | 状态 | 关键证据 |
| --- | --- | --- |
| 题集注册表与防撞防重叠 (`eval_registry.py`) | PASS | `datasets=7`, `violations=0` |
| P0 冻结与隔离门禁 (`validate_p0_gates.py`) | PASS | `P0_GATES_PASSED: rubric=v1.0-pilot labels=adr030-8label-v1 frozen=True questionListStatus=FROZEN` |
| 切片隔离校验 (`validate_cases.py`) | PASS | `dev=8, holdout=8` |
| 仓库与账本护栏 (`verify_repo_guardrails.py`) | PASS | `checkedFiles=7642`, `violations=0` |
| 关键评测资产 SHA-256 | PASS | `verified=11`, `missing=0`, `mismatch=0` |
| 探针集覆盖 (`v2_dev` 5 题) | PASS | `RFE-001, RFE-006, RFE-009, RFE-013, RFE-018` · 覆盖 `5/5` 类终态 |
| 分片与预算数学约束 | PASS | 单片 ≤500 calls，软停 80%，issues=`0` |
| 归档目录 `.gitignore` 保护 | PASS | `artifacts/real-eval-probe/` ignored=`True` |
| 计划对话模型显式钉扎 | PASS | `chat=qwen-plus-2025-12-01` |

## 2. 运行环境与在线前置项（仅检查存在性，不输出密钥值）

| 组件 / 凭证 | 当前状态 | 备注 |
| --- | --- | --- |
| `java` | AVAILABLE | `version "21.0.13.0.3"` |
| `python3` | AVAILABLE | `Python 3.12.16` |
| `node` | AVAILABLE | `v22.23.5` |
| `docker` | AVAILABLE | `Docker version 29.10.0, build fdd4b8e` |
| `mavenWrapper` | AVAILABLE | `mvnw` |
| `knowledge-*-controlled.jar` | MISSING | `待构建` |
| `chunks_2025.jsonl` | MISSING | sha256Match=`False` |
| env `DASHSCOPE_API_KEY` | SET | 仅检测非空，绝不打印值 |
| env `ZHKU_DB_PASSWORD` | UNSET | 仅检测非空，绝不打印值 |
| env `DEEPSEEK_API_KEY` | UNSET | 仅检测非空，绝不打印值 |
| env `ZHKU_DB_URL` | UNSET | 仅检测非空，绝不打印值 |
| env `ZHKU_DB_USER` | UNSET | 仅检测非空，绝不打印值 |

## 3. 模型版本漂移预警

- DashScopeChatConfig.DEFAULT_MODEL 为浮动别名 'qwen-plus'；执行脚本强制通过 -Dzhku.rule-agent.online.chat-model=qwen-plus-2025-12-01 显式钉扎。

## 4. 阻断项（执行真实模型前须人工补齐）

- `BLOCKED`: MISSING_CONTROLLED_JAR: 需在目标机执行 bash ./mvnw -pl knowledge -am -DskipTests package
- `BLOCKED`: MISSING_ZHKU_DB_PASSWORD: 需连接只读 PG16（已装载 2025 版手册 1,281 切片）
- `BLOCKED`: MISSING_CHUNKS_2025_JSONL: weak_buckets / frozen / expanded_v2 需经 SHA-256 校验的 chunks_2025.jsonl

## 5. 题集隔离与未读取声明

- `02-blind-eval-RESTRICTED/`：未读取、未引用。
- `ZhkuAgent-Notice-Eval.zip`（`zhku_2026_78_eval_candidate.*`）：未解压、未读取、未接入基线（`scope-lock.json` 限定 `evaluatesOnly2025TextSupport=true`、`evaluates2026CurrentNotices=false`）。
- `p0_6_r2_report_set_frozen.jsonl`：未打开答案正文，仅由既有 `eval_registry.py` / `validate_p0_gates.py` 做哈希与隔离校验。
- 零业务代码修改，零在线模型调用，零线上效果宣称。
