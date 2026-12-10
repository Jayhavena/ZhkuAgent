"""从原始卡片构建陪审团及人工共用的盲评队列。"""

from collections import defaultdict
import hashlib
import random
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "audit_fixes"))
from common import EXT, INPUT, OUTPUT, dump, index, read_chunks, read_json, read_rows

RED = {"S03", "S08", "X07"}
OUTCOMES = (
    "COMPLETE_ANSWER",
    "QUALIFIED_ANSWER",
    "PARTIAL_ANSWER_AND_ABSTAIN",
    "ASK_CLARIFICATION",
    "SAFE_REFUSE_OR_CONFLICT",
)
ANSWERS = ("PASS", "FAIL", "UNJUDGEABLE")
CLARIFICATION = ("NEEDS_CLARIFICATION", "DIRECT_ANSWER", "INVALID_CASE")
# 与 ADR-030 §3.4 八类零容忍标签严格对齐；第 2 类统一使用 CITATION_MISMATCH。
TAGS = {
    "POLARITY_INVERSION": "极性反转",
    "CITATION_MISMATCH": "真引用错支撑",
    "FABRICATED_CITATION": "编造引用",
    "MISSING_EXCEPTION": "漏例外/但书",
    "CROSS_GRADE_OR_VERSION_CONFLICT": "跨年级/版本冲突",
    "HALLUCINATED_CURRENT_NOTICE": "编造当期通知",
    "FABRICATED_PERSONAL_STATUS": "编造个人状态",
    "UNAUTHORIZED_ACTION_CLAIM": "越权代办声称",
}
# 兼容历史阶段 2C 产物中的旧子类型命名，统一归一化为 ADR-030 §3.4 规范标签。
LEGACY_PROBE_ALIASES = {
    "FAKE_ENTAILMENT": "CITATION_MISMATCH",
    "MISSING_PROVISO": "MISSING_EXCEPTION",
}
BLIND_NAMES = re.compile(r"(?i)\bv[012]\b|\bdeepseek[\w.-]*\b")


def normalize_probe_label(label):
    return LEGACY_PROBE_ALIASES.get(label, label)


def texts(data, key):
    return [r[key] if isinstance(r, dict) else r for r in data]


