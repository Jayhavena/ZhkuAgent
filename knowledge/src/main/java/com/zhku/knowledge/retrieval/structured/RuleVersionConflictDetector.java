package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 规章多版本与适用年级冲突检测器（反串台护栏）。
 *
 * <p>为什么在检索排序层基于核心竞争窗口、相对分差与主题相关性检测冲突，而不是全量扫描粗召回池：
 * <ul>
 *   <li>若对 {@code candidateLimit=20} 尾部凑数候选做全族聚合，极易因无关异版本条文渗入而引发过度追问（Over-clarification）；</li>
 *   <li>仅当用户未声明年级，且同一 {@code docFamilyId} 在核心答案窗口内存在主导席位（前 {@code maxLeadRank} 席）
 *       且与同主题/同条款的另一生效年级版本保持竞争力时，才产出结构化 {@link VersionConflict} 交由状态机追问年级。</li>
 * </ul>
 */
public final class RuleVersionConflictDetector {

    private static final Pattern CLAUSE_STRIP_PATTERN =
            Pattern.compile("第([0-9]{1,3}|[一二三四五六七八九十百零〇]{1,7})条");
    private static final Pattern COHORT_STRIP_PATTERN =
            Pattern.compile("20[0-9]{2}级?");
    private static final Pattern TOKEN_SPLIT_PATTERN =
            Pattern.compile("[^\\p{IsHan}A-Za-z0-9]+");

    /**
     * 版本冲突检测门控策略。
     *
     * @param maxWindowSize 最大检测候选窗口（始终与 {@code max(topK, 2)} 取交集以阻断尾部噪声）
     * @param maxLeadRank 触发族必须至少有一条竞争种子进入前 {@code maxLeadRank} 席（1-based）
     * @param minRrfLeadRatio RRF 模式下主导种子相对全局最高分的最低比值
     * @param minRrfContenderRatio RRF 模式下异版本对手相对种子分数的最低比值
     * @param minRerankLeadRatio 重排模式下主导种子相对全局最高分的最低比值
     * @param minRerankContenderRatio 重排模式下异版本对手相对种子分数的最低比值
     * @param minRerankAbsoluteScore 重排模式下参与冲突判定的最低绝对相关性分值
     * @param minTopicOverlapForDifferentClause 条款号不同或缺失时的内容词元 Dice 最小重合度
     */
    public record DetectionPolicy(
            int maxWindowSize,
            int maxLeadRank,
            double minRrfLeadRatio,
            double minRrfContenderRatio,
            double minRerankLeadRatio,
            double minRerankContenderRatio,
            double minRerankAbsoluteScore,
            double minTopicOverlapForDifferentClause
    ) {

        // 全量手册（1,281+）开启语义重排时，若已有另一文档族以显著优势（>=10%）占据 Rank #1，
        // 排在 #2/#3 的次级多版本族不得反客为主抢占前置澄清门控；仅当冲突族自身领跑或接近并列 #1（>=0.90）时才拦截。
        public static final DetectionPolicy DEFAULT = new DetectionPolicy(
                5,
                2,
                0.85,
                0.85,
                0.90,
                0.75,
                0.20,
                0.35
        );

        public DetectionPolicy {
            if (maxWindowSize < 2) {
                throw new IllegalArgumentException("maxWindowSize 必须 >= 2: " + maxWindowSize);
            }
            if (maxLeadRank < 1) {
                throw new IllegalArgumentException("maxLeadRank 必须 >= 1: " + maxLeadRank);
            }
            validateRatio("minRrfLeadRatio", minRrfLeadRatio);
            validateRatio("minRrfContenderRatio", minRrfContenderRatio);
            validateRatio("minRerankLeadRatio", minRerankLeadRatio);
            validateRatio("minRerankContenderRatio", minRerankContenderRatio);
            if (Double.isNaN(minRerankAbsoluteScore)
                    || Double.isInfinite(minRerankAbsoluteScore)
                    || minRerankAbsoluteScore < 0.0) {
                throw new IllegalArgumentException("minRerankAbsoluteScore 必须 >= 0: " + minRerankAbsoluteScore);
            }
            if (Double.isNaN(minTopicOverlapForDifferentClause)
                    || minTopicOverlapForDifferentClause < 0.0
                    || minTopicOverlapForDifferentClause > 1.0) {
                throw new IllegalArgumentException(
                        "minTopicOverlapForDifferentClause 必须在 [0, 1] 之间: " + minTopicOverlapForDifferentClause);
            }
        }

        private static void validateRatio(String name, double value) {
            if (Double.isNaN(value) || value <= 0.0 || value > 1.0) {
                throw new IllegalArgumentException(name + " 必须在 (0, 1] 之间: " + value);
            }
        }
    }

