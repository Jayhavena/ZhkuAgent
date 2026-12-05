#!/usr/bin/env python3
"""从原始任务包复核 E4，防止主锚点漏读时空集误判通过。"""

from collections import defaultdict
from common import EXT, INPUT, atomic_write, index, jsonl, read_chunks, read_rows


def validate(packs, outputs, chunks):
    pools = {}
    expected, matched = set(), set()
    for task_id, task in packs.items():
        meta = task["meta"]
        qid, anchor = meta["queryId"], meta["knownChunkId"]
        pool = pools.setdefault(qid, {
            "queryId": qid, "query": meta["query"], "source": meta["source"],
            "knownChunkId": anchor, "candidates": [],
        })
        if (pool["query"], pool["source"], pool["knownChunkId"]) != (
            meta["query"], meta["source"], anchor
        ):
            raise ValueError(f"同一问题的包元数据不一致：{qid}")
        if anchor:
            expected.add((qid, anchor))
        output = outputs.get(task_id)
        if output is None:
            continue
        payload = output["parsed_json"]
        grades = index(payload["grades"], "chunkId")
        ids = meta["candidateChunkIds"]
        if (payload["taskId"] != task_id or payload["queryId"] != qid
                or len(set(ids)) != len(ids) or set(grades) != set(ids)):
            raise ValueError(f"候选映射不一致：{task_id}")
        for cid in ids:
            grade = grades[cid]["relevanceGrade"]
            if cid not in chunks or type(grade) is not int or grade not in (0, 1, 2):
                raise ValueError(f"无效切片或分数：{task_id}/{cid}")
            if cid == anchor:
                matched.add((qid, cid))
            pool["candidates"].append({**grades[cid], "packIndex": meta["packIndex"]})
    if expected and not matched:
        raise ValueError("预置主切片匹配分母为 0（0/0），阻断 E4 校验")
    if set(packs) != set(outputs) or expected != matched:
        raise ValueError("E4 存在缺包、额外包或预置主切片未匹配")
    for pool in pools.values():
        candidates = index(pool["candidates"], "chunkId")
        pool["anchorGrade"] = candidates[pool["knownChunkId"]]["relevanceGrade"]
        pool["noGradeTwo"] = all(item["relevanceGrade"] < 2 for item in candidates.values())
    return list(pools.values())


def main():
    paths = sorted((INPUT / "ext").glob("e4_shard_??.jsonl"))
    packs = index((r for path in paths for r in read_rows(path)), "task_id")
    outputs = index((r for path in paths for r in read_rows(EXT / path.name)), "task_id")
    if not packs:
        raise ValueError("找不到 E4 输入包")
    pools = validate(packs, outputs, read_chunks())
    stats = defaultdict(list)
    for pool in pools:
        stats[pool["source"]].append(pool["anchorGrade"])
    disagreements = sorted(
        (p for p in pools if p["anchorGrade"] < 2),
        key=lambda p: (p["source"] != "2C", not p["noGradeTwo"], p["queryId"]),
    )
    lines = ["# E4 校验 v2", "",
             "口径：预标注与构造锚点吻合度，非完整检索真值。", "",
             f"逐包通过：{len(packs)} 包 / {sum(len(p['candidates']) for p in pools)} 对映射。", "",
             "| 来源 | 主切片获评 2 | 吻合度 | 获评 1 | 获评 0 |",
             "| --- | ---: | ---: | ---: | ---: |"]
    for source, grades in [*((s, stats[s]) for s in ("4B", "2A", "2C")),
                           ("全量", [p["anchorGrade"] for p in pools])]:
        hit, size = grades.count(2), len(grades)
        lines.append(f"| {source} | {hit}/{size} | {hit/size:.1%} | {grades.count(1)} | {grades.count(0)} |")
    agrees = (len(pools), len(pools) - len(disagreements)) == (200, 175)
    lines += ["", f"与 175/200 = 87.5% 一致：{agrees}。", "",
              f"主切片未达 2：{len(disagreements)} 题。全池无 2："
              + "、".join(p["queryId"] for p in pools if p["noGradeTwo"]) + "。"]
    atomic_write(EXT / "e4_disagreements_v2.jsonl", jsonl(disagreements))
    atomic_write(EXT / "e4_validation_v2.md", "\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