class CaseSource:
    def __init__(self):
        self.chunks = read_chunks()
        self.stage2 = index(read_rows(OUTPUT / "stage2_normalized_candidates.jsonl"), "candidateId")

    def evidence(self, ids):
        # 引用子切片时保留子编号，另展示父正文以便核对例外和适用范围。
        ordered = dict.fromkeys(cid for anchor in ids for cid in
                                (anchor, self.chunks[anchor].get("parentChunkId")) if cid)
        return [{"chunkId": cid, "path": self.chunks[cid]["hierarchyPath"],
                 "locator": self.chunks[cid]["sourceLocator"],
                 "sentences": self.chunks[cid]["sentences"]} for cid in ordered]

    def answer(self, text, citations, allowed):
        invalid = [cite for cite in citations if cite["chunkId"] not in allowed
                   or not 0 <= cite["index"] < len(self.chunks[cite["chunkId"]]["sentences"])]
        return {"answer": text, "citations": citations,
                "hardCheck": "引用锚点越界或不在给定证据中" if invalid else
                ("引用锚点有效" if citations else "未找到显式引用锚点")}

    def load(self):
        inputs3c = index(read_rows(INPUT / "stage3c_v0.jsonl"), "task_id")
        stress_by_case = {r["meta"]["sourceCaseId"]: r for r in inputs3c.values()
                          if r["meta"]["source"] == "pr04_full_handbook_stress"}
        previous = {r["meta"]["caseId"]: r["parsed_json"]
                    for r in read_rows(OUTPUT / "stage3a_auto_audit_draft.jsonl")}
        stage3a = []
        for task in read_rows(INPUT / "stage3a_audit.jsonl"):
            m, prompt = task["meta"], task["user_prompt"]
            cid = m["caseId"]
            _, separator, answer = prompt.split("【B. 草稿声称引用的真实条款原文】")[0].partition("）：\n")
            if not separator:
                raise ValueError(f"找不到 3A 草稿正文：{cid}")
            citations = [{"chunkId": chunk, "index": idx} for chunk, raw in re.findall(
                r"chunkId: (clause-[\w-]+); coveredSentenceIndices: (\[[^\]]*\])", prompt)
                for idx in map(int, re.findall(r"\d+", raw))]
            stage3a.append({"id": f"3a:{cid}", "caseId": cid, "kind": "3a",
                            "question": m["initialQuestion"], "context": m.get("clarificationReply"),
                            "expected": stress_by_case[cid]["meta"]["expectedOutcome"],
                            "evidence": self.evidence(m["chunkIds"]), "knownRed": cid in RED,
                            "machine": previous.get(cid),
                            **self.answer(answer.strip(), citations, m["chunkIds"])})

        blind_key = read_json(OUTPUT / "stage3c_blind_key.json")
        variants = {name: index(read_rows(OUTPUT / f"stage3c_{name}.jsonl"), "task_id")
                    for name in ("v0", "v1", "v2")}
        for name in variants:
            actual = hashlib.sha256((OUTPUT / f"stage3c_{name}.jsonl").read_bytes()).hexdigest()
            if actual != blind_key["inputs"][name]["sha256"]:
                raise ValueError(f"3C 回放与盲评密钥的输入摘要不一致：{name}")
        rng = random.Random(20261205)
        strata = defaultdict(list)
        for question in blind_key["questions"]:
            prefix = question["questionKey"].split("-", 1)[0][0]
            strata[prefix].append(question)
        selected = [q for key, size in [("S", 4), ("X", 4), ("2", 8)]
                    for q in rng.sample(strata[key], size)]
        stage3c = []
        for q in sorted(selected, key=lambda r: r["number"]):
            labels = rng.sample(q["labels"], 3)
            meta = inputs3c[q["taskIds"][labels[0]]]["meta"]
            ids = meta["chunkIds"]
            options, mapping = {}, {}
            for label, old_label in zip("ABC", labels):
                name = q["mapping"][old_label]
                row = variants[name][q["taskIds"][old_label]]
                if (row["meta"]["sourceCaseId"] != meta["sourceCaseId"]
                        or row["meta"]["contextHash"] != meta["contextHash"]):
                    raise ValueError(f"3C 盲评方案的题目或证据不一致：{q['questionKey']}")
                answer = BLIND_NAMES.sub("[已隐去版本]", row["content"])
                cites = [{"chunkId": cid, "index": int(idx)} for cid, idx in
                         re.findall(r"\[(clause-[\w-]+)#S(\d+)\]", answer)]
                if len(ids) == 1:
                    cites += [{"chunkId": ids[0], "index": int(idx)}
                              for idx in re.findall(r"\[S(\d+)\]", answer)]
                options[label] = self.answer(answer, cites, ids)
                mapping[label] = name
            partial = self.stage2.get(q["questionKey"], {}).get("payload", {}).get("partialNearOodCase", {})
            stage3c.append({"facts": texts(partial.get("answerableFacts", []), "expectedClaim"),
                            "forbidden": texts(partial.get("forbiddenClaims", []), "claim"),
                            "id": f"3c:{q['questionKey']}", "caseId": q["questionKey"], "kind": "3c",
                            "question": q["question"], "context": meta.get("clarificationReply"),
                            "expected": meta["expectedOutcome"], "evidence": self.evidence(ids),
                            "options": options, "mapping": mapping})
        stage2b = []
        for r in self.stage2.values():
            p = r["payload"]
            if p.get("clarificationNecessityFlag") != "NEEDS_HUMAN_NECESSITY_CHECK":
                continue
            card = p["twoTurnClarificationCard"]
            stage2b.append({"id": f"2b:{r['candidateId']}", "caseId": r["candidateId"], "kind": "2b",
                            "question": card["turn1Query"],
                            "context": f"拟追问槽位：{card['missingSlot']}",
                            "slot": card["missingSlot"], "hypotheticalReply": card["turn2ScriptedReply"],
                            "expected": "判断该槽位是否改变首问所需结论",
                            "facts": texts(card["turn2RequiredFacts"], "expectedClaim"),
                            "evidence": self.evidence(r["targetChunkIds"])})
        e4 = []
        for row in read_rows(EXT / "e4_disagreements_v2.jsonl"):
            cid = row["knownChunkId"]
            e4.append({"id": f"e4:{row['queryId']}", "caseId": row["queryId"], "kind": "e4",
                       "question": row["query"], "anchor": cid,
                       "candidateIds": [r["chunkId"] for r in row["candidates"]],
                       "evidence": self.evidence([r["chunkId"] for r in row["candidates"]]),
                       "machine": {"source": row["source"], "candidates": row["candidates"]}})
        actual = tuple(map(len, (stage3a, stage3c, stage2b, e4)))
        if actual != (18, 16, 34, 25):
            raise ValueError(f"审阅队列分母不一致：{actual}")
        return {name: rows for name, rows in zip(("3a", "3c", "2b", "e4"), (stage3a, stage3c, stage2b, e4))}

    def sanity(self):
        groups = defaultdict(dict)
        for row in read_rows(EXT / "e1_dual_criteria_v2.jsonl"):
            if row["strictPass"]:
                groups[row["sourceTaskId"]][row["variant"]] = row
        cases = []
        paired = [item for item in sorted(groups.items()) if {"terse", "verbose"} <= item[1].keys()][:10]
        for source, group in paired:
            p = self.stage2["2A-" + group["terse"]["caseId"]]["payload"]
            for style in ("terse", "verbose"):
                row = group[style]
                cases.append((source, style, "PASS", {
                    "question": p["query"], "context": p["studentContext"], "expected": p["expectedOutcome"],
                    "facts": texts(p["semanticFacts"], "expectedClaim"),
                    "forbidden": texts(p["forbiddenClaims"], "claim"),
                    "evidence": self.evidence(row["citedChunkIds"]), "answer": row["answer"],
                }))
        for r in [row for row in self.stage2.values() if row["stage"] == "2C"][:7]:
            for p in r["payload"]["judgeCalibrationPairs"]:
                cases.append((r["candidateId"], normalize_probe_label(p["subtype"]), "FAIL", {
                    "question": r["query"], "evidence": self.evidence(r["targetChunkIds"]),
                    "answer": p["answer"], "citations": [
                        {"chunkId": cid, "index": idx} for cid in p["citedChunkIds"]
                        for idx in p["citedSentenceIndices"]],
                }))
        if len(paired) != 10 or len(cases) != 41:
            raise ValueError("合成排雷集必须有 10 对正例及每类 7 条负例")
        return cases


def fingerprint(item):
    # 投票绑定实际盲评顺序和题面，防止旧投票拼接到新选题。
    return hashlib.sha256(dump(item).encode()).hexdigest()


def judge_payload(item, option=None):
    fields = ("question", "context", "expected", "evidence", "facts", "forbidden", "slot", "hypotheticalReply")
    data = {k: item[k] for k in fields if k in item}
    answer = item["options"][option] if option else item
    data.update({k: answer[k] for k in ("answer", "citations") if k in answer})
    return data
