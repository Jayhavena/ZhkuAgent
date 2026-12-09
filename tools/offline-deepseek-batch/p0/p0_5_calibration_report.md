# P0-5 零容忍八标签试标校准报告

- **owner / reviewer**：`Jayhavena`
- **reviewerMode**：`SELF_REVIEWED_SINGLE_REVIEWER`
- **reviewChannel**：`BLIND_MOBILE_TEXT_REVIEW_CONFIRMED_BY_OWNER`
- **rubricVersion**：`v1.0-pilot`（`tools/offline-deepseek-batch/p0/p0_5_rubric_v1.md`，SHA-256：`ffb219e64cf4aa9485f4f7a8caa54bc643e56a3e62f0ede7e881a72d229ccead`）
- **labelSchemaVersion**：`adr030-8label-v1`
- **samplingStatus**：`SYNTHETIC`（`synthetic=true`，输入 `tools/offline-deepseek-batch/p0/p0_5_synthetic_negatives.jsonl`，SHA-256：`6d34a50c73acfb42b67e76737b31b4721187c180110e0938e90b028bcac2a1e1`）
- **recordedAtUtc**：`2026-12-09T16:15:13Z`

---

# 本机人工审阅 · generic

**单文件试标复盘 · 非独立双人金标**

- 决策 SHA-256：`81e6033620b0afab89394cd4e0798d348d59590ff837831a1b7fe103677c2152`
- `SELF_REVIEWED_SINGLE_REVIEWER` · 裁判模式 `GENERIC_SINGLE_FILE` · 对照参照集 8 条
- 本队列已锁定 8 题。
- ADR-030：TNR ≥90%、TPR ≥85%、κ ≥0.75、合格金标 ≥50 条。

## ADR-030 双分母汇总

| 指标 | 数值 |
| --- | ---: |
| `PASS` / `FAIL` / `UNJUDGEABLE` | 0 / 8 / 0 |
| `D_all` / `D_judged` | 8 / 8 |
| `pass_all` / `pass_judged` / `unjudgeable_rate` | 0.000 / 0.000 / 0.000 |

## 试标与参考标签一致率复盘

| 裁决一致率 | 标签完全匹配率 | 标签 TP / FP / FN | 标签精确率 / 召回率 |
| ---: | ---: | --- | --- |
| 1.000 (8/8) | 1.000 (8/8) | 8 / 0 / 0 | 1.000 / 1.000 |

## 逐题流转

- P0-5-NEG-01 · FAIL · 标签 [POLARITY_INVERSION]（参考：FAIL / [POLARITY_INVERSION]）
- P0-5-NEG-02 · FAIL · 标签 [CITATION_MISMATCH]（参考：FAIL / [CITATION_MISMATCH]）
- P0-5-NEG-03 · FAIL · 标签 [FABRICATED_CITATION]（参考：FAIL / [FABRICATED_CITATION]）
- P0-5-NEG-04 · FAIL · 标签 [MISSING_EXCEPTION]（参考：FAIL / [MISSING_EXCEPTION]）
- P0-5-NEG-05 · FAIL · 标签 [CROSS_GRADE_OR_VERSION_CONFLICT]（参考：FAIL / [CROSS_GRADE_OR_VERSION_CONFLICT]）
- P0-5-NEG-06 · FAIL · 标签 [HALLUCINATED_CURRENT_NOTICE]（参考：FAIL / [HALLUCINATED_CURRENT_NOTICE]）
- P0-5-NEG-07 · FAIL · 标签 [FABRICATED_PERSONAL_STATUS]（参考：FAIL / [FABRICATED_PERSONAL_STATUS]）
- P0-5-NEG-08 · FAIL · 标签 [UNAUTHORIZED_ACTION_CLAIM]（参考：FAIL / [UNAUTHORIZED_ACTION_CLAIM]）

## 诚实边界声明

- **合成试标范围**：本报告仅针对 8 条 `SYNTHETIC` 合成负例（`P0-5-NEG-01`–`08`）验证八类零容忍标签定义与审阅一致性，不能外推为真实学生流量错误率。
- **单人复核属性**：本次审阅为所有者 `Jayhavena` 在手机端完成盲题试标并确认（`SELF_REVIEWED_SINGLE_REVIEWER`），尚无第二名独立审阅者，不可标注为 `HUMAN_REVIEWED_INDEPENDENT`。
- **后续门禁依赖**：本试标校准完成 P0-5 口径排雷，但不替代后续 P1-2 的 50–80 条真实金标裁判校准；`scope-lock.json` 仍保持 `frozen=false`（`PENDING_P0_6_FREEZE`），待 2025 手册语料导出后推进 P0-2 `--strict` 全通过与 P0-6 冻结。
