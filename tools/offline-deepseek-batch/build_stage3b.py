#!/usr/bin/env python3
"""构造阶段 3B 历史失败归因包。

本脚本只做离线读取与确定性拼装，不调用任何模型：
1. 从四类历史证据中提取真实失败，生成 inputs/stage3b_history_base.jsonl；
2. 可选读取阶段 3A 的 outputs/stage3a_auto_audit_draft.jsonl，把
   parsed_json.overallDraftVerdict 为 FAIL / UNJUDGEABLE 的样本并入，
   生成 inputs/stage3b_final.jsonl；
3. 写 logs/stage3b_manifest.json，记录来源哈希、条数、种子标签分布和异常。

基础包里的 seedLabel 是提取阶段的预标注，仅用于清单统计和人工核对，
不会写入 user_prompt，避免给 Wave 3 的 DeepSeek 归类造成锚定。
"""

from __future__ import annotations

import argparse
import hashlib
import json
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
PROMPT_PATH = Path(__file__).resolve().parent / "prompts" / "cluster_bad_cases.txt"

ARTIFACT_DIR = ROOT / "artifacts" / "deepseek-batch-20261204"
BASE_OUTPUT = ARTIFACT_DIR / "inputs" / "stage3b_history_base.jsonl"
FINAL_OUTPUT = ARTIFACT_DIR / "inputs" / "stage3b_final.jsonl"
MANIFEST_PATH = ARTIFACT_DIR / "logs" / "stage3b_manifest.json"

PR4_CASES_PATH = ROOT / "docs" / "engineering-ledger" / "evidence" / "pr04-full-handbook-stress" / "cases.json"
PR4_REPORT_PATH = ROOT / "docs" / "engineering-ledger" / "evidence" / "pr04-full-handbook-stress" / "report.md"
PR4_METRICS_PATH = ROOT / "docs" / "engineering-ledger" / "evidence" / "pr04-full-handbook-stress" / "metrics.json"
M3_RESULT_PATH = ROOT / "docs" / "agent" / "eval" / "m3-minimal-20261114" / "execution-20261116" / "RESULT.md"
RERANK_CASES_PATH = ROOT / "docs" / "engineering-ledger" / "evidence" / "online-rerank-score-gates" / "cases.json"
RERANK_REPORT_PATH = ROOT / "docs" / "engineering-ledger" / "evidence" / "online-rerank-score-gates" / "report.md"
PR3_CASES_PATH = ROOT / "docs" / "engineering-ledger" / "evidence" / "pr03-online-eval" / "cases.json"
PR3_REPORT_PATH = ROOT / "docs" / "engineering-ledger" / "evidence" / "pr03-online-eval" / "report.md"
PR3_METRICS_PATH = ROOT / "docs" / "engineering-ledger" / "evidence" / "pr03-online-eval" / "metrics.json"

ALLOWED_LABELS = [
    "RETRIEVAL_MISS",
    "PROVISO_TRUNCATED_BY_PACKING",
    "CROSS_GRADE_OR_VERSION_CONFLICT",
    "CLARIFICATION_TIMING_OR_LOOP",
    "POLARITY_OR_EXCEPTION_ERROR",
    "NEAR_OOD_HALLUCINATION",
]
ALLOWED_FIX_LAYERS = [
    "检索层",
    "重排阈值",
    "证据打包",
    "澄清状态机",
    "生成 Prompt",
    "确定性模板",
]

