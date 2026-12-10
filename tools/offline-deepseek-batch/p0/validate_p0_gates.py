#!/usr/bin/env python3
"""ADR-030 P0 前置工程门禁确定性校验器（P0-1 / P0-5 / 可选 P0-2 指纹校验）。"""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import sys
from typing import Any

P0_DIR_DEFAULT = Path(__file__).resolve().parent
JURY_DIR = P0_DIR_DEFAULT.parent / "jury"
if str(JURY_DIR) not in sys.path:
    sys.path.insert(0, str(JURY_DIR))

import review_cases  # noqa: E402

REQUIRED_DUAL_DENOMINATOR_KEYS = ("D_all", "D_judged", "pass_all", "pass_judged", "unjudgeable_rate")
REQUIRED_ENV_FINGERPRINT_FIELDS = (
    "gitBranch",
    "gitCommit",
    "dirtyDiffHash",
    "jarSha256",
    "dbSchemaVersion",
    "chunksExportHash",
    "promptAndRubricHashes",
    "modelProviderConfig",
    "runtimeVersions",
    "seed",
    "runDateUtc",
)


def validate_scope_lock(scope_lock_path: Path, *, require_frozen: bool = False) -> list[str]:
    errors: list[str] = []
    if not scope_lock_path.is_file():
        return [f"缺少 scope-lock.json: {scope_lock_path}"]

    try:
        data = json.loads(scope_lock_path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        return [f"scope-lock.json JSON 解析失败: {exc}"]

    if not isinstance(data, dict):
        return ["scope-lock.json 根节点必须是对象"]

    if data.get("rubricVersion") != "v1.0-pilot":
        errors.append(f"rubricVersion 必须为 v1.0-pilot，当前={data.get('rubricVersion')!r}")
    if data.get("labelSchemaVersion") != "adr030-8label-v1":
        errors.append(f"labelSchemaVersion 必须为 adr030-8label-v1，当前={data.get('labelSchemaVersion')!r}")
    if not isinstance(data.get("seed"), int):
        errors.append("seed 必须为整数")
    if data.get("reviewerMode") != "SELF_REVIEWED_SINGLE_REVIEWER":
        errors.append(f"reviewerMode 必须为 SELF_REVIEWED_SINGLE_REVIEWER，当前={data.get('reviewerMode')!r}")
    if data.get("owner") != "Jayhavena":
        errors.append(f"owner 必须为 Jayhavena，当前={data.get('owner')!r}")
    max_calls = data.get("maxProviderCallsPerRun")
    if not isinstance(max_calls, int) or max_calls <= 0:
        errors.append(f"maxProviderCallsPerRun 必须为正整数，当前={max_calls!r}")

    vb = data.get("versionBoundary")
    if not isinstance(vb, dict):
        errors.append("缺少 versionBoundary 对象")
    else:
        if vb.get("evaluatesOnly2025TextSupport") is not True:
            errors.append("versionBoundary.evaluatesOnly2025TextSupport 必须为 true")
        if vb.get("evaluates2026CurrentNotices") is not False:
            errors.append("versionBoundary.evaluates2026CurrentNotices 必须为 false")

    ta = data.get("targetAudience")
    if not isinstance(ta, dict):
        errors.append("缺少 targetAudience 对象")
    else:
        if ta.get("included") != "全日制普通本科生":
            errors.append("targetAudience.included 必须为 全日制普通本科生")
        if ta.get("includedGrades") != ["2022级", "2023级", "2024级", "2025级"]:
            errors.append(f"targetAudience.includedGrades 不匹配: {ta.get('includedGrades')!r}")
        for excl in ("研究生", "成人教育学生", "来华留学生"):
            if excl not in (ta.get("excluded") or []):
                errors.append(f"targetAudience.excluded 缺少 {excl}")

    if data.get("allowedOutcomes") != list(review_cases.OUTCOMES):
        errors.append("allowedOutcomes 与 ADR-030 五种终态不一致")
    if data.get("zeroToleranceLabels") != list(review_cases.TAGS.keys()):
        errors.append("zeroToleranceLabels 与 ADR-030 八类零容忍标签不一致")

    duals = data.get("dualDenominators")
    if not isinstance(duals, dict):
        errors.append("缺少 dualDenominators 对象")
    else:
        for key in REQUIRED_DUAL_DENOMINATOR_KEYS:
            if not isinstance(duals.get(key), str) or not duals[key].strip():
                errors.append(f"dualDenominators 缺少公式定义 {key}")

    frozen = data.get("frozen")
    q_status = data.get("questionListStatus")
    if not isinstance(frozen, bool):
        errors.append("frozen 必须为布尔值")
    else:
        if require_frozen and not frozen:
            errors.append("已开启 --require-frozen，但 scope-lock.frozen 为 false")
        if not frozen and q_status == "FROZEN":
            errors.append("frozen=false 时 questionListStatus 不能标记为 FROZEN")
        if frozen and q_status != "FROZEN":
            errors.append("frozen=true 时 questionListStatus 必须为 FROZEN")

    plan = data.get("l2EvaluationPlan")
    if not isinstance(plan, dict):
        errors.append("缺少 l2EvaluationPlan 对象")
    else:
        if plan.get("questionsPerTopic") != 16:
            errors.append(f"l2EvaluationPlan.questionsPerTopic 必须为 16，当前={plan.get('questionsPerTopic')!r}")
        if plan.get("totalQuestions") != 48:
            errors.append(f"l2EvaluationPlan.totalQuestions 必须为 48，当前={plan.get('totalQuestions')!r}")
        topics = plan.get("topics")
        if not isinstance(topics, list) or len(topics) != 3:
            errors.append("l2EvaluationPlan.topics 必须恰好包含 3 个主题")
        else:
            global_qids: list[str] = []
            topic_titles_by_id: list[tuple[str, list[str]]] = []
            for topic in topics:
                tid = topic.get("topicId", "<unknown>")
                if topic.get("l2QuestionTarget") != 16:
                    errors.append(f"主题 {tid} 的 l2QuestionTarget 必须为 16")
                regs = topic.get("regulations")
                topic_reg_titles: list[str] = []
                if not isinstance(regs, list) or not regs:
                    errors.append(f"主题 {tid} 缺少已核对的 regulations 列表")
                else:
                    for reg in regs:
                        title = reg.get("title") if isinstance(reg, dict) else None
                        if not isinstance(title, str) or not title.strip():
                            errors.append(f"主题 {tid} 存在空规章标题")
                        elif "TBD_FROM_CORPUS" in title:
                            errors.append(f"主题 {tid} regulations 仍含未定占位符 {title}")
                        else:
                            topic_reg_titles.append(title)
                supp_regs = topic.get("supplementaryRegulations")
                if not isinstance(supp_regs, list):
                    errors.append(f"主题 {tid} 缺少 supplementaryRegulations 数组")
                else:
                    for sreg in supp_regs:
                        stitle = sreg.get("title") if isinstance(sreg, dict) else sreg
                        if not isinstance(stitle, str) or not stitle.strip():
                            errors.append(f"主题 {tid} supplementaryRegulations 存在空规章标题")
                        elif "TBD_FROM_CORPUS" in stitle:
                            errors.append(f"主题 {tid} supplementaryRegulations 仍含未定占位符 {stitle}")
                        else:
                            topic_reg_titles.append(stitle)
                qids = topic.get("questionIds")
                if not isinstance(qids, list):
                    errors.append(f"主题 {tid} 的 questionIds 必须为数组")
                elif frozen:
                    if len(qids) != 16:
                        errors.append(f"主题 {tid} 在 frozen=true 时必须包含 16 个 questionIds，实际={len(qids)}")
                    elif len(set(qids)) != 16 or any(not isinstance(q, str) or not q.strip() for q in qids):
                        errors.append(f"主题 {tid} 的 questionIds 存在重复或空字符串")
                    else:
                        global_qids.extend(qids)
                topic_titles_by_id.append((tid, topic_reg_titles))
            if frozen and len(global_qids) == 48 and len(set(global_qids)) != 48:
                errors.append("l2EvaluationPlan 全局 48 题 questionIds 跨主题存在重复")

    inventory = data.get("corpusInventory")
    if not isinstance(inventory, dict):
        errors.append("缺少 corpusInventory 全手册规章清点对象")
    else:
        inc = inventory.get("includedRegulations")
        exc = inventory.get("excludedRegulations")
        unnamed = inventory.get("unnamedPrefixSections")
        if not isinstance(inc, list) or not isinstance(exc, list) or not isinstance(unnamed, list):
            errors.append("corpusInventory 缺少 includedRegulations / excludedRegulations / unnamedPrefixSections 数组")
        else:
            inc_titles = [r.get("title") for r in inc if isinstance(r, dict) and isinstance(r.get("title"), str)]
            exc_titles = [r.get("title") for r in exc if isinstance(r, dict) and isinstance(r.get("title"), str)]
            if len(inc_titles) != len(set(inc_titles)) or len(exc_titles) != len(set(exc_titles)):
                errors.append("corpusInventory 规章清单内部存在重复标题")
            overlap_titles = set(inc_titles) & set(exc_titles)
            if overlap_titles:
                errors.append(f"corpusInventory 纳入与排除规章存在交叉: {sorted(overlap_titles)}")
            total_named = len(inc_titles) + len(exc_titles)
            if inventory.get("namedRegulationCount") != total_named or total_named != 49:
                errors.append(f"corpusInventory 命名规章总数须为 49，当前={total_named} (declared={inventory.get('namedRegulationCount')})")
            sum_inc = sum(r.get("chunkCount", 0) for r in inc if isinstance(r, dict))
            sum_exc = sum(r.get("chunkCount", 0) for r in exc if isinstance(r, dict))
            sum_unnamed = sum(r.get("chunkCount", 0) for r in unnamed if isinstance(r, dict))
            total_chunks = sum_inc + sum_exc + sum_unnamed
            if total_chunks != inventory.get("totalChunks") or total_chunks != 1281:
                errors.append(f"corpusInventory 切片总数须精确等于 1281，当前实算={total_chunks}")
            inc_set = set(inc_titles)
            if isinstance(plan, dict) and isinstance(plan.get("topics"), list) and len(plan["topics"]) == 3:
                for tid, titles in topic_titles_by_id:
                    for title in titles:
                        if title not in inc_set:
                            errors.append(f"主题 {tid} 引用了未登记在 corpusInventory.includedRegulations 的规章: {title}")

    return errors


def validate_p0_5_assets(rubric_path: Path, negatives_path: Path) -> list[str]:
    errors: list[str] = []
    if not rubric_path.is_file():
        errors.append(f"缺少 P0-5 rubric 文件: {rubric_path}")
    else:
        rubric_text = rubric_path.read_text(encoding="utf-8")
        for token in ("v1.0-pilot", "adr030-8label-v1", *review_cases.OUTCOMES, *review_cases.TAGS.keys()):
            if token not in rubric_text:
                errors.append(f"p0_5_rubric_v1.md 缺少关键标记: {token}")
        for idx in range(1, 9):
            neg_id = f"P0-5-NEG-0{idx}"
            if neg_id not in rubric_text:
                errors.append(f"p0_5_rubric_v1.md 缺少试标示例引用: {neg_id}")

    if not negatives_path.is_file():
        errors.append(f"缺少 P0-5 合成负例文件: {negatives_path}")
    else:
        raw_lines = [ln for ln in negatives_path.read_text(encoding="utf-8").splitlines() if ln.strip()]
        if len(raw_lines) != 8:
            errors.append(f"p0_5_synthetic_negatives.jsonl 必须恰有 8 条，当前={len(raw_lines)}")
        seen_ids: set[str] = set()
        seen_labels: list[str] = []
        for idx, line in enumerate(raw_lines, start=1):
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                errors.append(f"负例第 {idx} 行 JSON 解析失败: {exc}")
                continue
            cid = row.get("caseId")
            if not cid or cid in seen_ids:
                errors.append(f"负例第 {idx} 行 caseId 缺失或重复: {cid!r}")
            else:
                seen_ids.add(cid)
            if row.get("synthetic") is not True or row.get("samplingStatus") != "SYNTHETIC":
                errors.append(f"负例 {cid} 必须显式标记 synthetic=true 且 samplingStatus=SYNTHETIC")
            if row.get("expectedDecision") != "FAIL":
                errors.append(f"负例 {cid} expectedDecision 必须为 FAIL")
            ref = row.get("referenceClause")
            if not isinstance(ref, dict) or not all(
                isinstance(ref.get(k), str) and ref[k].strip()
                for k in ("regulation", "clauseId", "chunkId", "text")
            ):
                errors.append(f"负例 {cid} 的 referenceClause 缺少必填字符串字段")
            labels = row.get("expectedLabels")
            if not isinstance(labels, list) or len(labels) != 1 or labels[0] not in review_cases.TAGS:
                errors.append(f"负例 {cid} expectedLabels 必须恰含 1 个 ADR-030 规范标签: {labels!r}")
            else:
                seen_labels.append(labels[0])
        if len(raw_lines) == 8 and set(seen_labels) != set(review_cases.TAGS.keys()):
            errors.append(f"8 条合成负例未形成对 8 类标签的一一覆盖: {seen_labels!r}")

    return errors


def validate_env_fingerprint(
    fp_path: Path,
    *,
    manifest_path: Path | None = None,
    strict: bool = False,
) -> list[str]:
    errors: list[str] = []
    if not fp_path.is_file():
        return [f"缺少 env-fingerprint.json: {fp_path}"]

    try:
        fp_bytes = fp_path.read_bytes()
        fp = json.loads(fp_bytes.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        return [f"env-fingerprint.json 解析失败: {exc}"]

    if not isinstance(fp, dict):
        return ["env-fingerprint.json 根节点必须是对象"]

    for field in REQUIRED_ENV_FINGERPRINT_FIELDS:
        if field not in fp or fp[field] in (None, ""):
            errors.append(f"env-fingerprint.json 缺少 ADR-030 S02 必需字段: {field}")

    if strict:
        if fp.get("jarSha256") == "NOT_BUILT":
            errors.append("严格模式阻断: knowledge JAR 尚未构建 (jarSha256=NOT_BUILT)")
        if fp.get("chunksExportHash") == "MISSING":
            errors.append("严格模式阻断: 缺少 chunks 导出文件摘要 (chunksExportHash=MISSING)")
        db = fp.get("dbSchemaVersion")
        if isinstance(db, dict) and db.get("latestVersion") == "MISSING":
            errors.append("严格模式阻断: 未检测到 Flyway 数据库迁移版本")

    if manifest_path is not None:
        if not manifest_path.is_file():
            errors.append(f"缺少 manifest.json: {manifest_path}")
        else:
            try:
                manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            except json.JSONDecodeError as exc:
                errors.append(f"manifest.json 解析失败: {exc}")
                return errors
            expected_sha = hashlib.sha256(fp_bytes).hexdigest()
            if manifest.get("envFingerprintSha256") != expected_sha:
                errors.append(
                    f"manifest.envFingerprintSha256 与实际 env-fingerprint.json 摘要不一致: "
                    f"{manifest.get('envFingerprintSha256')} != {expected_sha}"
                )
            for req in ("runId", "gitBranch", "gitCommit", "dirtyDiffHash", "review_status", "owner"):
                if not manifest.get(req):
                    errors.append(f"manifest.json 缺少必填字段: {req}")

    return errors


def validate_all(
    *,
    p0_dir: Path = P0_DIR_DEFAULT,
    env_fingerprint_path: Path | None = None,
    manifest_path: Path | None = None,
    strict: bool = False,
    require_frozen: bool = False,
) -> dict[str, Any]:
    errors: list[str] = []
    scope_lock_path = p0_dir / "scope-lock.json"
    rubric_path = p0_dir / "p0_5_rubric_v1.md"
    negatives_path = p0_dir / "p0_5_synthetic_negatives.jsonl"

    errors.extend(validate_scope_lock(scope_lock_path, require_frozen=require_frozen))
    errors.extend(validate_p0_5_assets(rubric_path, negatives_path))
    if env_fingerprint_path is not None:
        errors.extend(validate_env_fingerprint(env_fingerprint_path, manifest_path=manifest_path, strict=strict))
    elif manifest_path is not None:
        errors.append("指定 --manifest 时必须同时通过 --env-fingerprint 指定指纹文件")

    scope_data = json.loads(scope_lock_path.read_text(encoding="utf-8")) if scope_lock_path.is_file() else {}
    return {
        "passed": len(errors) == 0,
        "errorCount": len(errors),
        "errors": errors,
        "frozen": scope_data.get("frozen"),
        "questionListStatus": scope_data.get("questionListStatus"),
        "rubricVersion": scope_data.get("rubricVersion"),
        "labelSchemaVersion": scope_data.get("labelSchemaVersion"),
        "reviewerMode": scope_data.get("reviewerMode"),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--p0-dir", type=Path, default=P0_DIR_DEFAULT)
    parser.add_argument("--env-fingerprint", type=Path, default=None)
    parser.add_argument("--manifest", type=Path, default=None)
    parser.add_argument("--strict", action="store_true")
    parser.add_argument("--require-frozen", action="store_true")
    parser.add_argument("--summary", type=Path, default=None, help="可选：写入 JSON 校验摘要")
    args = parser.parse_args(argv)

    summary = validate_all(
        p0_dir=args.p0_dir,
        env_fingerprint_path=args.env_fingerprint,
        manifest_path=args.manifest,
        strict=args.strict,
        require_frozen=args.require_frozen,
    )
    if args.summary is not None:
        args.summary.parent.mkdir(parents=True, exist_ok=True)
        args.summary.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    if summary["passed"]:
        print(
            f"P0_GATES_PASSED: rubric={summary['rubricVersion']} labels={summary['labelSchemaVersion']} "
            f"frozen={summary['frozen']} questionListStatus={summary['questionListStatus']}"
        )
        return 0

    for err in summary["errors"]:
        print(f"[P0_GATE_ERROR] {err}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
