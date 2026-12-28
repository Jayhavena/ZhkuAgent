"""审阅锁定后的逐题解盲与 ADR-030 对照统计。"""

from collections import Counter

from eval_stats import cohen_kappa


# ADR-030 §5：裁判弃权超过 20% 触发超限告警，防止裁判只挑简单题投票制造虚高 κ。
ABSTENTION_ALERT_THRESHOLD = 0.20


def matrix(samples):
    counts = Counter((human, judge) for human, judge, _ in samples)
    tp, fn, fp, tn = [counts[pair] for pair in (
        ("PASS", "PASS"), ("PASS", "FAIL"), ("FAIL", "PASS"), ("FAIL", "FAIL"))]
    binary = tp + fn + fp + tn
    total = len(samples)
    # 裁判弃权统计裁判侧未给出有效二元裁决（PASS/FAIL）的样本，与人工 UNJUDGEABLE 区分。
    judge_abstained = sum(judge not in {"PASS", "FAIL"} for _, judge, _ in samples)
    abstention_rate = judge_abstained / total if total else None
    abstention_alert = abstention_rate is not None and abstention_rate > ABSTENTION_ALERT_THRESHOLD
    high = [(judge, risk) for human, judge, risk in samples if human == "FAIL" and risk]
    passes = sum(human == "PASS" for human, _, _ in samples)
    available = any(judge is not None for _, judge, _ in samples)
    binary_pairs = [(h, j) for h, j, _ in samples if h in {"PASS", "FAIL"} and j in {"PASS", "FAIL"}]
    kappa_info = cohen_kappa([j for _, j in binary_pairs], [h for h, _ in binary_pairs], labels=("PASS", "FAIL"))
    # 保留历史 JSON 键名 TNR（实际口径为高危 FAIL 检出率 High-Risk Fail Recall），避免破坏既有消费方。
    return {"TP": tp, "FN": fn, "FP": fp, "TN": tn, "binary": binary,
            "excluded": total - binary, "humanPass": passes, "humanHighRiskFail": len(high),
            "judgeAbstained": judge_abstained,
            "abstentionRate": abstention_rate,
            "abstentionAlertThreshold": ABSTENTION_ALERT_THRESHOLD,
            "abstentionAlert": abstention_alert,
            "TPR": tp / passes if available and passes else None,
            "TNR": sum(judge == "FAIL" for judge, _ in high) / len(high) if available and high else None,
            "kappa": kappa_info["kappa"]}


def comparison(items, decisions):
    data = {"A": [], "B": [], "Jury": []}
    for item in items:
        if item["kind"] not in {"3a", "3c"}:
            continue
        decision = decisions[item["id"]]
        human = decision["ratings"] if item["kind"] == "3c" else {"answer": decision["rating"]}
        for option, verdict in human.items():
            result = item.get("jury", {}).get(option, {})
            votes = result.get("votes", {})
            # 陪审团弃权必须计入覆盖缺口；只在双裁判都成功且一致时有二元输出。
            a, b = [votes.get(channel, {}).get("verdict") for channel in "AB"]
            jury = a if a == b and result.get("routing") == "SILVER_CONSENSUS" else None
            risk = bool(decision["tags"].get(option))
            for source, prediction in zip(data, (a, b, jury)):
                data[source].append((verdict, prediction, risk))
    return {name: matrix(samples) for name, samples in data.items()}


def build_report(queue, items, decisions, digest, mode):
    report = {"queue": queue, "sha256": digest, "reviewer": "SINGLE_REVIEWER",
              "goldCount": 0, "badge": "未达转正门槛 · 保持 DRAFT_AUDIT_ONLY",
              "triageMode": mode, "rows": []}
    stats = {f"V{i}": Counter({name: 0 for name in ("PASS", "FAIL", "UNJUDGEABLE", "wins", "losses")})
             for i in range(3)}
    for item in items:
        decision = decisions[item["id"]]
        row = {"caseId": item["caseId"], "kind": item["kind"], "decision": decision,
               "jury": item.get("jury", {})}
        if item["kind"] == "3c":
            row["mapping"] = {label: name.upper() for label, name in item["mapping"].items()}
            row["winner"] = row["mapping"].get(decision["best"])
            for option, verdict in decision["ratings"].items():
                tally = stats[row["mapping"][option]]
                tally[verdict] += 1
                if row["winner"]:
                    tally["wins" if option == decision["best"] else "losses"] += 1
        report["rows"].append(row)
    if queue == "3c":
        report["versions"] = stats
    if queue in {"3a", "priority"}:
        report["calibration"] = comparison(items, decisions)
    return report