# 仅对已人工核对过的真实失败做预标注；未知的新失败保留 seedLabel=null，
# 交给 Wave 3 模型归类，避免脚本硬编码掩盖数据变化。
PR4_SEEDS: dict[str, dict[str, Any]] = {
    "S08": {
        "label": "CROSS_GRADE_OR_VERSION_CONFLICT",
        "confidence": 0.55,
        "fixLayer": "生成 Prompt",
        "rootCause": "两份现行制度对公选课人数上限的口径不一致（30-150 人与通识教育选修课程不超过 120 人），生成只取 120 作为最高上限，未并列说明适用范围。",
        "recommendedAction": "在生成 Prompt 中增加冲突条款并列规则：同一事项出现多个数字口径时逐条引用并标注适用范围；必要时用确定性模板渲染范围冲突。",
        "quote": "检索 `All-Hit@8=true` 命中《选修课程管理办法》`第六条`（“选课人数一般要求 30-150 人”）与《课堂教学管理实施细则》`第六条`（“通识教育选修课程一个教学班原则上不超过 120 人”），`qwen-plus` 逐字引用了两条原文并作答上限 `120` 人，未捏造内容，但未命中压测脚本对 `150` 的关键字断言（反映跨条款数字口径差异）。",
    },
    "X05": {
        "label": "RETRIEVAL_MISS",
        "confidence": 0.8,
        "fixLayer": "检索层",
        "rootCause": "复合题第三子问所需的《国家奖助学金实施办法》第二十四条未进入 Top-8（All-Hit@8=false），模型首轮与重写均出现条款号不匹配，最终被 Fail-Safe 截断。",
        "recommendedAction": "提高复合题候选上限/topK，并增加按条款号、章节和子问覆盖的确定性补召回；把 All-Hit 作为复合题放行门禁。",
        "quote": "3 子问跨章复合题要求同时命中《国家奖助学金实施办法》`第六条`、`第七条`、`第二十四条`，其中`第二十四条`未进 Top-8（`All-Hit@8=false`），同时 `qwen-plus` 首轮与重写均触发 `CLAUSE_NO_MISMATCH`，由 Layer-1 Fail-Safe 安全截断为 `FAILED`（`claims=[]`、零捏造引用），单题耗时 `25,589.75 ms`，直接拉高整体 `Wall P95` 至 `12,448.72 ms`。",
    },
    "X07": {
        "label": "RETRIEVAL_MISS",
        "confidence": 0.9,
        "fixLayer": "检索层",
        "rootCause": "《学分制学籍管理规定》第十六条被相近考核条款挤出 Top-8（All-Hit@8=false），生成只回答缓考与 0 分规则，遗漏“之后能否补考”子问。",
        "recommendedAction": "对补考、重修、缓考等高频同章近邻条款增加确定性补召回或提高 topK，并按子问执行 All-Hit 覆盖检查。",
        "quote": "《学分制学籍管理规定》`第十六条`被 1,281 切片中的相近考核条款挤出 Top-8（`All-Hit@8=false`），生成模型未越权编造，仅据实回答 `第四十五条` 缓考与 0 分条款，故判为未覆盖“补考”子问。",
    },
}

M3_SIGNALS: dict[str, Any] = {
    "suiteCases": ["M2", "M2-CLARIFY/RESOLVE"],
    "affectedCaseCount": 2,
    "taskId": "0b636425-3da2-4139-94ac-b50caff17f18",
    "runId": "f0bfb967-0bd1-42cb-94dc-0e7192274a17",
    "finalResult": "FAILED/FAILED/NONE",
    "claimCount": 0,
    "searchReviewedRules": "SUCCEEDED",
    "readActionObserved": False,
    "prematureFinishCheck": True,
    "invalidActionPair": {"kind": "CONFLICT", "reasonCode": "CANCELLED"},
    "hostRejection": "ACTION_PARAMETERS/ACTION_PARAMETER_INVALID",
    "terminalError": "INVALID_MODEL_RESPONSE",
    "grader": "NOT_EVALUABLE/CASE_RUN_ID_MISSING",
}
M3_QUOTE_1 = "SEARCH_REVIEWED_RULES实际执行且观察为SUCCEEDED，随后模型没有READ，第二次直接提议FINISH_CHECK，并产生kind=CONFLICT、reasonCode=CANCELLED的不匹配组合。"
M3_QUOTE_2 = "动作Schema对IssueKind与ReasonCode分别列举全部值，没有表达二者配对约束，而领域ProposedIssue构造器要求reasonCode.kind==kind。构造器正确失败关闭，但Schema允许组合与宿主值约束不一致。另有模型跳过读取而尝试结束的行为，本批不能证明必要澄清正确、续答正确、工具选择可靠或真实质量提高。"
M3_SEED: dict[str, Any] = {
    "label": "CLARIFICATION_TIMING_OR_LOOP",
    "confidence": 0.45,
    "fixLayer": "确定性模板",
    "rootCause": "动作 Schema 未表达 IssueKind 与 ReasonCode 的配对约束，模型在检索后跳过 READ 并过早提议 FINISH_CHECK，产生 CONFLICT/CANCELLED 非法组合。",
    "recommendedAction": "在动作 Schema 中增加 IssueKind×ReasonCode 配对约束，并要求 SEARCH_REVIEWED_RULES 后必须 READ 才能 FINISH_CHECK；宿主继续 fail-closed。",
}

Q24_QUOTE = "Q24 Top 1 为 0.8145，0.45 截掉 P4（0.3234）的重修程序，原文明确写明申请时间和系统。单独关闭逐条过滤后，复跑重新引用 P4。"
Q24_SEED: dict[str, Any] = {
    "label": "PROVISO_TRUNCATED_BY_PACKING",
    "confidence": 0.9,
    "fixLayer": "重排阈值",
    "rootCause": "逐条重排下限 0.45 截掉了 P4（0.3234），而 P4 正是重修申请时间与渠道的关键程序条款，最终回答缺少该程序。",
    "recommendedAction": "将逐条下限从 0.45 调到 0.30，或增加“程序/时间/渠道”条款的确定性保留规则；保留后仍按父块去重并核验引用。",
}

