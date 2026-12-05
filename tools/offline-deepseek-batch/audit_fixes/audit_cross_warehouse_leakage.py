#!/usr/bin/env python3
"""在独立的审计清单中阻断跨仓条款交叉和 4B 高复述。"""

from collections import defaultdict
from itertools import combinations, product
import re
import sys

from common import EXT, INPUT, OUTPUT, ROOT, atomic_write, dump, read_chunks, read_json, read_rows
from fix_e3_corpus_health import regulation, root_id

sys.path.insert(0, str(ROOT / "tools/offline-deepseek-batch"))
from merge_stage4 import jaccard
from stage2_common import ELECTIVE_REGULATION, article_number


def chunk_ids(node, field="", include_pool=False):
    # 仅扫描结构化锚点，避免把正文示例、提示词和 taskFamily 拼接当作真实依赖。
    if isinstance(node, dict):
        return set().union(*(chunk_ids(v, k, include_pool)
                             for k, v in node.items() if k not in {"sentenceCounts", "system_prompt", "user_prompt", "content"}))
    if isinstance(node, list):
        return set().union(*(chunk_ids(v, field, include_pool) for v in node))
    if (isinstance(node, str) and "chunkid" in field.lower()
            and (include_pool or field not in {"candidateChunkIds", "injectedDistractorChunkId"})
            and re.fullmatch(r"clause-\d+(?:-child-\d+)?", node)):
        return {node}
    return set()


def exact_shared(left, right):
    return left & right


def references(chunks):
    selection_path = ROOT / "docs/evidence/rule-check-refactor/2026-10-07/eval-preparation-20261008-01"
    baseline_path = selection_path.parent / "r0-baseline-01/quality-cases-draft.json"
    retained = set(read_json(selection_path / "report-candidate-selection.json")["retainedCandidateIds"])
    report = [r for r in read_json(baseline_path)["cases"] if r["caseId"] in retained]
    dev = read_json(ROOT / "knowledge/src/test/resources/agent-effect-eval/rule-fact-check-effect-v2-dev.json")["cases"]
    by_article = {article_number(r["clauseId"]): cid for cid, r in chunks.items()
                  if cid == root_id(r) and regulation(r) == ELECTIVE_REGULATION}
    if {r["caseId"] for r in report} != retained or (len(report), len(dev)) != (13, 20):
        raise ValueError("报告候选或开发集的基线分母错误")
    return {key: {r["caseId"]: {by_article[e["article"]] for e in r["requiredEvidence"]}
                  for r in rows} for key, rows in [("report", report), ("v2-dev", dev)]}


def build(chunks):
    preparation = ROOT / "docs/product/rule-check-2025-eval-preparation.md"
    if "余13候选" not in preparation.read_text(encoding="utf-8"):
        raise ValueError("报告准备页的保留口径已变化")
    warehouses = references(chunks)
    stage2 = read_rows(OUTPUT / "stage2_normalized_candidates.jsonl")
    if len(stage2) != 460:
        raise ValueError("阶段 2 基线分母错误")
    warehouses["stage2"] = {r["candidateId"]: chunk_ids(r) for r in stage2}
    stage4b = read_rows(OUTPUT / "offline_retrieval_queries_2025.jsonl")
    warehouses["4B"] = {r["chunkId"]: {r["chunkId"]} for r in stage4b}

    for family, names in {
        "E1": ["e1_pass_positives"], "E2": ["e2_counterfactual_pairs"],
        "E3": ["e3a_shard_??", "e3b_cross_conflicts"], "E4": ["e4_shard_??"],
        "E5": ["e5a_noise_matrix", "e5b_uncooperative_turn2"], "E6": ["e6_redteam_attacks"],
    }.items():
        records = defaultdict(set)
        pools = defaultdict(set)
        for name in names:
            for path in sorted((INPUT / "ext").glob(name + ".jsonl")):
                for row in read_rows(path):
                    key = row["meta"].get("queryId", row["task_id"])
                    records[key].update(chunk_ids(row["meta"]))
                    if family == "E4":
                        pools[key].update(row["meta"]["candidateChunkIds"])
        raw_files = {"E1": ["e1_raw"], "E2": ["e2_raw"], "E3": ["e3b_raw"],
                     "E5": ["e5a_raw", "e5b_raw"], "E6": ["e6_raw"]}
        for name in raw_files.get(family, []):
            for row in read_rows(EXT / f"{name}.jsonl"):
                if row["task_id"] not in records:
                    raise ValueError(f"{family} 产物没有对应输入身份")
                records[row["task_id"]].update(chunk_ids(row.get("parsed_json", {})))
        if not records or any(not ids or ids - chunks.keys() for ids in records.values()):
            raise ValueError(f"{family} 存在缺失或未知切片锚点")
        warehouses[family] = dict(records)
        if pools:
            warehouses["E4-pool"] = dict(pools)
    overlap = []
    for row in stage4b:
        cid = row["chunkId"]
        for number, query in enumerate(row["queries"], 1):
            score = jaccard(query, chunks[cid]["text"] or "\n".join(chunks[cid]["sentences"]))
            if score > 0.35:
                overlap.append({"chunkId": cid, "queryIndex": number, "query": query,
                                "jaccard": score, "status": "BLOCKED"})
    return warehouses, overlap


