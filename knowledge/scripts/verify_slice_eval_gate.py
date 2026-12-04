#!/usr/bin/env python3
"""按切片核查评测出处、样本量及每项指标的下限。"""

import argparse
import json
import math
from pathlib import Path
import re


class SanitizedParser(argparse.ArgumentParser):
    def error(self, _message):
        raise ValueError("GATE_ARGUMENT_INVALID")


def read_object(path):
    doc = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(doc, dict):
        raise ValueError("INVALID_OBJECT")
    return doc


def valid_count(value, minimum=0):
    return type(value) is int and value >= minimum


def valid_metric(value):
    return type(value) is int or (type(value) is float and math.isfinite(value))


def valid_name(value):
    return isinstance(value, str) and re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_@.-]{0,63}", value)


def valid_verification_level(level, calls):
    if not valid_count(calls) or not isinstance(level, str):
        return False
    labels = [label.strip() for label in level.split("+")]
    if not all(re.fullmatch(r"[A-Z][A-Z0-9_]{0,63}", label) for label in labels):
        return False
    offline = any("MOCK" in label or "OFFLINE" in label or label == "PENDING_ONLINE_EVAL"
                  for label in labels)
    real = any(label.startswith("REAL_ONLINE") for label in labels)
    # 零调用只能声明离线证据，在线证据须由实际调用计数支撑。
    return (offline and not real) if calls == 0 else real


def verify_gate(report, thresholds):
    violations = []
    level = report.get("verification_level")
    if not valid_verification_level(level, report.get("onlineApiCalls")):
        violations.append({"code": "INVALID_VERIFICATION_LEVEL"})

    required = thresholds.get("requiredSlices")
    limits = thresholds.get("slices")
    if (not isinstance(required, list) or not required or not all(map(valid_name, required))
            or len(required) != len(set(required)) or not isinstance(limits, dict)
            or not all(map(valid_name, limits))):
        return violations + [{"code": "INVALID_THRESHOLDS"}]

    slices = report.get("slices")
    if not isinstance(slices, dict):
        return violations + [{"code": "INVALID_REPORT_SLICES"}]

    # 名称取自版本化阈值，不把待检报告中的内容写入日志。
    for name in dict.fromkeys(required + list(limits)):
        config = limits.get(name)
        if not isinstance(config, dict):
            violations.append({"code": "MISSING_SLICE_THRESHOLDS", "slice": name})
            continue
        minimum = config.get("minSamples")
        metrics = config.get("minMetrics")
        if (not valid_count(minimum, 1) or not isinstance(metrics, dict) or not metrics
                or not all(valid_name(key) and valid_metric(value) for key, value in metrics.items())):
            violations.append({"code": "INVALID_SLICE_THRESHOLDS", "slice": name})
            continue
        actual_slice = slices.get(name)
        if not isinstance(actual_slice, dict):
            violations.append({"code": "MISSING_SLICE", "slice": name})
            continue
        samples = actual_slice.get("sampleCount")
        if not valid_count(samples):
            violations.append({"code": "INVALID_SAMPLE_COUNT", "slice": name})
        elif samples < minimum:
            violations.append({"code": "INSUFFICIENT_SAMPLES", "slice": name,
                               "actual": samples, "minimum": minimum})
        actual_metrics = actual_slice.get("metrics", actual_slice)
        for metric, threshold in metrics.items():
            actual = actual_metrics.get(metric) if isinstance(actual_metrics, dict) else None
            if not valid_metric(actual):
                violations.append({"code": "MISSING_OR_INVALID_METRIC", "slice": name, "metric": metric})
            elif actual < threshold:
                violations.append({"code": "METRIC_REGRESSION", "slice": name, "metric": metric,
                                   "actual": actual, "minimum": threshold})
    return violations


def main(argv=None):
    parser = SanitizedParser(description=__doc__)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--thresholds", type=Path, required=True)
    parser.add_argument("--summary", type=Path)
    args = None
    try:
        args = parser.parse_args(argv)
    except ValueError:
        violations = [{"code": "GATE_ARGUMENT_INVALID"}]
    else:
        try:
            violations = verify_gate(read_object(args.report), read_object(args.thresholds))
        except (OSError, ValueError, RecursionError):
            violations = [{"code": "GATE_INPUT_INVALID"}]
    summary = {"passed": not violations, "violations": violations}
    if args and args.summary:
        try:
            args.summary.parent.mkdir(parents=True, exist_ok=True)
            args.summary.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
        except OSError:
            violations.append({"code": "SUMMARY_WRITE_FAILED"})
            summary["passed"] = False
    print(json.dumps(summary))
    return 0 if summary["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