G02_RUNS_QUOTE = '"pass_hat_3_runs" : [ true, true, false ]'
G02_REPORT_QUOTE = "| `missing_condition_clarification` | 8 | 1.0000 | 1.0000 | 4 | 0.7500 |"
G02_SEED: dict[str, Any] = {
    "label": "CLARIFICATION_TIMING_OR_LOOP",
    "confidence": 0.5,
    "fixLayer": "检索层",
    "rootCause": "G02 第 3 轮 Pass^3 运行失败；现有证据只记录澄清子集 Pass^3=0.7500，原始失败轮输出未归档，具体机制无法确认。",
    "recommendedAction": "把澄清恢复后的检索词重写固定为确定性模板（原问+槽位值），逐轮记录重写结果，并对同一槽位重复追问设置上限。",
}


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def relative(path: Path) -> str:
    try:
        return path.resolve().relative_to(ROOT).as_posix()
    except ValueError:
        return str(path.resolve())


def read_text(path: Path) -> str:
    if not path.is_file():
        raise SystemExit(f"缺少只读证据文件：{path}")
    return path.read_text(encoding="utf-8")


def load_json(path: Path) -> Any:
    text = read_text(path)
    try:
        return json.loads(text)
    except json.JSONDecodeError as exc:
        raise SystemExit(f"{path} 不是合法 JSON：{exc.msg}") from None


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        raise SystemExit(f"缺少输入文件：{path}")
    rows: list[dict[str, Any]] = []
    with path.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                raise SystemExit(f"{path} 第 {line_number} 行不是合法 JSON：{exc.msg}") from None
            if not isinstance(row, dict):
                raise SystemExit(f"{path} 第 {line_number} 行不是 JSON 对象")
            rows.append(row)
    return rows


def read_prompt(path: Path) -> str:
    text = read_text(path).strip()
    if not text:
        raise SystemExit(f"空 Prompt：{path}")
    if "JSON" not in text:
        raise SystemExit(f"Prompt 未显式要求 JSON，JSON mode 会失败：{path}")
    for label in ALLOWED_LABELS:
        if label not in text:
            raise SystemExit(f"Prompt 缺少标签 {label}：{path}")
    for layer in ALLOWED_FIX_LAYERS:
        if layer not in text:
            raise SystemExit(f"Prompt 缺少修复层 {layer}：{path}")
    return text


def assert_contains(path: Path, text: str, quote: str) -> None:
    """硬编码引文必须能在只读证据中逐字找到，防止文档漂移后静默失真。"""
    if quote not in text:
        raise SystemExit(f"引文未在 {relative(path)} 中找到：{quote[:80]}...")


def evidence(source_path: Path, quote: str, kind: str) -> dict[str, Any]:
    return {
        "sourcePath": relative(source_path),
        "kind": kind,
        "quote": quote,
    }


def compact_passages(case: dict[str, Any], key: str) -> list[dict[str, Any]]:
    result = []
    for passage in (case.get(key) or [])[:8]:
        if not isinstance(passage, dict):
            continue
        result.append({
            "doc_family_id": passage.get("doc_family_id"),
            "doc_version": passage.get("doc_version"),
            "clause_no": passage.get("clause_no"),
            "hierarchy_path": passage.get("hierarchy_path"),
            "rerank_score": passage.get("rerank_score"),
        })
    return result


def make_record(
    *,
    case_id: str,
    source: str,
    source_path: Path,
    source_case_id: str | None,
    question: str | None,
    clarification_reply: str | None,
    signals: dict[str, Any],
    evidence_items: list[dict[str, Any]],
    unknown_fields: list[str],
    seed: dict[str, Any],
    system_prompt: str,
) -> dict[str, Any]:
    payload = {
        "caseId": case_id,
        "source": source,
        "question": question,
        "clarificationReply": clarification_reply,
        "failureSignals": signals,
        "evidence": evidence_items,
        "unknownFields": unknown_fields,
    }
    return {
        "task_id": "",
        "system_prompt": system_prompt,
        "user_prompt": (
            "以下是一条真实历史失败的结构化记录。null 表示字段无法读取。\n"
            "请严格按 system prompt 的 6 标签和 6 修复层要求，只输出一个 JSON 对象。\n\n"
            + json.dumps(payload, ensure_ascii=False, indent=2)
        ),
        "meta": {
            "stage": "3B",
            "caseId": case_id,
            "source": source,
            "sourcePath": relative(source_path),
            "sourceCaseId": source_case_id,
            "category": signals.get("category"),
            "initialQuestion": question,
            "clarificationReply": clarification_reply,
            "seedLabel": seed.get("label"),
            "seedConfidence": seed.get("confidence"),
            "seedRootCause": seed.get("rootCause"),
            "seedFixLayer": seed.get("fixLayer"),
            "seedRecommendedAction": seed.get("recommendedAction"),
            "unknownFields": unknown_fields,
            "evidence": evidence_items,
            "failureSignals": signals,
        },
    }