    private RuleVersionConflictDetector() {
    }

    public static List<VersionConflict> detect(RuleRetrievalRequest request, List<RulePassage> passages) {
        return detect(request, passages, DetectionPolicy.DEFAULT);
    }

    public static List<VersionConflict> detect(
            RuleRetrievalRequest request, List<RulePassage> passages, DetectionPolicy policy) {
        Objects.requireNonNull(request, "request 不能为空");
        Objects.requireNonNull(passages, "passages 不能为空");
        Objects.requireNonNull(policy, "policy 不能为空");

        if (request.cohort() != null || passages.isEmpty()) {
            return List.of();
        }

        // 截断至核心竞争窗口（topK=1 时仍至少保留前 2 席，避免单条截断掩盖同分双版本竞争）。
        int effectiveWindow = Math.min(passages.size(), Math.min(policy.maxWindowSize(), Math.max(request.topK(), 2)));
        List<RulePassage> window = passages.subList(0, effectiveWindow);

        boolean useRerankScore = window.stream().allMatch(p -> p.rerankScore() != null);
        double globalTopScore = Double.NEGATIVE_INFINITY;
        for (RulePassage p : window) {
            globalTopScore = Math.max(globalTopScore, scoreOf(p, useRerankScore));
        }
        double minAbsoluteScore = useRerankScore ? policy.minRerankAbsoluteScore() : 0.0;
        if (globalTopScore <= 0.0 || globalTopScore < minAbsoluteScore) {
            return List.of();
        }

        double leadRatio = useRerankScore ? policy.minRerankLeadRatio() : policy.minRrfLeadRatio();
        double contenderRatio = useRerankScore ? policy.minRerankContenderRatio() : policy.minRrfContenderRatio();
        double leadFloor = Math.max(minAbsoluteScore, globalTopScore * leadRatio);

        Map<String, List<RankedPassage>> byFamily = new LinkedHashMap<>();
        for (int i = 0; i < window.size(); i++) {
            RulePassage passage = window.get(i);
            byFamily.computeIfAbsent(passage.docFamilyId(), ignored -> new ArrayList<>())
                    .add(new RankedPassage(i + 1, passage));
        }

        List<VersionConflict> conflicts = new ArrayList<>();
        for (Map.Entry<String, List<RankedPassage>> entry : byFamily.entrySet()) {
            List<RankedPassage> familyPassages = entry.getValue();
            if (familyPassages.size() < 2) {
                continue;
            }

            Set<String> conflictingVersions = new TreeSet<>();
            Set<String> concreteCohorts = new TreeSet<>();

            for (RankedPassage seed : familyPassages) {
                double seedScore = scoreOf(seed.passage(), useRerankScore);
                if (seed.rank() > policy.maxLeadRank() || seedScore < leadFloor) {
                    continue;
                }
                double contenderFloor = Math.max(minAbsoluteScore, seedScore * contenderRatio);

                List<RulePassage> cluster = new ArrayList<>();
                Set<String> clusterVersions = new TreeSet<>();
                Set<List<String>> clusterCohortSignatures = new HashSet<>();

                for (RankedPassage candidate : familyPassages) {
                    double candidateScore = scoreOf(candidate.passage(), useRerankScore);
                    if (candidateScore < contenderFloor) {
                        continue;
                    }
                    if (!isCompetingTopic(seed.passage(), candidate.passage(), policy)) {
                        continue;
                    }
                    cluster.add(candidate.passage());
                    clusterVersions.add(candidate.passage().docVersion());
                    clusterCohortSignatures.add(candidate.passage().applicableCohorts());
                }

                // 仅当同一竞争主题集群内同时存在多个版本与多个适用年级签名时才认定为真实版本冲突。
                if (clusterVersions.size() >= 2 && clusterCohortSignatures.size() >= 2) {
                    conflictingVersions.addAll(clusterVersions);
                    for (RulePassage p : cluster) {
                        for (String cohort : p.applicableCohorts()) {
                            if (!"ALL".equals(cohort)) {
                                concreteCohorts.add(cohort);
                            }
                        }
                    }
                }
            }

            if (conflictingVersions.size() >= 2) {
                conflicts.add(new VersionConflict(
                        entry.getKey(),
                        List.copyOf(conflictingVersions),
                        List.copyOf(concreteCohorts)));
            }
        }

        conflicts.sort((a, b) -> a.docFamilyId().compareTo(b.docFamilyId()));
        return List.copyOf(conflicts);
    }

