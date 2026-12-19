#!/usr/bin/env python3
"""统一评测题集注册表与防撞/防污染/跨集锚点重叠离线护栏。"""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[3]
REVIEW_UI = Path(__file__).resolve().parent
REGISTRY_PATH = REVIEW_UI / "dataset-registry.json"
BATCH = REVIEW_UI.parent
if str(BATCH) not in sys.path:
    sys.path.insert(0, str(BATCH))


def _norm_text(text):
    return re.sub(r"[\s，。！？；：、“”‘’（）()【】\[\],.!?;:\"'`]+", "", (text or "").lower())


def _extract_anchors(row):
    keys = []
    for k in row.get("anchorKeys") or []:
        if isinstance(k, str):
            keys.append(k)
    for a in row.get("anchors") or []:
        if isinstance(a, dict):
            k = a.get("key") or a.get("chunkId")
            if isinstance(k, str):
                keys.append(k)
    for a in row.get("evidenceAnchors") or []:
        if isinstance(a, dict) and isinstance(a.get("chunkId"), str):
            keys.append(a["chunkId"])
    for a in row.get("requiredEvidence") or []:
        if isinstance(a, dict) and isinstance(a.get("locatorId"), str):
            keys.append(a["locatorId"])
    return sorted(set(keys))


def _load_entries(entry):
    path = ROOT / entry["path"]
    if not path.is_file():
        return None, [f"MISSING_FILE:{entry['id']}:{entry['path']}"]
    fmt = entry.get("format", "jsonl")
    if fmt == "jsonl":
        rows = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    elif fmt == "json_cases":
        rows = json.loads(path.read_text(encoding="utf-8")).get("cases", [])
    else:
        return None, [f"UNKNOWN_FORMAT:{entry['id']}:{fmt}"]
    return rows, []


def validate_registry(registry_path=REGISTRY_PATH, chunks_path=None):
    reg = json.loads(Path(registry_path).read_text(encoding="utf-8"))
    violations = []
    dataset_stats = []
    id_owners = {}
    q_owners = {}
    anchor_owners = {}
    disjoint_pairs = [tuple(p) for p in reg.get("disjointAnchorPairs", [])]

    chunk_docs = {}
    if chunks_path and Path(chunks_path).is_file():
        for line in Path(chunks_path).read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            ch = json.loads(line)
            doc = (ch.get("hierarchyPath") or "").split(">")[0].strip() or "UNKNOWN"
            chunk_docs[ch["chunkId"]] = doc

    all_covered_docs = set()
    all_covered_chunks = set()
    by_id_anchors = {}
    layer_counts = Counter()

    for entry in reg.get("datasets", []):
        did = entry["id"]
        layer = entry.get("layer", "UNSPECIFIED")
        rows, errs = _load_entries(entry)
        violations.extend(errs)
        if rows is None:
            continue
        id_field = entry.get("idField", "caseId")
        q_field = entry.get("questionField", "question")
        local_ids = set()
        ds_anchors = set()
        ds_docs = set()
        bad_schema = 0

        for idx, row in enumerate(rows, 1):
            cid = row.get(id_field)
            if not isinstance(cid, str) or not cid.strip():
                violations.append(f"MISSING_ID:{did}:row={idx}")
                bad_schema += 1
                continue
            if cid in local_ids:
                violations.append(f"DUPLICATE_LOCAL_ID:{did}:{cid}")
            local_ids.add(cid)

            if entry.get("globalUniqueId", True):
                prev = id_owners.get(cid)
                if prev and prev != did:
                    violations.append(f"DUPLICATE_GLOBAL_ID:{cid}:{prev}!={did}")
                id_owners[cid] = did

            q = _norm_text(row.get(q_field))
            if entry.get("checkDuplicateQuestion", True) and len(q) >= 8:
                prev_q = q_owners.get(q)
                if prev_q and prev_q[0] != did:
                    if not entry.get("allowQuestionOverlapWith") or prev_q[0] not in entry["allowQuestionOverlapWith"]:
                        violations.append(f"DUPLICATE_QUESTION:{did}:{cid}~{prev_q[0]}:{prev_q[1]}")
                else:
                    q_owners[q] = (did, cid)

            for ak in _extract_anchors(row):
                ds_anchors.add(ak)
                anchor_owners.setdefault(ak, set()).add(did)
                all_covered_chunks.add(ak)
                if ak in chunk_docs:
                    ds_docs.add(chunk_docs[ak])
                    all_covered_docs.add(chunk_docs[ak])

        by_id_anchors[did] = ds_anchors
        if entry.get("expectedCount") is not None and len(rows) != entry["expectedCount"]:
            violations.append(f"COUNT_MISMATCH:{did}:expected={entry['expectedCount']}:actual={len(rows)}")
        if entry.get("sha256"):
            actual_sha = hashlib.sha256((ROOT / entry["path"]).read_bytes()).hexdigest()
            if actual_sha != entry["sha256"]:
                violations.append(f"SHA256_MISMATCH:{did}")
        layer_counts[layer] += len(rows)
        dataset_stats.append({
            "id": did,
            "layer": layer,
            "reviewStatus": entry.get("reviewStatus", "UNKNOWN"),
            "count": len(rows),
            "uniqueAnchors": len(ds_anchors),
            "coveredDocs": len(ds_docs) if chunk_docs else None,
            "badSchema": bad_schema,
        })

    for left, right in disjoint_pairs:
        overlap = sorted(by_id_anchors.get(left, set()) & by_id_anchors.get(right, set()))
        if overlap:
            violations.append(f"DISJOINT_ANCHOR_OVERLAP:{left}&{right}:{overlap[:10]}")

    summary = {
        "passed": len(violations) == 0,
        "datasetCount": len(dataset_stats),
        "layerCounts": dict(layer_counts),
        "totalCoveredChunks": len(all_covered_chunks),
        "totalCoveredDocs": len(all_covered_docs) if chunk_docs else None,
        "totalCorpusDocs": len(set(chunk_docs.values())) if chunk_docs else None,
        "datasets": dataset_stats,
        "violationCount": len(violations),
        "violations": violations,
    }
    return summary


def main():
    parser = argparse.ArgumentParser(description="校验统一评测题集注册表与防撞防污染护栏")
    parser.add_argument("--registry", default=str(REGISTRY_PATH))
    parser.add_argument("--chunks", default=None)
    parser.add_argument("--summary", default=None)
    args = parser.parse_args()
    result = validate_registry(args.registry, args.chunks)
    text = json.dumps(result, ensure_ascii=False, indent=2)
    if args.summary:
        out = Path(args.summary)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(text + "\n", encoding="utf-8")
    print(text)
    raise SystemExit(0 if result["passed"] else 1)


if __name__ == "__main__":
    main()
