package com.zhku.knowledge.notice;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** 本机管理员在发布已审核官方通知时补充的时态事实。 */
public record NoticePublicationCommand(
        AcademicTerm academicTerm,
        Instant validFrom,
        Instant validTo,
        String officialUrl,
        List<NoticeFact> facts,
        NoticeEvidenceOrigin origin
) {

    public NoticePublicationCommand(AcademicTerm academicTerm, Instant validFrom,
                                    Instant validTo, String officialUrl, List<NoticeFact> facts) {
        this(academicTerm, validFrom, validTo, officialUrl, facts,
                NoticeEvidenceOrigin.publicWeb(officialUrl));
    }

    public NoticePublicationCommand {
        academicTerm = Objects.requireNonNull(academicTerm, "通知学期不能为空");
        validFrom = Objects.requireNonNull(validFrom, "通知生效开始时间不能为空");
        validTo = Objects.requireNonNull(validTo, "通知生效结束时间不能为空");
        if (!validFrom.isBefore(validTo)) {
            throw new IllegalArgumentException("通知生效开始时间必须早于结束时间");
        }
        origin = Objects.requireNonNull(origin, "通知来源依据不能为空");
        if (origin.channel() == NoticeEvidenceChannel.PUBLIC_WEB) {
            officialUrl = requireHttpsUrl(officialUrl, "官方链接必须是 HTTPS 地址");
            if (!officialUrl.equals(origin.publicUrl())) throw new IllegalArgumentException("通知链接必须与来源链接一致");
        } else if (officialUrl != null && !officialUrl.isBlank()) {
            throw new IllegalArgumentException("校内正式材料不能伪造公网链接");
        } else officialUrl = null;
        facts = List.copyOf(Objects.requireNonNull(facts, "通知事实不能为空"));
        if (facts.isEmpty()) {
            throw new IllegalArgumentException("通知至少需要一项已确认办理事实");
        }
        boolean scoped = facts.getFirst().scope() != null;
        var bound = new HashSet<java.util.UUID>();
        var groups = new java.util.HashMap<java.util.UUID, java.util.List<NoticeFact>>();
        for (int i = 0; i < facts.size(); i++) {
            var fact = facts.get(i);
            if (scoped != (fact.scope() != null) || scoped && !bound.add(fact.scope().candidateId())) {
                throw new IllegalArgumentException("通知事实必须逐条对应不同的审核片段，不得混用旧格式");
            }
            if (fact.type().requiresWindow()
                    && (fact.startsAt().isBefore(validFrom) || fact.endsAt().isAfter(validTo))) {
                throw new IllegalArgumentException("办理时间超出通知有效期");
            }
            var cont = scoped ? fact.scope().continuation() : null;
            if (cont != null) {
                groups.computeIfAbsent(cont.groupId(), ignored -> new java.util.ArrayList<>()).add(fact);
            }
            for (var prior : facts.subList(0, i)) {
                var priorCont = scoped ? prior.scope().continuation() : null;
                if (cont != null && priorCont != null && cont.groupId().equals(priorCont.groupId())) {
                    if (prior.type() != fact.type()
                            || prior.scope().category() != fact.scope().category()
                            || !prior.scope().cohorts().equals(fact.scope().cohorts())
                            || priorCont.partCount() != cont.partCount()
                            || priorCont.partIndex() == cont.partIndex()
                            || !Objects.equals(prior.startsAt(), fact.startsAt())
                            || !Objects.equals(prior.endsAt(), fact.endsAt())) {
                        throw new IllegalArgumentException("同一跨页证据组的片段必须保持相同适用范围、时段与不重复段序");
                    }
                    continue;
                }
                if (prior.type() != fact.type()) continue;
                if (!scoped) throw new IllegalArgumentException("同类多时段须明确适用对象");
                if (!prior.scope().intersects(fact.scope())) continue;
                // 学期规则没有办理时钟；同一对象的不同规则可并存，办理窗口为左闭右开。
                if (fact.type().requiresWindow() && prior.startsAt().isBefore(fact.endsAt())
                        && fact.startsAt().isBefore(prior.endsAt())) {
                    throw new IllegalArgumentException("同一对象与课型的办理时段重叠");
                }
            }
        }
        // 跨页证据组必须一次提交全部段序，避免只发布半句导致下游误推断。
        for (var group : groups.values()) {
            int expected = group.getFirst().scope().continuation().partCount();
            var indices = group.stream().map(f -> f.scope().continuation().partIndex()).sorted().toList();
            if (indices.size() != expected || indices.getFirst() != 1 || indices.getLast() != expected) {
                throw new IllegalArgumentException("跨页证据组缺少相邻页片段，不能单独发布");
            }
        }
    }

    public List<String> cohorts() {
        return facts.stream().map(NoticeFact::scope).filter(Objects::nonNull)
                .flatMap(s -> s.cohorts().stream()).distinct().sorted().toList();
    }

    public String audience() {
        return String.join("、", cohorts()) + "级本科生";
    }

    private static String requireHttpsUrl(String value, String message) {
        String normalized = Objects.requireNonNull(value, message).strip();
        if (!normalized.startsWith("https://")) {
            throw new IllegalArgumentException(message);
        }
        return normalized;
    }
}
