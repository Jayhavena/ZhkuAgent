# 槽位否定词消歧、跨章工具查询隔离与四组真实消融实证报告（ADR-040）

## 1. 验证级别与实验设置

- **验证级别**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281`
- **基线提交**：`c715a8a5`（全量 2025 版学生手册 `1,281` 切片 / `1,233` 叶子向量，复用缓存向量入库 `cacheHits=1233, apiBatches=0`；在线查询关闭向量缓存以保证 A/B/C/D 冷启动公平对比）
- **在线模型**：`qwen-plus`、`qwen3.7-text-rerank` / `qwen3-rerank`、`qwen3.7-text-embedding-flash`
- **关联运行档案**（存于本地 `artifacts/eval-runs/` 并已打包备份）：
  1. 2 题示例四组对照（8/8 完成）：`43db327a207ef316db32f3f7`（34 次调用 / 120,529 总 Token）
  2. 修前 9 题定向四组消融（26/36 完成后 `CIRCUIT_OPEN`）：`dba5f8a9b28000afecf44d8d`（87 次调用 / 319,921 总 Token）
  3. 修后 4 题复测（5/16 完成，`TOOL-01.B` 触发 `CIRCUIT_OPEN`）：`332fa7eaadc0625b113a2a5a`（20 次调用 / 64,582 总 Token）
  4. 修后 `TOOL-02` + `TOOL-03` 复测（8/8 完成）：`7e19693388174454d51e810a`（30 次调用 / 119,185 总 Token）

## 2. 三大能力真实四组对照结果

### 2.1 记忆与追问（B 组 vs A 组）：`MEM-01`–`MEM-03` 三战三胜

| 题号 | A 组（无记忆） | B 组（+记忆/追问） | 实测收益 |
| --- | --- | --- | --- |
| `MEM-01`（省略主题追问） | 2 轮生成，4 次调用，`5,873` 对话 Token，`10,860 ms` | **1 轮生成**，3 次调用，`2,587` 对话 Token，`6,013 ms` | 对话 Token **-55.9%**，耗时 **-44.6%** |
| `MEM-02`（上题“公选课”，本题问缓考） | 漏掉公选课前提，误引一般缓考申请流程（`12,303 ms`） | 继承 `courseType=PUBLIC`，精准答“**公共选修课不办理缓考**”（`5,895 ms`） | **消除误导性错误答案**，耗时 **-52.1%** |
| `MEM-03`（专升本画像） | 混答普通本科 4.0 与专升本 2.0 及第二课堂（`16,666 ms`） | 继承 `educationLevel=UPGRADE`，精准答 **2.0 学分**（`11,484 ms`） | 精准命中画像条件，耗时 **-31.1%** |

### 2.2 Skills 技能指引（C 组 vs B 组）

- 在 `DEMO-01`（`43db327a...`）中，A/B 组仅输出 `ANSWER`（漏报个人毕业缺口，机器判 FAIL），C 组路由至 `elective-credit` 后几乎零额外调用（同为 4 次调用），直接纠偏为 `PARTIAL_ANSWER_AND_ABSTAIN` 并补齐“未达毕业要求按结业处理”。
- 在 `SKL-01`–`SKL-03` 中，`SKL-01` 命中 `0.75` 重排快拒，`SKL-02` 修前因“是不是”误判触发 4/4 误追问，`SKL-03` 中 B/C 均正确输出 `PARTIAL_ANSWER_AND_ABSTAIN`。

### 2.3 修复效果验证与 D 组工具补查观测

- **“是不是”误判修复（`SKL-02`）**：`SLOT_GAP_CLARIFICATION` 误追问从修前 `4/4` 降至修后 **`0/4`**。
- **跨章工具查询修复（`TOOL-01.D` → `TOOL-03.D`）**：修前 `TOOL-01.D` 两次补查均 `NO_NEW_EVIDENCE`；修后 `TOOL-03.D` 中 `retake-rules` 与 `graduation-credits` 均实测返回 **`ADDED`**（成功捞回 `clause-0217`）。
- **诚实观测（D 组过度规划代价）**：在 `DEMO-01.D` 与 `TOOL-03.D`（首轮 Top-1 已完整答全）上，D 组仍打满 2 次规划 / 2 次补查，使调用从 `4 → 10` 次、总 Token 从 `15,644 → 33,790`（**+116%**）、耗时从 `12.9s → 16.8s`，且主干答案未优于 C 组；另有 `SKL-01`、`TOOL-02` 因低于 `0.75` 重排门槛快拒，`TOOL-01` 在 B/C/D 组均触发资格核验拦截。

## 3. 离线门禁与回归验证

- `mvn -B -pl knowledge -am clean test`：通过（`42 + 2,075 = 2,117` 项，含新增 2 项回归单测及更新后的 `StudentSkillToolsTest`）。
- `verify_offline_gate.py`、`verify_core_regression.py`、`eval_quality_gate.py`（`4/4`，`onlineCalls=0`）、Python `unittest`（`54/54`）与 `verify_repo_guardrails.py` 全部通过。
