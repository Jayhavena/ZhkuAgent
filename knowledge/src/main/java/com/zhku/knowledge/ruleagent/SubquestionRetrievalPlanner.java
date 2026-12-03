package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

final class SubquestionRetrievalPlanner {
    private static final Pattern SEPARATORS = Pattern.compile("[？?；;\\n]+");
    private static final Pattern COMPARATIVE = Pattern.compile("分别|区别|不同|对比|各自");
    private static final Map<String, String> SYNONYMS = Map.of(
            "旷考", "缺考", "挂科", "不及格", "公选课", "公共选修课",
            "学籍预警", "学业警示", "留校查看", "留校察看");
    private static final List<String> ACADEMIC = List.of(
            "国家励志奖学金", "国家奖学金", "奖学金", "助学金", "综合测评", "不及格",
            "违纪", "处分", "收回", "缓考", "补考", "重修", "免听", "免修", "休学", "复学", "退学",
            "转专业", "结业", "肄业", "学位", "复核", "复审", "绩点", "学分", "退伍", "入伍",
            "作弊", "试读", "诊断证明", "期末考试", "缺考", "公共选修课", "学业警示", "留校察看", "学籍");
    private static final Set<String> ANCHORS = Set.of(
            "国家奖学金", "国家励志奖学金", "奖学金", "助学金", "转专业", "休学", "缓考",
            "补考", "重修", "学位", "违纪", "处分", "学籍");
    private static final Comparator<RulePassage> SCORE_ORDER = Comparator.comparingDouble(
            (RulePassage p) -> p.rerankScore() == null ? p.rrfScore() : p.rerankScore()).reversed();

    record SubquestionSpec(int index, String text, List<String> academicTerms, List<String> allTerms,
                           boolean comparative) {
    }

    private SubquestionRetrievalPlanner() {
    }

