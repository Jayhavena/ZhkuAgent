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
BATCH_DIR = P0_DIR_DEFAULT.parent
REPO_ROOT_DEFAULT = BATCH_DIR.parents[1]
JURY_DIR = BATCH_DIR / "jury"
for _path in (str(BATCH_DIR), str(JURY_DIR)):
    if _path not in sys.path:
        sys.path.insert(0, _path)

import post_filter  # noqa: E402
import review_cases  # noqa: E402
import stage2_common  # noqa: E402

REQUIRED_DUAL_DENOMINATOR_KEYS = ("D_all", "D_judged", "pass_all", "pass_judged", "unjudgeable_rate")
EXPECTED_R2_TOPIC_PREFIXES = {
    "elective_courses": "R2-EL-",
    "assessment_makeup_retake": "R2-AS-",
    "academic_status_graduation_degree": "R2-AC-",
}
HISTORICAL_TUNING_QUESTION_FILES = (
    "knowledge/src/test/resources/agent-effect-eval/rule-fact-check-effect-v2-dev.json",
    "knowledge/src/test/resources/eval/slices/dev.json",
    "knowledge/src/test/resources/eval/slices/holdout.json",
    "knowledge/src/test/resources/eval/datasets/five-level-routing-v1.json",
    "docs/engineering-ledger/evidence/pr04-full-handbook-stress/cases.json",
    "docs/evidence/rule-check-refactor/2026-10-07/r0-baseline-01/quality-cases-draft.json",
    "tools/offline-deepseek-batch/p0/p0_5_synthetic_negatives.jsonl",
)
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


def load_historical_tuning_questions(repo_root: Path = REPO_ROOT_DEFAULT) -> list[tuple[str, str, str]]:
    """收集仓库内全部已知历史调优/评测/压测/合成题面，用于 R2 草案零重复校验。"""
    collected: list[tuple[str, str, str]] = []
    for rel in HISTORICAL_TUNING_QUESTION_FILES:
        path = repo_root / rel
        if not path.is_file():
            continue
        if path.suffix == ".jsonl":
            for idx, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
                if not line.strip():
                    continue
                row = json.loads(line)
                q = str(row.get("question") or row.get("query") or "").strip()
                if q:
                    collected.append((rel, str(row.get("caseId") or f"line-{idx}"), q))
        else:
            data = json.loads(path.read_text(encoding="utf-8"))
            items = data.get("cases") if isinstance(data, dict) else data
            for idx, item in enumerate(items or (), start=1):
                if not isinstance(item, dict):
                    continue
                q = str(
                    item.get("question")
                    or item.get("query")
                    or item.get("initial_question")
                    or item.get("initialQuestion")
                    or item.get("userQuestion")
                    or ""
                ).strip()
                if q:
                    qid = str(item.get("id") or item.get("caseId") or f"item-{idx}")
                    collected.append((rel, qid, q))
    return collected