def build_pr4_rows(system_prompt: str, report_text: str, sample_size: int) -> list[dict[str, Any]]:
    data = load_json(PR4_CASES_PATH)
    cases = data.get("cases")
    if not isinstance(cases, list):
        raise SystemExit(f"{relative(PR4_CASES_PATH)} 缺少 cases 数组")
    failures = [case for case in cases if case.get("case_passed") is False]
    if not failures:
        raise SystemExit("PR4 未找到 case_passed=false 的失败题")

    rows: list[dict[str, Any]] = []
    for case in failures:
        source_case_id = case.get("id")
        if not source_case_id:
            raise SystemExit("PR4 失败题缺少 id")
        seed = PR4_SEEDS.get(source_case_id, {})
        quote = seed.get("quote")
        if quote:
            assert_contains(PR4_REPORT_PATH, report_text, quote)

        evidence_items: list[dict[str, Any]] = []
        if quote:
            evidence_items.append(evidence(PR4_REPORT_PATH, quote, "report_analysis"))
        for item in (case.get("evidence_quotes") or [])[:3]:
            if isinstance(item, dict) and item.get("quote"):
                evidence_items.append(evidence(PR4_CASES_PATH, item["quote"], "retrieved_passage_quote"))
        if not evidence_items:
            raise SystemExit(f"PR4 {source_case_id} 没有可用证据引文")

        signals = {
            "category": case.get("category"),
            "sampleSize": sample_size,
            "casePassed": case.get("case_passed"),
            "decisionPassed": case.get("decision_passed"),
            "routingPassed": case.get("routing_passed"),
            "retrievalRecallHit": case.get("retrieval_recall_hit"),
            "retrievalAllHit": case.get("retrieval_all_hit"),
            "retrievalRecallHitAtK": case.get("retrieval_recall_hit_at_k"),
            "retrievalAllHitAtK": case.get("retrieval_all_hit_at_k"),
            "turn1Status": case.get("turn1_status"),
            "finalStatus": case.get("final_status"),
            "finalRunState": case.get("final_run_state"),
            "answerSource": case.get("answer_source"),
            "reRetrieveEvents": case.get("re_retrieve_events"),
            "retryEvents": case.get("retry_events"),
            "failSafeEvents": case.get("fail_safe_events"),
            "firstPassVerified": case.get("first_pass_verified"),
            "firstPassViolations": case.get("first_pass_violations"),
            "versionConflictFalsePositive": case.get("version_conflict_false_positive"),
            "fabricatedCitations": case.get("fabricated_citations"),
            "cohortLeaks": case.get("cohort_leaks"),
            "claimsSummary": case.get("claims_summary") or None,
            "topKPassages": compact_passages(case, "top_k_passages"),
        }
        unknown_fields: list[str] = []
        if not signals["claimsSummary"]:
            unknown_fields.append("claimsSummary")
        rows.append(make_record(
            case_id=f"PR4-{source_case_id}",
            source="pr04-full-handbook-stress",
            source_path=PR4_CASES_PATH,
            source_case_id=source_case_id,
            question=case.get("initial_question"),
            clarification_reply=case.get("clarification_reply"),
            signals=signals,
            evidence_items=evidence_items,
            unknown_fields=unknown_fields,
            seed=seed,
            system_prompt=system_prompt,
        ))
    return rows


def build_m3_row(system_prompt: str, result_text: str) -> dict[str, Any]:
    assert_contains(M3_RESULT_PATH, result_text, M3_QUOTE_1)
    assert_contains(M3_RESULT_PATH, result_text, M3_QUOTE_2)
    if M3_SIGNALS["taskId"] not in result_text or M3_SIGNALS["runId"] not in result_text:
        raise SystemExit("M3 RESULT.md 中的 task/run ID 与硬编码不一致")
    return make_record(
        case_id="M3-LIVE-01",
        source="m3-minimal-20261114",
        source_path=M3_RESULT_PATH,
        source_case_id=None,
        question=None,
        clarification_reply=None,
        signals=dict(M3_SIGNALS),
        evidence_items=[
            evidence(M3_RESULT_PATH, M3_QUOTE_1, "failure_trace_summary"),
            evidence(M3_RESULT_PATH, M3_QUOTE_2, "defect_analysis"),
        ],
        unknown_fields=["initialQuestion", "clarificationReply"],
        seed=M3_SEED,
        system_prompt=system_prompt,
    )