    static List<SubquestionSpec> decompose(String rawQuestion, List<RuleAgentRunner.Question> inputQuestions) {
        List<String> pieces = inputQuestions.isEmpty()
                ? List.of(rawQuestion) : inputQuestions.stream().map(RuleAgentRunner.Question::text).toList();
        List<String> fragments = new ArrayList<>();
        String pending = "";
        for (String piece : pieces) {
            for (String fragment : SEPARATORS.split(piece)) {
                String trimmed = fragment.strip();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.codePoints().filter(Character::isLetterOrDigit).count() < 4) {
                    // 短尾语并回邻句，避免把语气词或省略片段当作独立检索意图。
                    if (fragments.isEmpty()) {
                        pending += trimmed + " ";
                    } else {
                        fragments.set(fragments.size() - 1, fragments.getLast() + " " + trimmed);
                    }
                } else {
                    fragments.add(pending + trimmed);
                    pending = "";
                }
            }
        }
        if (!pending.isBlank()) {
            fragments.add(pending.strip());
        }
        List<SubquestionSpec> specs = new ArrayList<>();
        for (String fragment : fragments.stream().limit(4).toList()) {
            String normalized = normalize(fragment);
            List<String> academic = ACADEMIC.stream().filter(normalized::contains).toList();
            academic = withoutNestedTerms(academic);
            var terms = new LinkedHashSet<>(academic);
            terms.addAll(AcademicLexicalTokenizer.extractQueryTerms(normalized).stream().map(
                    SubquestionRetrievalPlanner::normalize).toList());
            specs.add(new SubquestionSpec(specs.size(), fragment, academic, List.copyOf(terms),
                    COMPARATIVE.matcher(fragment).find()));
        }
        return List.copyOf(specs);
    }

    private static List<String> withoutNestedTerms(List<String> terms) {
        return terms.stream().filter(term -> terms.stream()
                .noneMatch(other -> other.length() > term.length() && other.contains(term))).toList();
    }

    static String normalize(String text) {
        String normalized = AcademicLexicalTokenizer.normalizeText(text).toLowerCase(Locale.ROOT);
        for (var synonym : SYNONYMS.entrySet()) {
            normalized = normalized.replace(synonym.getKey(), synonym.getValue());
        }
        return normalized;
    }

    static List<String> distinctiveTerms(SubquestionSpec spec, List<SubquestionSpec> all, boolean academic) {
        List<String> terms = academic ? spec.academicTerms() : spec.allTerms();
        List<SubquestionSpec> others = all.stream().filter(other -> other.index() != spec.index()).toList();
        if (others.isEmpty()) {
            return terms;
        }
        List<String> distinctive = terms.stream().filter(term -> others.stream().anyMatch(
                other -> !(academic ? other.academicTerms() : other.allTerms()).contains(term))).toList();
        return distinctive.isEmpty() ? terms : distinctive;
    }

    static List<SubquestionSpec> findUncovered(List<SubquestionSpec> subquestions, List<RulePassage> passages) {
        if (subquestions.size() <= 1) {
            return List.of();
        }
        List<String> texts = passages.stream().map(SubquestionRetrievalPlanner::passageText).toList();
        return subquestions.stream().filter(spec -> !covered(spec, subquestions, texts)).toList();
    }

    private static boolean covered(SubquestionSpec spec, List<SubquestionSpec> all, List<String> texts) {
        List<String> terms = distinctiveTerms(spec, all, !spec.academicTerms().isEmpty());
        if (terms.isEmpty()) {
            return false;
        }
        int best = texts.stream().mapToInt(text -> hits(text, terms)).max().orElse(0);
        if (spec.academicTerms().isEmpty()) {
            return best * 2 >= terms.size();
        }
        // 普通子问要求同一条款同时命中，避免把不同章节里的词拼成一条规则。
        if (!spec.comparative() && terms.size() <= 3) {
            return best == terms.size();
        }
        return best * 2 >= terms.size() && terms.stream().allMatch(
                term -> texts.stream().anyMatch(text -> text.contains(term)));
    }

    static int hits(String normalizedText, List<String> terms) {
        return (int) terms.stream().filter(normalizedText::contains).count();
    }

    private static String passageText(RulePassage passage) {
        return normalize(String.join(" ", passage.sourceTitle(),
                passage.hierarchyPath() == null ? "" : passage.hierarchyPath(),
                passage.clauseNo() == null ? "" : passage.clauseNo(), passage.content()));
    }

    static String buildSupplementaryQuery(SubquestionSpec uncovered, List<SubquestionSpec> allSubquestions,
                                          Map<String, String> mergedConditions, boolean reRetrieved) {
        String query = uncovered.text();
        if (uncovered.index() > 0) {
            List<String> leadAnchors = allSubquestions.getFirst().academicTerms().stream()
                    .filter(ANCHORS::contains).toList();
            String normalized = normalize(query);
            if (!leadAnchors.isEmpty() && leadAnchors.stream().noneMatch(normalized::contains)) {
                // 继承首问主题，防止“获奖后受处分”被泛化为无关的违纪条款。
                query = String.join(" ", leadAnchors.stream().limit(2).toList()) + " " + query;
            }
        }
        if (reRetrieved && !mergedConditions.isEmpty()) {
            String suffix = HybridSlotGapAnalyzer.toChineseConditionDescription(mergedConditions);
            if (!suffix.isBlank()) {
                query += "（已补充条件：" + suffix + "）";
            }
        }
        return query;
    }

    static List<RulePassage> mergePassages(List<RulePassage> primary, List<List<RulePassage>> supplementaryBySubq,
                                          List<SubquestionSpec> uncoveredSpecs, int topK) {
        return mergePassages(primary, supplementaryBySubq, uncoveredSpecs, uncoveredSpecs, topK);
    }

    static List<RulePassage> mergePassages(List<RulePassage> primary, List<List<RulePassage>> supplementaryBySubq,
                                          List<SubquestionSpec> uncoveredSpecs, List<SubquestionSpec> allSpecs,
                                          int topK) {
        int limit = Math.min(8, topK);
        if (limit <= 0) {
            return List.of();
        }
        Set<UUID> primaryIds = new LinkedHashSet<>();
        primary.forEach(p -> primaryIds.add(p.chunkId()));

        // 先筛选真正新增的补查条款；若补查未带来任何新条款，保持主检索原序不动，避免打乱已有编号与重排顺序。
        var reservedSupplementary = new LinkedHashMap<UUID, RulePassage>();
        for (int i = 0; i < supplementaryBySubq.size(); i++) {
            SubquestionSpec spec = uncoveredSpecs.get(i);
            List<RulePassage> ranked = supplementaryBySubq.get(i).stream().sorted(SCORE_ORDER)
                    .filter(p -> !primaryIds.contains(p.chunkId()) && !reservedSupplementary.containsKey(p.chunkId()))
                    .toList();
            var matching = new LinkedHashMap<UUID, RulePassage>();
            ranked.stream().filter(p -> matchCount(p, spec, allSpecs) > 0)
                    .forEach(p -> matching.putIfAbsent(p.chunkId(), p));
            if (matching.isEmpty() && !ranked.isEmpty()) {
                reservedSupplementary.putIfAbsent(ranked.getFirst().chunkId(), ranked.getFirst());
            } else {
                matching.values().stream().limit(2).forEach(p -> reservedSupplementary.putIfAbsent(p.chunkId(), p));
            }
        }
        List<RulePassage> extraSupplementary = supplementaryBySubq.stream().flatMap(List::stream)
                .filter(p -> !primaryIds.contains(p.chunkId()) && !reservedSupplementary.containsKey(p.chunkId()))
                .sorted(SCORE_ORDER).toList();
        if (reservedSupplementary.isEmpty() && extraSupplementary.isEmpty()) {
            return List.copyOf(primary.subList(0, Math.min(primary.size(), limit)));
        }

        // 先保护主检索首条及已覆盖子问的最佳主证据，再为补检索预留名额，且最终保留主检索原有相对顺序。
        Set<UUID> selectedPrimaryIds = new LinkedHashSet<>();
        if (!primary.isEmpty()) {
            selectedPrimaryIds.add(primary.getFirst().chunkId());
        }
        List<SubquestionSpec> uncovered = findUncovered(allSpecs, primary);
        for (SubquestionSpec spec : allSpecs) {
            if (selectedPrimaryIds.size() >= limit) {
                break;
            }
            if (!uncovered.contains(spec) && !uncoveredSpecs.contains(spec)) {
                primary.stream().filter(p -> covered(spec, allSpecs, List.of(passageText(p))))
                        .findFirst().or(() -> primary.stream()
                                .filter(p -> matchCount(p, spec, allSpecs) > 0)
                                .max(Comparator.comparingInt(p -> matchCount(p, spec, allSpecs))))
                        .ifPresent(p -> selectedPrimaryIds.add(p.chunkId()));
            }
        }

        var selectedSupplementary = new LinkedHashMap<UUID, RulePassage>();
        int remainingForSupplementary = Math.max(0, limit - selectedPrimaryIds.size());
        reservedSupplementary.values().stream().limit(remainingForSupplementary)
                .forEach(p -> selectedSupplementary.putIfAbsent(p.chunkId(), p));

        int primaryBudget = Math.max(selectedPrimaryIds.size(), limit - selectedSupplementary.size());
        for (RulePassage p : primary) {
            if (selectedPrimaryIds.size() >= primaryBudget) {
                break;
            }
            selectedPrimaryIds.add(p.chunkId());
        }

        List<RulePassage> ordered = new ArrayList<>(limit);
        for (RulePassage p : primary) {
            if (selectedPrimaryIds.contains(p.chunkId())) {
                ordered.add(p);
            }
        }
        ordered.addAll(selectedSupplementary.values());
        for (RulePassage p : extraSupplementary) {
            if (ordered.size() >= limit) {
                break;
            }
            if (selectedSupplementary.putIfAbsent(p.chunkId(), p) == null) {
                ordered.add(p);
            }
        }
        return List.copyOf(ordered);
    }

    private static int matchCount(RulePassage passage, SubquestionSpec spec, List<SubquestionSpec> all) {
        return hits(passageText(passage), distinctiveTerms(spec, all, !spec.academicTerms().isEmpty()));
    }
}