def validate_r2_candidates_draft(
    draft_path: Path,
    scope_lock_path: Path,
    *,
    repo_root: Path = REPO_ROOT_DEFAULT,
    chunks_path: Path | None = None,
    max_overlap: float = post_filter.MAX_LEXICAL_OVERLAP,
) -> list[str]:
    """校验 48 道 R2 候选草案结构、主题覆盖、与旧调优题零重复及可选真切片锚点/Jaccard 校验。"""
    errors: list[str] = []
    if not draft_path.is_file():
        return [f"缺少 P0-6 R2 候选草案文件: {draft_path}"]

    raw_lines = [ln for ln in draft_path.read_text(encoding="utf-8").splitlines() if ln.strip()]
    if len(raw_lines) != 48:
        errors.append(f"p0_6_r2_candidates_draft.jsonl 必须恰有 48 条，当前={len(raw_lines)}")

    topic_regs: dict[str, set[str]] = {}
    if scope_lock_path.is_file():
        scope = json.loads(scope_lock_path.read_text(encoding="utf-8"))
        for topic in (scope.get("l2EvaluationPlan") or {}).get("topics") or []:
            tid = topic.get("topicId")
            allowed: set[str] = set()
            for group_key in ("regulations", "supplementaryRegulations"):
                for entry in topic.get(group_key) or []:
                    title = entry.get("title") if isinstance(entry, dict) else entry
                    if isinstance(title, str) and title.strip():
                        allowed.add(title)
            if tid:
                topic_regs[tid] = allowed

    historical = load_historical_tuning_questions(repo_root)
    validator = None
    by_chunk: dict[str, dict[str, Any]] = {}
    if chunks_path is not None:
        if not chunks_path.is_file():
            errors.append(f"指定的切片文件不存在: {chunks_path}")
        else:
            chunks = stage2_common.load_chunks(chunks_path)
            by_chunk = {c["chunkId"]: c for c in chunks}
            validator = post_filter.Validator(chunks)

    seen_ids: set[str] = set()
    seen_questions: set[str] = set()
    seen_families: set[str] = set()
    per_topic_ids: dict[str, list[str]] = {tid: [] for tid in EXPECTED_R2_TOPIC_PREFIXES}
    seen_outcomes_by_topic: dict[str, set[str]] = {tid: set() for tid in EXPECTED_R2_TOPIC_PREFIXES}
    seen_risk_tags: set[str] = set()
    parsed_rows: list[dict[str, Any]] = []
    post_filter_2a_rows: list[dict[str, Any]] = []

    for idx, line in enumerate(raw_lines, start=1):
        try:
            row = json.loads(line)
        except json.JSONDecodeError as exc:
            errors.append(f"R2 草案第 {idx} 行 JSON 解析失败: {exc}")
            continue
        if not isinstance(row, dict):
            errors.append(f"R2 草案第 {idx} 行必须是 JSON 对象")
            continue
        parsed_rows.append(row)

        cid = row.get("caseId")
        tid = row.get("topicId")
        if not isinstance(cid, str) or not cid.strip():
            errors.append(f"R2 草案第 {idx} 行缺少 caseId")
            continue
        if cid in seen_ids:
            errors.append(f"R2 草案存在重复 caseId: {cid}")
        seen_ids.add(cid)

        if tid not in EXPECTED_R2_TOPIC_PREFIXES:
            errors.append(f"{cid} topicId 非法: {tid!r}")
        else:
            prefix = EXPECTED_R2_TOPIC_PREFIXES[tid]
            if not cid.startswith(prefix):
                errors.append(f"{cid} 与 topicId={tid} 的题号前缀 {prefix} 不一致")
            per_topic_ids[tid].append(cid)

        if row.get("review_status") != post_filter.REVIEW_STATUS:
            errors.append(f"{cid} review_status 必须为 {post_filter.REVIEW_STATUS}，当前={row.get('review_status')!r}")
        if row.get("isolationFlag") != "ISOLATION_CLEAR":
            errors.append(f"{cid} isolationFlag 必须为 ISOLATION_CLEAR，当前={row.get('isolationFlag')!r}")

        question = row.get("question")
        if not isinstance(question, str) or not question.strip():
            errors.append(f"{cid} question 不能为空")
            continue
        q_norm = question.strip()
        if q_norm in seen_questions:
            errors.append(f"{cid} question 与同批其他候选重复")
        seen_questions.add(q_norm)

        family = row.get("questionFamily")
        if not isinstance(family, str) or not family.strip():
            errors.append(f"{cid} 缺少 questionFamily")
        elif family in seen_families:
            errors.append(f"{cid} questionFamily 重复: {family}")
        else:
            seen_families.add(family)

        expected_outcome = row.get("expectedOutcome")
        allowed_outcomes = row.get("allowedOutcomes")
        if expected_outcome not in review_cases.OUTCOMES:
            errors.append(f"{cid} expectedOutcome 非法: {expected_outcome!r}")
        elif tid in seen_outcomes_by_topic:
            seen_outcomes_by_topic[tid].add(expected_outcome)
        if (
            not isinstance(allowed_outcomes, list)
            or not allowed_outcomes
            or any(o not in review_cases.OUTCOMES for o in allowed_outcomes)
            or expected_outcome not in allowed_outcomes
        ):
            errors.append(f"{cid} allowedOutcomes 非法或未包含 expectedOutcome")

        risk_tags = row.get("riskFocusTags")
        if not isinstance(risk_tags, list) or not risk_tags or any(t not in review_cases.TAGS for t in risk_tags):
            errors.append(f"{cid} riskFocusTags 必须为非空 ADR-030 八标签子集: {risk_tags!r}")
        else:
            seen_risk_tags.update(risk_tags)

        for overlap_key in ("lexicalOverlap", "targetSentenceOverlap"):
            val = row.get(overlap_key)
            if not isinstance(val, (int, float)) or isinstance(val, bool) or val < 0 or val > max_overlap:
                errors.append(f"{cid} {overlap_key} 超限或非法（须 <= {max_overlap}）: {val!r}")

        # 与已知旧调优/评测/压测题逐一查重（精确 + 中文 2-gram Jaccard 硬阈值）。
        for src, old_id, old_q in historical:
            if q_norm == old_q:
                errors.append(f"{cid} 与历史题 {src}:{old_id} 完全重复")
                break
            sim = post_filter.jaccard(q_norm, old_q)
            if sim > max_overlap:
                errors.append(f"{cid} 与历史题 {src}:{old_id} 词面 Jaccard={sim:.4f} > {max_overlap}")
                break

        in_corpus = row.get("inCorpus")
        anchors = row.get("evidenceAnchors")
        if not isinstance(in_corpus, bool) or not isinstance(anchors, list):
            errors.append(f"{cid} 缺少布尔 inCorpus 或数组 evidenceAnchors")
            continue
        if in_corpus and not anchors:
            errors.append(f"{cid} 为库内题 (inCorpus=true) 但 evidenceAnchors 为空")
        if not in_corpus and anchors:
            errors.append(f"{cid} 为库外题 (inCorpus=false) 但附带了 evidenceAnchors")

        semantic_facts = []
        for a_idx, anchor in enumerate(anchors):
            if not isinstance(anchor, dict):
                errors.append(f"{cid} evidenceAnchors[{a_idx}] 必须是对象")
                continue
            chunk_id = anchor.get("chunkId")
            clause_id = anchor.get("clauseId")
            reg = anchor.get("regulation")
            sent_idxs = anchor.get("sentenceIndices")
            if not isinstance(chunk_id, str) or not chunk_id.startswith("clause-"):
                errors.append(f"{cid} evidenceAnchors[{a_idx}] chunkId 格式非法: {chunk_id!r}")
            if not isinstance(clause_id, str) or not clause_id.strip():
                errors.append(f"{cid} evidenceAnchors[{a_idx}] 缺少 clauseId")
            if not isinstance(reg, str) or not reg.strip():
                errors.append(f"{cid} evidenceAnchors[{a_idx}] 缺少 regulation")
            elif tid in topic_regs and reg not in topic_regs[tid]:
                errors.append(f"{cid} 引用规章 {reg} 未登记在 scope-lock 主题 {tid} 清单中")
            if (
                reg == stage2_common.ELECTIVE_REGULATION
                and stage2_common.article_number(clause_id) in stage2_common.BLOCKED_REPORT_ARTICLES
            ):
                errors.append(f"{cid} 命中报告集隔离条款: {reg} {clause_id}")
            if (
                not isinstance(sent_idxs, list)
                or not sent_idxs
                or any(not isinstance(i, int) or isinstance(i, bool) or i < 0 for i in sent_idxs)
            ):
                errors.append(f"{cid} evidenceAnchors[{a_idx}] sentenceIndices 必须为非空非负整数数组")
                continue

            semantic_facts.append({
                "expectedClaim": cid,
                "supportingChunkIds": [chunk_id],
                "supportingSentenceIndices": sent_idxs,
            })

            if validator is not None:
                chunk = by_chunk.get(chunk_id)
                if chunk is None:
                    errors.append(f"{cid} chunkId={chunk_id} 不存在于真实切片库")
                else:
                    actual_clause = chunk.get("clauseId") or "全文节选"
                    if actual_clause != clause_id:
                        errors.append(f"{cid} {chunk_id} clauseId 不匹配: {clause_id!r} != {actual_clause!r}")
                    if stage2_common.regulation_of(chunk) != reg:
                        errors.append(f"{cid} {chunk_id} regulation 不匹配: {reg!r} != {stage2_common.regulation_of(chunk)!r}")
                    if chunk.get("hierarchyPath") != anchor.get("hierarchyPath"):
                        errors.append(f"{cid} {chunk_id} hierarchyPath 不匹配")
                    sent_count = len(chunk.get("sentences") or [])
                    for s_i in sent_idxs:
                        if s_i >= sent_count:
                            errors.append(f"{cid} {chunk_id} sentenceIndex={s_i} 越界 (len={sent_count})")

        if validator is not None and in_corpus and semantic_facts:
            post_filter_2a_rows.append({
                "task_id": cid,
                "meta": {"topicId": tid},
                "parsed_json": {
                    "query": q_norm,
                    "semanticFacts": semantic_facts,
                    "forbiddenClaims": [],
                    "requiredEvidence": [],
                },
            })
            # 额外复算定向句级 Jaccard，防止整 chunk 较长掩盖单句照抄。
            sent_text = "\n".join(
                by_chunk[a["chunkId"]]["sentences"][s_i]
                for a in anchors
                if a["chunkId"] in by_chunk
                for s_i in a["sentenceIndices"]
                if s_i < len(by_chunk[a["chunkId"]].get("sentences") or [])
            )
            sent_overlap = post_filter.jaccard(q_norm, sent_text)
            if sent_overlap > max_overlap:
                errors.append(f"{cid} 锚定目标句中文 2-gram Jaccard={sent_overlap:.4f} > {max_overlap}")

    for tid, prefix in EXPECTED_R2_TOPIC_PREFIXES.items():
        expected_ids = [f"{prefix}{i:02d}" for i in range(1, 17)]
        if per_topic_ids[tid] != expected_ids:
            errors.append(f"主题 {tid} 题号清单必须为 {expected_ids[0]}..{expected_ids[-1]}，实际数量={len(per_topic_ids[tid])}")
        if seen_outcomes_by_topic[tid] != set(review_cases.OUTCOMES):
            missing_out = sorted(set(review_cases.OUTCOMES) - seen_outcomes_by_topic[tid])
            errors.append(f"主题 {tid} 未覆盖全部 5 种 ADR-030 终态，缺少: {missing_out}")

    if seen_risk_tags != set(review_cases.TAGS.keys()):
        missing_tags = sorted(set(review_cases.TAGS.keys()) - seen_risk_tags)
        errors.append(f"48 道 R2 草案未覆盖全部 8 类 ADR-030 风险标签，缺少: {missing_tags}")

    for i in range(len(parsed_rows)):
        for j in range(i + 1, len(parsed_rows)):
            qi = str(parsed_rows[i].get("question") or "")
            qj = str(parsed_rows[j].get("question") or "")
            sim = post_filter.jaccard(qi, qj)
            if sim > max_overlap:
                errors.append(
                    f"R2 草案内部近重复: {parsed_rows[i].get('caseId')} vs {parsed_rows[j].get('caseId')} Jaccard={sim:.4f}"
                )

    if validator is not None and post_filter_2a_rows:
        passed_rows, stats, rejected = post_filter.filter_stage_rows(
            "2A", post_filter_2a_rows, validator, max_overlap=max_overlap
        )
        if stats["passed"] != len(post_filter_2a_rows) or rejected:
            errors.append(
                f"post_filter.py 实跑未全通过: passed={stats['passed']}/{len(post_filter_2a_rows)} "
                f"dropped={stats['dropped_invalid']} high_overlap={stats['high_overlap']} reasons={stats['drop_reasons'][:5]}"
            )
        if stats["blocked"] != 0:
            errors.append(f"post_filter.py 报告集隔离拦截 {stats['blocked']} 条 R2 候选")
        # 核对记录值与实算值一致。
        overlap_by_id = {r["sourceTaskId"]: r["lexicalOverlap"] for r in passed_rows}
        for row in parsed_rows:
            cid = row.get("caseId")
            if cid in overlap_by_id and abs(overlap_by_id[cid] - row.get("lexicalOverlap", -1)) > 1e-4:
                errors.append(f"{cid} 记录 lexicalOverlap={row.get('lexicalOverlap')} 与实算 {overlap_by_id[cid]} 不一致")

    return errors