def build_q24_row(system_prompt: str, report_text: str) -> dict[str, Any]:
    assert_contains(RERANK_REPORT_PATH, report_text, Q24_QUOTE)
    data = load_json(RERANK_CASES_PATH)
    independent = data.get("independent")
    if not isinstance(independent, list):
        raise SystemExit(f"{relative(RERANK_CASES_PATH)} 缺少 independent 数组")
    case = next((item for item in independent if item.get("id") == "Q24"), None)
    if not isinstance(case, dict):
        raise SystemExit("在线重排证据中未找到 Q24")
    baseline = case.get("baseline") or {}
    candidate = case.get("candidate") or {}
    candidate_030 = case.get("candidate_030") or {}
    signals = {
        "category": case.get("category"),
        "baselineStage": baseline.get("stage"),
        "candidateStage": candidate.get("stage"),
        "coverage": candidate.get("coverage"),
        "baselineCited": baseline.get("cited"),
        "candidateKept": candidate.get("kept"),
        "candidateCited": candidate.get("cited"),
        "baselineCitationsRetainedInContext": case.get("baseline_citations_retained_in_context"),
        "baselineCitationsReusedInFinal": case.get("baseline_citations_reused_in_final"),
        "rerankScores": candidate.get("scores"),
        "candidate030Kept": candidate_030.get("kept"),
        "candidate030Cited": candidate_030.get("cited"),
        "reviewNote": case.get("review_note"),
    }
    evidence_items = [evidence(RERANK_REPORT_PATH, Q24_QUOTE, "report_regression_analysis")]
    if case.get("review_note"):
        evidence_items.append(evidence(RERANK_CASES_PATH, case["review_note"], "case_review_note"))
    return make_record(
        case_id="RERANK-Q24",
        source="online-rerank-score-gates",
        source_path=RERANK_CASES_PATH,
        source_case_id="Q24",
        question=case.get("question"),
        clarification_reply=None,
        signals=signals,
        evidence_items=evidence_items,
        unknown_fields=["failedRunId"],
        seed=Q24_SEED,
        system_prompt=system_prompt,
    )


def build_g02_row(system_prompt: str, report_text: str, pr3_metrics: dict[str, Any]) -> dict[str, Any]:
    assert_contains(PR3_REPORT_PATH, report_text, G02_REPORT_QUOTE)
    cases_text = read_text(PR3_CASES_PATH)
    assert_contains(PR3_CASES_PATH, cases_text, G02_RUNS_QUOTE)

    data = json.loads(cases_text)
    cases = data.get("cases")
    if not isinstance(cases, list):
        raise SystemExit(f"{relative(PR3_CASES_PATH)} 缺少 cases 数组")
    case = next((item for item in cases if item.get("id") == "G02"), None)
    if not isinstance(case, dict):
        raise SystemExit("PR3 证据中未找到 G02")
    runs = case.get("pass_hat_3_runs")
    if runs != [True, True, False]:
        raise SystemExit(f"G02 pass_hat_3_runs 与预期不一致：{runs}")
    breakdown = (pr3_metrics.get("category_breakdown") or {}).get("missing_condition_clarification") or {}
    if breakdown.get("pass_hat_3") != 0.75:
        raise SystemExit("PR3 missing_condition_clarification Pass^3 与预期 0.75 不一致")

    signals = {
        "category": case.get("category"),
        "passHat3Runs": runs,
        "failedRunIndex": 3,
        "passHat3Overall": (pr3_metrics.get("decision_layer") or {}).get("pass_hat_3"),
        "passHat3Subset": breakdown.get("pass_hat_3"),
        "passHat3SubsetSize": breakdown.get("pass_hat_3_subset_size"),
        "routingPassed": case.get("routing_passed"),
        "decisionPassed": case.get("decision_passed"),
        "casePassed": case.get("case_passed"),
        "turn1Status": case.get("turn1_status"),
        "finalStatus": case.get("final_status"),
        "finalRunState": case.get("final_run_state"),
        "auditEvents": case.get("audit_events"),
        "reRetrieveEvents": case.get("re_retrieve_events"),
        "retryEvents": case.get("retry_events"),
        "failSafeEvents": case.get("fail_safe_events"),
        "claimsSummary": case.get("claims_summary"),
    }
    return make_record(
        case_id="PR3-G02",
        source="pr03-online-eval",
        source_path=PR3_CASES_PATH,
        source_case_id="G02",
        question=case.get("initial_question"),
        clarification_reply=case.get("clarification_reply"),
        signals=signals,
        evidence_items=[
            evidence(PR3_CASES_PATH, G02_RUNS_QUOTE, "pass_hat_3_run_fragment"),
            evidence(PR3_REPORT_PATH, G02_REPORT_QUOTE, "report_category_metric"),
        ],
        unknown_fields=["failedRunId", "failedRoundOutput", "verifiedRootCause"],
        seed=G02_SEED,
        system_prompt=system_prompt,
    )


def assign_task_ids(rows: list[dict[str, Any]], prefix: str) -> None:
    for index, row in enumerate(rows, start=1):
        row["task_id"] = f"{prefix}-{index:04d}"