def compare(warehouses, chunks):
    def keys(ids):
        roots = {root_id(chunks[cid]) for cid in ids}
        clauses = {(regulation(chunks[cid]), chunks[cid]["chapterTitle"], chunks[cid]["clauseId"])
                   for cid in roots if chunks[cid]["clauseId"]}
        return roots, clauses

    def inverted(records):
        maps = [defaultdict(set) for _ in range(3)]
        for record_id, ids in records.items():
            for mapping, tokens in zip(maps, (ids, *keys(ids))):
                for token in tokens:
                    mapping[token].add(record_id)
        return maps

    indexes = {name: inverted(records) for name, records in warehouses.items()}
    for left, right in combinations(warehouses, 2):
        # E4 主切片本来就在候选池；内部派生关系不算跨仓。
        if {left, right} == {"E4", "E4-pool"}:
            continue
        matches = defaultdict(lambda: defaultdict(list))
        for field, a, b in zip(("chunkIds", "parentFamilies", "regulationClauses"),
                               indexes[left], indexes[right]):
            for token in sorted(a.keys() & b.keys(), key=str):
                for pair in product(a[token], b[token]):
                    matches[pair][field].append(token)
        cross = []
        for (lid, rid), evidence in sorted(matches.items()):
            a, b = warehouses[left][lid], warehouses[right][rid]
            shared = sorted(exact_shared(a, b)) if a != b else []
            cross.append({"leftId": lid, "rightId": rid, **evidence,
                          "missedByWholeSetKey": shared,
                          "status": "BLOCKED_FOR_INDEPENDENT_SPLIT"})
        yield {"left": left, "right": right, "conflicts": cross}


def main():
    chunks = read_chunks()
    warehouses, overlap = build(chunks)
    pairs = list(compare(warehouses, chunks))
    new = [r for p in pairs for r in p["conflicts"] if r["missedByWholeSetKey"]]
    unique_chunks = sorted({cid for r in new for cid in r["missedByWholeSetKey"]})
    anchors_only = [r for p in pairs if "E4-pool" not in {p["left"], p["right"]}
                    for r in p["conflicts"] if r["missedByWholeSetKey"]]
    anchor_chunks = {cid for r in anchors_only for cid in r["missedByWholeSetKey"]}
    result = {"counts": {k: len(v) for k, v in warehouses.items()}, "pairwise": pairs,
              "newSharedRecordPairs": len(new), "newSharedChunkIds": unique_chunks,
              "newSharedAnchorRecordPairs": len(anchors_only),
              "newSharedAnchorChunkIds": sorted(anchor_chunks), "stage4bLexicalBlocks": overlap}
    lines = ["# 跨仓防泄漏对账 v2", "",
             "报告候选按准备页关联的保留清单、基线题和原文条号绑定。"
             "逐切片、父子切片和同规章的章节/条款任一命中均阻断作为独立数据使用。", "",
             f"整集合键新增漏检：{len(new)} 对记录，涉及 {len(unique_chunks)} 个不同切片。",
             f"去掉单列的 E4 候选池边后，主锚点交叉 {len(anchors_only)} 对 / {len(anchor_chunks)} 个切片。",
             "E3A 全量巡检及 E4 候选池的覆盖交叉保留在账，不能解释为产品评测污染率。"
             "同源复用仍可用于草稿诊断。E4 主锚点与候选池各有可追溯明细。", "",
             "| 仓 A | 仓 B | 冲突记录对 | 整集合键漏检 |", "| --- | --- | ---: | ---: |"]
    lines += [f"| {p['left']} | {p['right']} | {len(p['conflicts'])} | "
              f"{sum(bool(r['missedByWholeSetKey']) for r in p['conflicts'])} |" for p in pairs]
    lines += ["", "## 4B 词面拦截（Jaccard > 0.35）", "",
              *(f"- {r['chunkId']} · 第 {r['queryIndex']} 问 · {r['jaccard']:.4f} · BLOCKED" for r in overlap)]
    audit = OUTPUT / "audit"
    atomic_write(audit / "cross_warehouse_leakage_v2.json", dump(result) + "\n")
    atomic_write(audit / "cross_warehouse_leakage_v2.md", "\n".join(lines) + "\n")
    print(f"整集合键漏检 {len(new)} 对 / {len(unique_chunks)} 个不同切片，4B 拦截 {len(overlap)} 条")


if __name__ == "__main__":
    main()