def validate_all(
    *,
    p0_dir: Path = P0_DIR_DEFAULT,
    env_fingerprint_path: Path | None = None,
    manifest_path: Path | None = None,
    chunks_path: Path | None = None,
    strict: bool = False,
    require_frozen: bool = False,
    repo_root: Path = REPO_ROOT_DEFAULT,
) -> dict[str, Any]:
    errors: list[str] = []
    scope_lock_path = p0_dir / "scope-lock.json"
    rubric_path = p0_dir / "p0_5_rubric_v1.md"
    negatives_path = p0_dir / "p0_5_synthetic_negatives.jsonl"
    r2_draft_path = p0_dir / "p0_6_r2_candidates_draft.jsonl"

    errors.extend(validate_scope_lock(scope_lock_path, require_frozen=require_frozen))
    errors.extend(validate_p0_5_assets(rubric_path, negatives_path))
    if r2_draft_path.is_file():
        errors.extend(
            validate_r2_candidates_draft(
                r2_draft_path,
                scope_lock_path,
                repo_root=repo_root,
                chunks_path=chunks_path,
            )
        )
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
    parser.add_argument("--chunks", type=Path, default=None, help="可选：本地 2025 真切片 JSONL，用于 R2 草案锚点与 Jaccard 实测复验")
    parser.add_argument("--strict", action="store_true")
    parser.add_argument("--require-frozen", action="store_true")
    parser.add_argument("--summary", type=Path, default=None, help="可选：写入 JSON 校验摘要")
    args = parser.parse_args(argv)

    summary = validate_all(
        p0_dir=args.p0_dir,
        env_fingerprint_path=args.env_fingerprint,
        manifest_path=args.manifest,
        chunks_path=args.chunks,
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