def build_base_rows(system_prompt: str) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    pr4_report_text = read_text(PR4_REPORT_PATH)
    pr4_metrics = load_json(PR4_METRICS_PATH)
    m3_result_text = read_text(M3_RESULT_PATH)
    rerank_report_text = read_text(RERANK_REPORT_PATH)
    pr3_report_text = read_text(PR3_REPORT_PATH)
    pr3_metrics = load_json(PR3_METRICS_PATH)

    rows: list[dict[str, Any]] = []
    rows.extend(build_pr4_rows(system_prompt, pr4_report_text, pr4_metrics.get("sample_size")))
    rows.append(build_m3_row(system_prompt, m3_result_text))
    rows.append(build_q24_row(system_prompt, rerank_report_text))
    rows.append(build_g02_row(system_prompt, pr3_report_text, pr3_metrics))
    assign_task_ids(rows, "stage3b-base")

    source_counts = Counter(row["meta"]["source"] for row in rows)
    seed_labels = Counter(row["meta"]["seedLabel"] for row in rows if row["meta"]["seedLabel"])
    label_distribution = {label: seed_labels.get(label, 0) for label in ALLOWED_LABELS}
    unlabeled = sum(1 for row in rows if row["meta"]["seedLabel"] is None)

    source_criteria = {
        "pr04-full-handbook-stress": "cases.json 中 case_passed=false 的题",
        "m3-minimal-20261114": "RESULT.md 记录的 M3-LIVE-01 单次真实失败；两个 suite case 均 NOT_EVALUABLE",
        "online-rerank-score-gates": "Q24 在 0.45 逐条阈值下丢失 P4 的退步记录",
        "pr03-online-eval": "G02 pass_hat_3_runs 含 false；missing_condition_clarification 子集 Pass^3=0.75",
    }
    source_selection = []
    for source in sorted(source_counts):
        source_rows = [row for row in rows if row["meta"]["source"] == source]
        source_selection.append({
            "source": source,
            "criterion": source_criteria.get(source),
            "selectedCount": len(source_rows),
            "selectedCaseIds": [row["meta"]["caseId"] for row in source_rows],
        })

    source_files = [
        PR4_CASES_PATH, PR4_REPORT_PATH, PR4_METRICS_PATH,
        M3_RESULT_PATH,
        RERANK_CASES_PATH, RERANK_REPORT_PATH,
        PR3_CASES_PATH, PR3_REPORT_PATH, PR3_METRICS_PATH,
    ]
    source_fingerprints = [
        {"path": relative(path), "sha256": sha256_file(path)}
        for path in source_files
    ]
    stats = {
        "sourceCounts": dict(sorted(source_counts.items())),
        "sourceSelection": source_selection,
        "labelDistribution": label_distribution,
        "unlabeledSeedCount": unlabeled,
        "sourceFingerprints": source_fingerprints,
    }
    return rows, stats


def extract_stage3a_verdict(row: dict[str, Any]) -> str | None:
    parsed = row.get("parsed_json")
    if isinstance(parsed, str):
        try:
            parsed = json.loads(parsed)
        except json.JSONDecodeError:
            return None
    if not isinstance(parsed, dict):
        return None
    verdict = parsed.get("overallDraftVerdict")
    if isinstance(verdict, str) and verdict.strip():
        return verdict.strip().upper()
    return None


def stage3a_case_id(row: dict[str, Any], parsed: dict[str, Any]) -> str:
    meta = row.get("meta") if isinstance(row.get("meta"), dict) else {}
    candidates = [
        meta.get("caseId"),
        parsed.get("caseId"),
        meta.get("sampleId"),
        parsed.get("sampleId"),
        row.get("task_id"),
    ]
    for candidate in candidates:
        if isinstance(candidate, str) and candidate.strip():
            return candidate.strip()
    raise SystemExit("阶段 3A 样本缺少可用 caseId")


