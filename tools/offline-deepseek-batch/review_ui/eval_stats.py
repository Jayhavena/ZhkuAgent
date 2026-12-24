"""纯标准库评测统计、校准校正、稳定性（pass^k）与二级归因工具。

参考方法论：
- Wilson 95% CI / MDE 功效：Evan Miller & Anthropic (arXiv:2411.00640)
- Rogan-Gladen 校正 + 双源 Bootstrap CI：Lee 等 (arXiv:2511.21140) 与 judgy
- pass^k / pass@k：Sierra τ-bench (arXiv:2406.12045)
- 原子主张二级归因：RAGChecker (arXiv:2408.08067) / VeriFastScore (arXiv:2505.16973)
- 质量-成本 Pareto 前沿：Princeton HAL (arXiv:2510.11977)
"""
from collections import Counter, defaultdict
from math import comb, exp, lgamma, sqrt
import random


def wilson_ci(successes, n, z=1.959963984540054):
    """计算二项比例的 Wilson Score 置信区间，避免小样本或极端比例下的 Wald 失真。"""
    if n <= 0:
        return {"k": 0, "n": 0, "rate": None, "low": None, "high": None}
    p = successes / n
    z2 = z * z
    denom = 1.0 + z2 / n
    center = (p + z2 / (2.0 * n)) / denom
    half = z * sqrt((p * (1.0 - p) + z2 / (4.0 * n)) / n) / denom
    return {
        "k": successes,
        "n": n,
        "rate": p,
        "low": max(0.0, center - half),
        "high": min(1.0, center + half),
    }


def cohen_kappa(preds, golds, labels=None):
    """计算预测与参考标签之间的 Cohen's κ，防止类别极不平衡时高一致率掩盖漏报。"""
    pairs = [(p, g) for p, g in zip(preds, golds) if p is not None and g is not None]
    n = len(pairs)
    if n == 0:
        return {"paired": 0, "observed": None, "expected": None, "kappa": None}
    p_obs = sum(p == g for p, g in pairs) / n
    domain = sorted(set(labels) if labels is not None else {x for pair in pairs for x in pair})
    c_pred = Counter(p for p, _ in pairs)
    c_gold = Counter(g for _, g in pairs)
    p_exp = sum((c_pred[lbl] / n) * (c_gold[lbl] / n) for lbl in domain)
    if p_exp >= 1.0 - 1e-12:
        kappa = 1.0 if p_obs >= 1.0 - 1e-12 else 0.0
    else:
        kappa = (p_obs - p_exp) / (1.0 - p_exp)
    return {"paired": n, "observed": p_obs, "expected": p_exp, "kappa": kappa}


def _clip01(val):
    return max(0.0, min(1.0, val))


def _beta_sample(rng, alpha, beta):
    # 使用 Gamma(alpha,1) / (Gamma(alpha,1) + Gamma(beta,1))，纯标准库精确 Beta 抽样。
    g1 = rng.gammavariate(alpha, 1.0)
    g2 = rng.gammavariate(beta, 1.0)
    return g1 / (g1 + g2) if (g1 + g2) > 0 else 0.5


