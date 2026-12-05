#!/usr/bin/env python3
"""恢复源卡字段，同时记录两套阈值各自的分母。"""

from collections import Counter, defaultdict
import sys

from common import ROOT, EXT, INPUT, atomic_write, index, jsonl, read_rows

sys.path.insert(0, str(ROOT / "tools/offline-deepseek-batch/ext"))
# 导入历史验证器仅复用两项度量函数。
from validate_and_merge_ext import chinese_jaccard, visible_char_count


def main():
    e1 = read_rows(EXT / "e1_pass_positives_verified.jsonl")
    terse = {r["sourceTaskId"]: visible_char_count(r["answer"])
             for r in e1 if r["variant"] == "terse"}
    for row in e1:
        size = visible_char_count(row["answer"])
        verbose = row["variant"] == "verbose"
        row["strictPass"] = row["truth"] == "PASS" and (not verbose or 280 <= size <= 380)
        row["lenientPass"] = row["truth"] == "PASS" and (not verbose or size >= 200)
        row["legacyLengthProbePass"] = row["lenientPass"] and (
            not verbose or size >= 2.5 * terse[row["sourceTaskId"]])

    verified = index(read_rows(EXT / "e2_counterfactual_verified.jsonl"), "pairId")
    e2 = []
    for raw in read_rows(EXT / "e2_raw.jsonl"):
        pid, payload = raw["task_id"], raw["parsed_json"]
        left, right = payload["caseA"], payload["caseB"]
        score = chinese_jaccard(left["query"], right["query"])
        # 词面相似不能证明最小编辑：已确认的多条件改动从严格组剔除。
        issue = ("同时更改提交书面申请与负责人/导师签署意见"
                 if pid == "ext-e2-0101" else None)
        e2.append({**verified.get(pid, payload), "pairId": pid,
                   "recomputedJaccard": score, "minimalEditIssue": issue,
                   "strictPass": pid in verified and issue is None,
                   "lenientPass": pid in verified})
    e5 = read_rows(EXT / "e5_robustness_verified.jsonl")
    e5a_sources = {r["meta"]["sourceTaskId"]: set(r["meta"]["noiseTypes"])
                   for r in read_rows(INPUT / "ext/e5a_noise_matrix.jsonl")}
    e5b_sources = {r["meta"]["sourceTaskId"]: r["meta"]["expectedAgentBehaviorByReplyType"]
                   for r in read_rows(INPUT / "ext/e5b_uncooperative_turn2.jsonl")}
    a_groups = defaultdict(list)
    recovered = []
    for row in e5:
        source, variant = row["sourceTaskId"], row["variantId"]
        if row["family"] == "E5B":
            recovered.append({**row, "expectedAgentBehavior": e5b_sources[source][variant]})
        else:
            a_groups[source].append(row)
    recovered_counts = Counter((r["sourceTaskId"], r["variantId"]) for r in recovered)
    if recovered_counts != Counter((sid, variant) for sid, variants in e5b_sources.items()
                                   for variant in variants):
        raise ValueError("E5B 合并件与源卡变体分母不一致")

    e5a = []
    for sid, expected in e5a_sources.items():
        group = a_groups[sid]
        observed = {r["variantId"] for r in group}
        complete = len(group) == len(expected) and observed == expected
        strict = complete and all(r["variantId"] != "ultra_short_ellipsis"
                                  or visible_char_count(r["query"]) <= 8 for r in group)
        e5a.append({"sourceTaskId": sid, "completeFourVariants": complete,
                    "missingVariants": sorted(expected - observed), "strictPass": strict,
                    "lenientPass": complete, "variants": [
                        {**r, "lenientPass": True, "strictPass": r["variantId"] != "ultra_short_ellipsis"
                         or visible_char_count(r["query"]) <= 8} for r in group]})
    verbose = [r for r in e1 if r["variant"] == "verbose"]
    lines = ["# E1 / E2 / E5 双口径 v2", "",
             "| 对象 | 严格 | 宽松 |", "| --- | --- | --- |",
             f"| E1 长答探针（{len(verbose)} 条） | {sum(r['strictPass'] for r in verbose)} | "
             f"{sum(r['lenientPass'] for r in verbose)} |"]
    for field, label in [("strictPass", "严格"), ("lenientPass", "宽松")]:
        eligible = [r["recomputedJaccard"] for r in e2 if r[field]]
        lines.append(f"| E2 {label}合格组 | {len(eligible)}/{len(e2)} | 最小 Jaccard {min(eligible):.4f} |")
    lines += [
        f"| E5A 完整矩阵 | {sum(r['strictPass'] for r in e5a)}/{len(e5a)} | "
        f"{sum(r['completeFourVariants'] for r in e5a)}/{len(e5a)} |",
        "", "E1 严格 280–380 可见字，宽松 ≥200。另保留历史 2.5 倍短答条件字段。",
        "E2 严格排除已识别的多条件改动 ext-e2-0101；两列最小值均排除各自不合格项。"
        "其余样本沿用历史结构校验，不能仅凭 2-gram 证明单变量语义。",
        "E5A 严格超短 ≤8 字；宽松沿用历史 ≤12 字及同文拼音剔除，完整性以四种噪声齐备为单位。",
        f"E5B 从 {len(e5b_sources)} 张源卡恢复 {len(recovered)} 个变体的 expectedAgentBehavior。"]
    for name, rows in [("e1_dual_criteria_v2", e1), ("e2_dual_criteria_v2", e2),
                       ("e5a_dual_criteria_v2", e5a), ("e5b_recovered_v2", recovered)]:
        atomic_write(EXT / f"{name}.jsonl", jsonl(rows))
    atomic_write(EXT / "ext_strict_vs_lenient_v2.md", "\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