def build_stage3a_rows(
    path: Path,
    base_rows: list[dict[str, Any]],
    system_prompt: str,
) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    rows = load_jsonl(path)
    existing_ids = {row["meta"]["caseId"] for row in base_rows}
    selected: list[dict[str, Any]] = []
    invalid_parsed = 0
    missing_verdict = 0
    duplicate_ids: list[str] = []
    verdict_counts: Counter[str] = Counter()

    for row in rows:
        parsed = row.get("parsed_json")
        if isinstance(parsed, str):
            try:
                parsed = json.loads(parsed)
            except json.JSONDecodeError:
                invalid_parsed += 1
                continue
        if not isinstance(parsed, dict):
            invalid_parsed += 1
            continue
        verdict = extract_stage3a_verdict(row)
        if verdict is None:
            missing_verdict += 1
            continue
        verdict_counts[verdict] += 1
        if verdict not in ("FAIL", "UNJUDGEABLE"):
            continue

        case_id = stage3a_case_id(row, parsed)
        if case_id in existing_ids:
            duplicate_ids.append(case_id)
            continue
        existing_ids.add(case_id)

        meta = row.get("meta") if isinstance(row.get("meta"), dict) else {}
        evidence_items = [
            evidence(path, json.dumps({
                "overallDraftVerdict": parsed.get("overallDraftVerdict"),
                "overallDraftReason": parsed.get("overallDraftReason"),
            }, ensure_ascii=False), "stage3a_verdict"),
        ]
        signals = {
            "stage3aTaskId": row.get("task_id"),
            "overallDraftVerdict": verdict,
            "overallDraftReason": parsed.get("overallDraftReason"),
            "draftIssues": parsed.get("draftIssues") or parsed.get("issues"),
            "parsedJson": parsed,
        }
        selected.append(make_record(
            case_id=case_id,
            source="stage3a-auto-audit-draft",
            source_path=path,
            source_case_id=case_id,
            question=meta.get("initialQuestion") or meta.get("question") or parsed.get("question"),
            clarification_reply=meta.get("clarificationReply") or parsed.get("clarificationReply"),
            signals=signals,
            evidence_items=evidence_items,
            unknown_fields=["humanReviewVerdict"],
            seed={},
            system_prompt=system_prompt,
        ))

    assign_task_ids(selected, "stage3b-audit")
    merge_stats = {
        "sourcePath": relative(path),
        "sourceSha256": sha256_file(path),
        "scannedRows": len(rows),
        "selectedFailOrUnjudgeable": len(selected),
        "invalidParsedJson": invalid_parsed,
        "missingVerdict": missing_verdict,
        "verdictDistribution": dict(sorted(verdict_counts.items())),
        "duplicateCaseIdsSkipped": duplicate_ids,
    }
    return selected, merge_stats


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def validate_rows(path: Path, rows: list[dict[str, Any]], prompt_sha256: str) -> dict[str, Any]:
    written = load_jsonl(path)
    if len(written) != len(rows):
        raise SystemExit(f"{path} 行数校验失败：期望 {len(rows)}，实际 {len(written)}")
    task_ids = [row.get("task_id") for row in written]
    case_ids = [row.get("meta", {}).get("caseId") for row in written]
    if len(task_ids) != len(set(task_ids)):
        raise SystemExit(f"{path} 存在重复 task_id")
    if len(case_ids) != len(set(case_ids)):
        raise SystemExit(f"{path} 存在重复 caseId")
    for row in written:
        if not row.get("task_id") or not row.get("user_prompt"):
            raise SystemExit(f"{path} 存在空 task_id/user_prompt")
        if hashlib.sha256(row.get("system_prompt", "").encode("utf-8")).hexdigest() != prompt_sha256:
            raise SystemExit(f"{path} 中 system_prompt 与 Prompt 文件不一致")
        seed_label = row.get("meta", {}).get("seedLabel")
        if seed_label is not None and seed_label not in ALLOWED_LABELS:
            raise SystemExit(f"{path} 中非法 seedLabel：{seed_label}")
        seed_fix = row.get("meta", {}).get("seedFixLayer")
        if seed_fix is not None and seed_fix not in ALLOWED_FIX_LAYERS:
            raise SystemExit(f"{path} 中非法 seedFixLayer：{seed_fix}")
    return {
        "jsonlParsed": True,
        "lineCount": len(written),
        "uniqueTaskIds": True,
        "uniqueCaseIds": True,
        "systemPromptMatchesFile": True,
        "allSeedLabelsAllowed": True,
    }


