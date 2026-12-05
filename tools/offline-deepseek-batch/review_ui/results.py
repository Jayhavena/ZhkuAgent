"""审阅锁定后的逐题解盲与 ADR-030 对照统计。"""

from collections import Counter


def matrix(samples):
    counts = Counter((human, judge) for human, judge, _ in samples)
    tp, fn, fp, tn = [counts[pair] for pair in (
        ("PASS", "PASS"), ("PASS", "FAIL"), ("FAIL", "PASS"), ("FAIL", "FAIL"))]
    binary = tp + fn + fp + tn
    high = [(judge, risk) for human, judge, risk in samples if human == "FAIL" and risk]
    passes = sum(human == "PASS" for human, _, _ in samples)
    available = any(judge is not None for _, judge, _ in samples)
    observed = (tp + tn) / binary if binary else None
    chance = ((tp + fn) * (tp + fp) + (fp + tn) * (fn + tn)) / binary**2 if binary else None
    return {"TP": tp, "FN": fn, "FP": fp, "TN": tn, "binary": binary,
            "excluded": len(samples) - binary, "humanPass": passes, "humanHighRiskFail": len(high),
            "TPR": tp / passes if available and passes else None,
            "TNR": sum(judge == "FAIL" for judge, _ in high) / len(high) if available and high else None,
            "kappa": (observed - chance) / (1 - chance) if chance is not None and chance < 1 else None}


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


def metric(value):
    return "—" if value is None else f"{value:.3f}"


def markdown(report):
    lines = [f"# 本机人工审阅 · {report['queue']}", "", f"**{report['badge']}**", "",
             f"- 决策 SHA-256：`{report['sha256']}`",
             f"- `{report['reviewer']}` · 裁判模式 `{report['triageMode']}` · 合格独立金标 0 条",
             f"- 本队列已锁定 {len(report['rows'])} 题。",
             "- ADR-030：TNR ≥90%、TPR ≥85%、κ ≥0.75、合格金标 ≥50 条。"]
    if "calibration" in report:
        lines += ["", "项目 TPR = 裁判判 PASS / 人工 PASS。项目 TNR = 裁判判 FAIL / 人工带关键标签的 FAIL。"
                  "κ 与混淆矩阵使用双方 PASS/FAIL 的交集。未判定在 TPR/TNR 分母中保留。",
                  "3C 提供方案时按方案计，2B 澄清标签不进入二元统计。"
                  "当前单人队列没有冻结金标和独立验证分层。", "",
                  "| 对照 | TPR | TNR | κ | TP | FN | FP | TN | 无法二元对照 | 人工 PASS | 人工高危 FAIL |",
                  "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
        for name, row in report["calibration"].items():
            fields = [metric(row[k]) for k in ("TPR", "TNR", "kappa")] + [
                str(row[k]) for k in ("TP", "FN", "FP", "TN", "excluded", "humanPass", "humanHighRiskFail")]
            lines.append(f"| {name} | " + " | ".join(fields) + " |")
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
        else:
            summary = str(decision["rating"])
        lines.append(f"- {row['caseId']} · {summary}")
    return "\n".join(lines) + "\n"