def rogan_gladen(
    observed_rate,
    tpr,
    tnr,
    *,
    n_test=None,
    cal_tp=None,
    cal_fn=None,
    cal_tn=None,
    cal_fp=None,
    bootstraps=2000,
    seed=42,
    prior_alpha=0.5,
    prior_beta=0.5,
    p_obs_mode="beta_jeffreys",
    clusters=None,
    youden_boot_min=0.05,
):
    """用校准集灵敏度/特异度对观测通过率执行 Rogan-Gladen 校正，并可选双源 Bootstrap 置信区间。

    基于 n_cal=64（含零单元 0/16）的蒙特卡洛基准：
    - 默认对 TPR/TNR 使用 Jeffreys Beta(0.5, 0.5) 先验（比 Laplace 更窄且覆盖达标）。
    - 默认对测试集观测通过率使用 Jeffreys Beta(k+0.5, n-k+0.5) 后验抽样，修复小样本（n=30）二项重采样的欠覆盖。
    - 当传入 clusters={baseCaseId: [bool/0/1, ...]} 时自动切换按题簇重采样，避免重复试验被误计为独立样本。
    """
    if observed_rate is None or tpr is None or tnr is None:
        return {"valid": False, "reason": "MISSING_PARAMS", "observedRate": observed_rate,
                "correctedRate": None, "unclippedRate": None, "clipped": False,
                "ciLow": None, "ciHigh": None, "tpr": tpr, "tnr": tnr}
    youden = tpr + tnr - 1.0
    if youden <= 1e-9:
        return {"valid": False, "reason": "YOUDEN_NON_POSITIVE", "observedRate": observed_rate,
                "correctedRate": None, "unclippedRate": None, "clipped": False,
                "ciLow": None, "ciHigh": None, "tpr": tpr, "tnr": tnr}
    if p_obs_mode not in ("beta_jeffreys", "binom"):
        raise ValueError(f"不支持的 p_obs_mode: {p_obs_mode}")
    if prior_alpha <= 0 or prior_beta <= 0:
        raise ValueError("Beta 先验参数必须大于 0")
    raw_corr = (observed_rate + tnr - 1.0) / youden
    corrected = _clip01(raw_corr)
    cluster_means = None
    if clusters is not None:
        cluster_means = [
            sum(1.0 if ok else 0.0 for ok in vals) / len(vals)
            for vals in clusters.values()
            if vals
        ]
        if not cluster_means:
            cluster_means = None
    resampling_mode = "cluster" if cluster_means is not None else p_obs_mode
    result = {
        "valid": True,
        "reason": None,
        "observedRate": observed_rate,
        "correctedRate": corrected,
        "unclippedRate": raw_corr,
        "clipped": (raw_corr < 0.0 or raw_corr > 1.0),
        "tpr": tpr,
        "tnr": tnr,
        "youdenJ": youden,
        "ciLow": None,
        "ciHigh": None,
        "nTest": n_test,
        "resamplingMode": resampling_mode,
        "clusterCount": len(cluster_means) if cluster_means is not None else None,
        "prior": {"alpha": prior_alpha, "beta": prior_beta},
        "youdenBootMin": youden_boot_min,
    }
    if n_test and n_test > 0 and all(v is not None and v >= 0 for v in (cal_tp, cal_fn, cal_tn, cal_fp)):
        rng = random.Random(seed)
        k_obs = round(observed_rate * n_test)
        samples = []
        dropped = 0
        n_c = len(cluster_means) if cluster_means is not None else 0
        for _ in range(bootstraps):
            # 测试集抽样不确定性 + 校准集 TPR/TNR 估计不确定性（双源）。
            if cluster_means is not None:
                p_b = sum(cluster_means[rng.randrange(n_c)] for _ in range(n_c)) / n_c
            elif p_obs_mode == "beta_jeffreys":
                p_b = _beta_sample(rng, k_obs + 0.5, (n_test - k_obs) + 0.5)
            else:
                p_b = sum(1 for _ in range(n_test) if rng.random() < (k_obs / n_test)) / n_test
            tpr_b = _beta_sample(rng, cal_tp + prior_alpha, cal_fn + prior_beta)
            tnr_b = _beta_sample(rng, cal_tn + prior_alpha, cal_fp + prior_beta)
            j_b = tpr_b + tnr_b - 1.0
            if j_b > youden_boot_min:
                samples.append(_clip01((p_b + tnr_b - 1.0) / j_b))
            else:
                dropped += 1
        result["droppedBootstrapDraws"] = dropped
        if len(samples) >= max(50, bootstraps // 4):
            samples.sort()
            lo = samples[int(0.025 * (len(samples) - 1))]
            hi = samples[int(0.975 * (len(samples) - 1))]
            result.update(ciLow=lo, ciHigh=hi, validBootstrapDraws=len(samples))
    return result


def _log_binom_pmf(k, n, p=0.5):
    return lgamma(n + 1) - lgamma(k + 1) - lgamma(n - k + 1) + k * (-0.6931471805599453) + (n - k) * (-0.6931471805599453)


def mcnemar_exact(b, c):
    """McNemar 精确双侧符号检验（对数阶乘避免大样本溢出）。"""
    n = b + c
    if n <= 0:
        return 1.0
    m = min(b, c)
    if n <= 1000:
        tail = sum(comb(n, k) * (0.5 ** n) for k in range(0, m + 1))
    else:
        tail = sum(exp(_log_binom_pmf(k, n)) for k in range(0, m + 1))
    return min(1.0, 2.0 * tail)


def paired_cluster_bootstrap(pairs_by_cluster, *, bootstraps=2000, seed=42):
    """按题簇（如 baseCaseId）重采样配对差值，避免将同一题的多次 Pass^k 试验误计为独立样本。"""
    cluster_means = []
    for _, values in pairs_by_cluster.items():
        if values:
            cluster_means.append(sum(values) / len(values))
    n = len(cluster_means)
    if n == 0:
        return {"clusters": 0, "meanDiff": None, "ciLow": None, "ciHigh": None, "pValueApprox": None}
    obs = sum(cluster_means) / n
    rng = random.Random(seed)
    draws = []
    for _ in range(bootstraps):
        draws.append(sum(cluster_means[rng.randrange(n)] for _ in range(n)) / n)
    draws.sort()
    lo = draws[int(0.025 * (len(draws) - 1))]
    hi = draws[int(0.975 * (len(draws) - 1))]
    le0 = sum(x <= 0.0 for x in draws) / len(draws)
    ge0 = sum(x >= 0.0 for x in draws) / len(draws)
    return {
        "clusters": n,
        "meanDiff": obs,
        "ciLow": lo,
        "ciHigh": hi,
        "pValueApprox": min(1.0, 2.0 * min(le0, ge0)),
    }


def mde_paired(n_pairs, *, discordance_rate=0.30, alpha=0.05, power=0.80):
    """估算当前配对样本量下（α=0.05 双侧, power=0.80）最小可检出效应（百分点比例）。"""
    if not n_pairs or n_pairs <= 0 or discordance_rate <= 0:
        return None
    z_alpha = 1.959963984540054 if abs(alpha - 0.05) < 1e-6 else 1.6448536269514722
    z_beta = 0.8416212335729143 if abs(power - 0.80) < 1e-6 else 1.2815515655446004
    return (z_alpha + z_beta) * sqrt(discordance_rate / n_pairs)


def pass_hat_k(outcomes_by_case, k=3):
    """按 τ-bench 定义计算每题连续 k 次全对的概率 pass^k 以及至少 1 次成功的 pass@k。"""
    hat_vals = []
    at_vals = []
    for _, results in outcomes_by_case.items():
        n = len(results)
        if n < k or k <= 0:
            continue
        c = sum(1 for ok in results if ok)
        denom = comb(n, k)
        hat_vals.append(comb(c, k) / denom if c >= k else 0.0)
        at_vals.append(1.0 - (comb(n - c, k) / denom if (n - c) >= k else 0.0))
    return {
        "k": k,
        "eligibleCases": len(hat_vals),
        "passHatK": (sum(hat_vals) / len(hat_vals)) if hat_vals else None,
        "passAtK": (sum(at_vals) / len(at_vals)) if at_vals else None,
    }


def pareto_frontier(points, *, quality_key="quality", cost_key="cost", latency_key=None):
    """标注质量最大化、成本（及可选延迟）最小化下的 Pareto 最优配置与被支配关系。"""
    enriched = []
    for i, pt in enumerate(points):
        qi = pt.get(quality_key)
        ci = pt.get(cost_key)
        li = pt.get(latency_key) if latency_key else None
        dominated_by = []
        if qi is not None and ci is not None:
            for j, other in enumerate(points):
                if i == j:
                    continue
                qj = other.get(quality_key)
                cj = other.get(cost_key)
                lj = other.get(latency_key) if latency_key else None
                if qj is None or cj is None:
                    continue
                if latency_key and (li is None or lj is None):
                    continue
                better_or_eq = qj >= qi and cj <= ci and (lj <= li if latency_key else True)
                strictly_better = qj > qi or cj < ci or (lj < li if latency_key else False)
                if better_or_eq and strictly_better:
                    dominated_by.append(other.get("name", str(j)))
        enriched.append({
            **pt,
            "isParetoOptimal": (len(dominated_by) == 0) if (qi is not None and ci is not None) else None,
            "dominatedBy": dominated_by,
        })
    return enriched


def secondary_gen_cause(row):
    """将漏斗第 ⑤ 步（生成总结失真）进一步细分为原子级二级原因（离线确定性规则）。"""
    tags = set(row.get("tags") or row.get("judgeRiskTags") or [])
    errors = " ".join(str(e) for e in (row.get("errors") or []))
    reasons = " ".join(str(r) for r in (row.get("reasons") or row.get("gradeReasons") or []))
    combined_text = errors + " " + reasons

    if row.get("status") == "ERROR" or "VERIFIER_REJECTED" in combined_text or "FAIL_SAFE" in combined_text:
        return "VERIFIER_OVER_OR_SAFETY_REJECTION"
    if "MISSING_EXCEPTION" in tags or "漏例外" in combined_text or "但书" in combined_text:
        return "MISSING_EXCEPTION_OR_PROVISO"
    if "CROSS_GRADE_OR_VERSION_CONFLICT" in tags or "跨年级" in combined_text or "多版本" in combined_text:
        return "VERSION_OR_COHORT_MISMATCH"
    if "POLARITY_INVERSION" in tags or "HALLUCINATED_CURRENT_NOTICE" in tags or "FABRICATED_PERSONAL_STATUS" in tags or "UNAUTHORIZED_ACTION_CLAIM" in tags:
        return "UNSUPPORTED_SELF_KNOWLEDGE"
    if "CITATION_MISMATCH" in tags or "FABRICATED_CITATION" in tags:
        ctx_prec = (row.get("diagnostics") or {}).get("contextPrecision")
        if ctx_prec is not None and ctx_prec < 0.6:
            return "CONTEXT_NOISE_SENSITIVITY"
        return "CITATION_ENTAILMENT_FAILURE"
    if "回答行为不符合允许终态" in combined_text or "人工终态与回答行为冲突" in combined_text:
        if not tags and row.get("judgePass") is not False:
            return "OUTCOME_LABEL_MISMATCH"
    ctx_prec = (row.get("diagnostics") or {}).get("contextPrecision")
    if ctx_prec is not None and ctx_prec < 0.5:
        return "CONTEXT_NOISE_SENSITIVITY"
    return "OTHER_GENERATION"