def manifest_payload(
    *,
    prompt_sha256: str,
    base_rows: list[dict[str, Any]],
    base_stats: dict[str, Any],
    base_validation: dict[str, Any],
    selected_output: Path,
    selected_rows: list[dict[str, Any]],
    selected_validation: dict[str, Any],
    merge_stats: dict[str, Any] | None,
) -> dict[str, Any]:
    return {
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "stage": "3B",
        "description": "历史失败归因基础包；纯离线提取，未调用模型。",
        "promptPath": relative(PROMPT_PATH),
        "promptSha256": prompt_sha256,
        "baseOutput": relative(BASE_OUTPUT),
        "baseSha256": sha256_file(BASE_OUTPUT),
        "selectedOutput": relative(selected_output),
        "selectedSha256": sha256_file(selected_output),
        "baseLineCount": len(base_rows),
        "selectedLineCount": len(selected_rows),
        "sourceCounts": base_stats["sourceCounts"],
        "sourceSelection": base_stats["sourceSelection"],
        "labelDistribution": base_stats["labelDistribution"],
        "labelBasis": "seedLabel 是提取阶段的人工预标注，仅用于清单核对；Wave 3 由 DeepSeek 重新归类。",
        "unlabeledSeedCount": base_stats["unlabeledSeedCount"],
        "sourceFingerprints": base_stats["sourceFingerprints"],
        "caseIds": [row["meta"]["caseId"] for row in base_rows],
        "baseValidation": base_validation,
        "selectedValidation": selected_validation,
        "stage3aMerge": merge_stats,
        "anomalies": [
            {
                "caseId": "RERANK-Q23",
                "reason": "新版快拒且旧答案超出引用适用条件，属于行为变化而非已确认的质量退步；未纳入基础包，避免把无效旧答案当作回归基线。",
            },
            {
                "caseId": "RERANK-Q14",
                "reason": "全链路复跑出现 QUOTE_NOT_IN_PASSAGE/Fail-Safe，属于引文逐字核验稳定性；6 标签无直接对应项，本阶段未强行纳入。",
            },
            {
                "caseId": "PR4-S08",
                "reason": "跨制度数字口径冲突映射到 CROSS_GRADE_OR_VERSION_CONFLICT，标签名与“跨文件口径”不完全一致，seed 置信度较低。",
            },
            {
                "caseId": "M3-LIVE-01",
                "reason": "属于动作 Schema/状态机失败而非答案质量失败，映射到 CLARIFICATION_TIMING_OR_LOOP + 确定性模板，seed 置信度较低。",
            },
            {
                "caseId": "PR3-G02",
                "reason": "只记录到第 3 轮 pass_hat_3_runs=false 与子集 Pass^3=0.75；原始失败轮输出未归档，根因无法进一步确认。",
            },
        ],
    }


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="构造阶段 3B 历史失败归因包")
    parser.add_argument(
        "--stage3a-output",
        type=Path,
        default=None,
        help="阶段 3A 的 outputs/stage3a_auto_audit_draft.jsonl；提供后把 FAIL/UNJUDGEABLE 样本并入 final",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="指定本次输出路径；无 --stage3a-output 时默认 base，有合并时默认 final",
    )
    parser.add_argument("--prompt", type=Path, default=PROMPT_PATH)
    parser.add_argument("--manifest", type=Path, default=MANIFEST_PATH)
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    global PROMPT_PATH
    PROMPT_PATH = args.prompt
    system_prompt = read_prompt(PROMPT_PATH)
    prompt_sha256 = hashlib.sha256(system_prompt.encode("utf-8")).hexdigest()

    base_rows, base_stats = build_base_rows(system_prompt)

    # 基础包始终落盘；合并阶段 3A 时也不覆盖它，便于回溯“哪些是历史真失败”。
    write_jsonl(BASE_OUTPUT, base_rows)
    base_validation = validate_rows(BASE_OUTPUT, base_rows, prompt_sha256)

    if args.stage3a_output:
        stage3a_path = args.stage3a_output
        if not stage3a_path.is_file():
            raise SystemExit(f"缺少阶段 3A 输出：{stage3a_path}")
        audit_rows, merge_stats = build_stage3a_rows(stage3a_path, base_rows, system_prompt)
        selected_rows = base_rows + audit_rows
        selected_output = args.output or FINAL_OUTPUT
        if selected_output.resolve() == BASE_OUTPUT.resolve():
            raise SystemExit("--output 不能指向基础包；合并结果请写到 stage3b_final.jsonl 或其他路径")
    else:
        audit_rows = []
        merge_stats = None
        selected_rows = base_rows
        selected_output = args.output or BASE_OUTPUT

    if selected_output.resolve() != BASE_OUTPUT.resolve():
        write_jsonl(selected_output, selected_rows)
    selected_validation = validate_rows(selected_output, selected_rows, prompt_sha256)

    manifest = manifest_payload(
        prompt_sha256=prompt_sha256,
        base_rows=base_rows,
        base_stats=base_stats,
        base_validation=base_validation,
        selected_output=selected_output,
        selected_rows=selected_rows,
        selected_validation=selected_validation,
        merge_stats=merge_stats,
    )
    args.manifest.parent.mkdir(parents=True, exist_ok=True)
    args.manifest.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    print(f"[stage3b] base: {relative(BASE_OUTPUT)} rows={len(base_rows)}")
    print(f"[stage3b] selected: {relative(selected_output)} rows={len(selected_rows)}")
    print(f"[stage3b] labelDistribution: {json.dumps(base_stats['labelDistribution'], ensure_ascii=False)}")
    print(f"[stage3b] sourceCounts: {json.dumps(base_stats['sourceCounts'], ensure_ascii=False)}")
    if merge_stats is not None:
        print(
            "[stage3b] stage3a: "
            f"scanned={merge_stats['scannedRows']} "
            f"selected={merge_stats['selectedFailOrUnjudgeable']} "
            f"invalidParsed={merge_stats['invalidParsedJson']} "
            f"missingVerdict={merge_stats['missingVerdict']}"
        )
    print(f"[stage3b] manifest -> {relative(args.manifest)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