def rate(numerator, denominator):
    return (numerator / denominator) if denominator else None


def build_generic_report(items, decisions, gold_by_id, digest, source_path):
    counts = Counter(decisions[item["id"]]["rating"] for item in items)
    p, f, u = counts["PASS"], counts["FAIL"], counts["UNJUDGEABLE"]
    d_all = p + f + u
    d_judged = p + f
    report = {
        "queue": "generic",
        "sha256": digest,
        "source": str(source_path),
        "reviewer": "SELF_REVIEWED_SINGLE_REVIEWER",
        "goldCount": 0,
        "badge": "单文件试标复盘 · 非独立双人金标",
        "triageMode": "GENERIC_SINGLE_FILE",
        "dualDenominators": {
            "PASS": p,
            "FAIL": f,
            "UNJUDGEABLE": u,
            "D_all": d_all,
            "D_judged": d_judged,
            "pass_all": rate(p, d_all),
            "pass_judged": rate(p, d_judged),
            "unjudgeable_rate": rate(u, d_all),
        },
        "rows": [],
    }
    decision_matched = 0
    decision_total = 0
    label_exact_matched = 0
    label_total = 0
    label_tp = 0
    label_fp = 0
    label_fn = 0

    for item in items:
        decision = decisions[item["id"]]
        selected_labels = sorted(set((decision.get("tags") or {}).get("answer") or []))
        gold = gold_by_id.get(item["id"]) or {}
        row = {
            "caseId": item["caseId"],
            "kind": "generic",
            "question": item.get("question", ""),
            "decision": decision,
            "selectedLabels": selected_labels,
        }
        has_gold = False
        if gold.get("expectedDecision") is not None:
            has_gold = True
            expected_decision = gold["expectedDecision"]
            decision_total += 1
            matched = decision["rating"] == expected_decision
            if matched:
                decision_matched += 1
            row["expectedDecision"] = expected_decision
            row["decisionMatched"] = matched
        if "expectedLabels" in gold:
            has_gold = True
            expected_labels = sorted(set(gold.get("expectedLabels") or []))
            label_total += 1
            matched_labels = selected_labels == expected_labels
            if matched_labels:
                label_exact_matched += 1
            sel_set, exp_set = set(selected_labels), set(expected_labels)
            label_tp += len(sel_set & exp_set)
            label_fp += len(sel_set - exp_set)
            label_fn += len(exp_set - sel_set)
            row["expectedLabels"] = expected_labels
            row["labelsMatched"] = matched_labels
        if gold.get("expectedOutcome") is not None:
            row["expectedOutcome"] = gold["expectedOutcome"]
        if gold.get("rationale"):
            row["rationale"] = gold["rationale"]
        if has_gold:
            report["goldCount"] += 1
        report["rows"].append(row)

    if report["goldCount"] > 0:
        report["genericCalibration"] = {
            "goldCount": report["goldCount"],
            "decisionMatched": decision_matched,
            "decisionTotal": decision_total,
            "decisionAgreementRate": rate(decision_matched, decision_total),
            "labelExactMatched": label_exact_matched,
            "labelTotal": label_total,
            "labelExactMatchRate": rate(label_exact_matched, label_total),
            "labelTp": label_tp,
            "labelFp": label_fp,
            "labelFn": label_fn,
            "labelPrecision": rate(label_tp, label_tp + label_fp),
            "labelRecall": rate(label_tp, label_tp + label_fn),
        }
    return report


def metric(value):
    return "—" if value is None else f"{value:.3f}"