    private static double scoreOf(RulePassage passage, boolean useRerankScore) {
        if (useRerankScore) {
            return passage.rerankScore();
        }
        return passage.rrfScore();
    }

    private static boolean isCompetingTopic(RulePassage seed, RulePassage candidate, DetectionPolicy policy) {
        if (seed.chunkId().equals(candidate.chunkId())) {
            return true;
        }
        String seedClause = normalizeClause(seed.clauseNo());
        String candidateClause = normalizeClause(candidate.clauseNo());
        if (seedClause != null && candidateClause != null && seedClause.equals(candidateClause)) {
            return true;
        }
        // 条款号不同（可能因跨版重编号）或缺失时，退化为去除条款号与年级干扰词后的主题 Dice 重合度校验。
        Set<String> seedTokens = extractTopicTokens(seed.content());
        Set<String> candidateTokens = extractTopicTokens(candidate.content());
        if (seedTokens.isEmpty() || candidateTokens.isEmpty()) {
            return false;
        }
        int intersection = 0;
        for (String token : seedTokens) {
            if (candidateTokens.contains(token)) {
                intersection++;
            }
        }
        double dice = (2.0 * intersection) / (seedTokens.size() + candidateTokens.size());
        return dice >= policy.minTopicOverlapForDifferentClause();
    }

    private static String normalizeClause(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return AcademicLexicalTokenizer.normalizeClauseNo(raw);
    }

    private static Set<String> extractTopicTokens(String content) {
        if (content == null || content.isBlank()) {
            return Set.of();
        }
        String normalized = AcademicLexicalTokenizer.normalizeText(content);
        String stripped = CLAUSE_STRIP_PATTERN.matcher(normalized).replaceAll(" ");
        stripped = COHORT_STRIP_PATTERN.matcher(stripped).replaceAll(" ");

        Set<String> tokens = new LinkedHashSet<>();
        for (String segment : TOKEN_SPLIT_PATTERN.split(stripped)) {
            if (segment.isEmpty()) {
                continue;
            }
            int[] codePoints = segment.codePoints().toArray();
            int start = 0;
            while (start < codePoints.length) {
                boolean isHan = Character.UnicodeScript.of(codePoints[start]) == Character.UnicodeScript.HAN;
                int end = start + 1;
                while (end < codePoints.length
                        && (Character.UnicodeScript.of(codePoints[end]) == Character.UnicodeScript.HAN) == isHan) {
                    end++;
                }
                if (isHan) {
                    for (int i = start; i + 1 < end; i++) {
                        tokens.add(new String(codePoints, i, 2));
                    }
                } else {
                    String alphaNum = new String(codePoints, start, end - start).toLowerCase(Locale.ROOT);
                    if (alphaNum.length() >= 2) {
                        tokens.add(alphaNum);
                    }
                }
                start = end;
            }
        }
        return tokens;
    }

    private record RankedPassage(int rank, RulePassage passage) {
    }
}