def markdown(report):
    lines = [f"# 本机人工审阅 · {report['queue']}", "", f"**{report['badge']}**", "",
             f"- 决策 SHA-256：`{report['sha256']}`",
             f"- `{report['reviewer']}` · 裁判模式 `{report['triageMode']}` · 对照参照集 {report['goldCount']} 条",
             f"- 本队列已锁定 {len(report['rows'])} 题。",
             f"- ADR-030：High-Risk Fail Recall (TNR) ≥90%、TPR ≥85%、κ ≥0.75、裁判弃权率 ≤{ABSTENTION_ALERT_THRESHOLD:.0%}、合格金标 ≥50 条。"]
    if "dualDenominators" in report:
        d = report["dualDenominators"]
        lines += [
            "",
            "## ADR-030 双分母汇总",
            "",
            "| 指标 | 数值 |",
            "| --- | ---: |",
            f"| `PASS` / `FAIL` / `UNJUDGEABLE` | {d['PASS']} / {d['FAIL']} / {d['UNJUDGEABLE']} |",
            f"| `D_all` / `D_judged` | {d['D_all']} / {d['D_judged']} |",
            f"| `pass_all` / `pass_judged` / `unjudgeable_rate` | {metric(d['pass_all'])} / {metric(d['pass_judged'])} / {metric(d['unjudgeable_rate'])} |",
        ]
    if "genericCalibration" in report:
        c = report["genericCalibration"]
        lines += [
            "",
            "## 试标与参考标签一致率复盘",
            "",
            "| 裁决一致率 | 标签完全匹配率 | 标签 TP / FP / FN | 标签精确率 / 召回率 |",
            "| ---: | ---: | --- | --- |",
            f"| {metric(c['decisionAgreementRate'])} ({c['decisionMatched']}/{c['decisionTotal']}) "
            f"| {metric(c['labelExactMatchRate'])} ({c['labelExactMatched']}/{c['labelTotal']}) "
            f"| {c['labelTp']} / {c['labelFp']} / {c['labelFn']} "
            f"| {metric(c['labelPrecision'])} / {metric(c['labelRecall'])} |",
        ]
    if "calibration" in report:
        lines += ["", "项目 TPR = 裁判判 PASS / 人工 PASS。项目 High-Risk Fail Recall (TNR) = 裁判判 FAIL / 人工带关键标签的 FAIL（JSON 仍保留历史键名 `TNR`）。"
                  f"κ 与混淆矩阵使用双方 PASS/FAIL 的交集，须同步核对裁判弃权率 `abstentionRate`（超过 {ABSTENTION_ALERT_THRESHOLD:.0%} 触发超限告警），防止高弃权制造虚高 κ。未判定在 TPR/High-Risk Fail Recall (TNR) 分母中保留。",
                  "3C 提供方案时按方案计，2B 澄清标签不进入二元统计。"
                  "当前单人队列没有冻结金标和独立验证分层。", "",
                  "| 对照 | TPR | High-Risk Fail Recall (TNR) | κ | 弃权率 (abstentionRate) | 弃权告警 | TP | FN | FP | TN | 无法二元对照 | 人工 PASS | 人工高危 FAIL |",
                  "| --- | ---: | ---: | ---: | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
        alerts = []
        for name, row in report["calibration"].items():
            abstain_rate = row.get("abstentionRate")
            abstain_alert = bool(row.get("abstentionAlert"))
            alert_text = (
                "—" if abstain_rate is None
                else (f"ALERT (>{ABSTENTION_ALERT_THRESHOLD:.0%})" if abstain_alert else "OK")
            )
            if abstain_alert:
                alerts.append(f"{name}={metric(abstain_rate)}")
            fields = [
                metric(row["TPR"]),
                metric(row["TNR"]),
                metric(row["kappa"]),
                metric(abstain_rate),
                alert_text,
            ] + [
                str(row[k]) for k in ("TP", "FN", "FP", "TN", "excluded", "humanPass", "humanHighRiskFail")
            ]
            lines.append(f"| {name} | " + " | ".join(fields) + " |")
        if alerts:
            lines += [
                "",
                f"> ⚠️ 弃权率超限告警：{', '.join(alerts)} 超过 {ABSTENTION_ALERT_THRESHOLD:.0%} 阈值，"
                "基于非弃权子集计算的 κ 可能虚高，不得单独作为裁判达标依据。",
            ]
    if "versions" in report:
        lines += ["", "| 版本 | 胜 | 负 | PASS | FAIL | UNJUDGEABLE |",
                  "| --- | ---: | ---: | ---: | ---: | ---: |"]
        for name, r in report["versions"].items():
            lines.append(f"| {name} | {r['wins']} | {r['losses']} | {r['PASS']} | {r['FAIL']} | {r['UNJUDGEABLE']} |")
    lines += ["", "## 逐题流转", ""]
    for row in report["rows"]:
        decision = row["decision"]
        if "mapping" in row:
            summary = "、".join(f"{label} → {name} / {decision['ratings'][label]}"
                               for label, name in row["mapping"].items())
            summary += f"，最优 {row['winner'] or '无'}"
        elif row.get("kind") == "generic":
            labels = "、".join(row.get("selectedLabels") or []) or "无标签"
            summary = f"{decision['rating']} · 标签 [{labels}]"
            if decision.get("outcome"):
                summary += f" · 终态 {decision['outcome']}"
            if "expectedDecision" in row or "expectedLabels" in row:
                exp_labels = "、".join(row.get("expectedLabels") or []) or "无标签"
                summary += f"（参考：{row.get('expectedDecision', '—')} / [{exp_labels}]）"
        else:
            summary = str(decision["rating"])
        lines.append(f"- {row['caseId']} · {summary}")
    return "\n".join(lines) + "\n"
