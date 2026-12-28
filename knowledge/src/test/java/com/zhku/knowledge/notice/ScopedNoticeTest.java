package com.zhku.knowledge.notice;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.zhku.knowledge.notice.NoticeScope.Category.*;
import static org.assertj.core.api.Assertions.*;

class ScopedNoticeTest {
    final Instant start = Instant.parse("2026-12-01T00:00:00Z");
    final List<String> years = List.of("2023","2024","2025","2026");
    NoticeFact slot(NoticeScope.Category kind, List<String> years, int day) {
        return new NoticeFact(NoticeFactType.COURSE_SELECTION, start.plusSeconds(day*86400L),
                start.plusSeconds((day+1)*86400L), null, true, true, new NoticeScope(UUID.randomUUID(),kind,years));
    }
    NoticePublicationCommand command(NoticeFact... rows) {
        return new NoticePublicationCommand(new AcademicTerm("2026-2027-2"),start,start.plusSeconds(8640000),
                "https://example.invalid/synthetic",List.of(rows));
    }
    @Test void staggeredPublicAndCommonMajorPlusIndependentCreditRules() {
        var facts = new ArrayList<NoticeFact>();
        facts.add(slot(MAJOR_ELECTIVE,years,1));
        for(int i=0;i<4;i++){
            var cohort=List.of(years.get(i));
            facts.add(slot(PUBLIC_ELECTIVE,cohort,i+1));
            facts.add(new NoticeFact(NoticeFactType.CREDIT_RULE,null,null,null,false,false,
                    new NoticeScope(UUID.randomUUID(),PUBLIC_ELECTIVE,cohort)));
        }
        var cmd=command(facts.toArray(NoticeFact[]::new));
        assertThat(cmd.cohorts()).isEqualTo(years);
        assertThat(cmd.facts()).hasSize(9);
        var later=start.plusSeconds(864000);
        assertThat(cmd.validTo()).isAfter(later);
        assertThat(cmd.facts()).noneMatch(f->f.isActiveAt(later));
    }
    @Test void rejectsOverlapsEvenWhenOnlyOneCohortIsShared() {
        var first=slot(PUBLIC_ELECTIVE,years,1);
        assertThatIllegalArgumentException().isThrownBy(()->command(first,slot(COMMON,List.of("2023"),1)));
        assertThatIllegalArgumentException().isThrownBy(()->command(first,slot(PUBLIC_ELECTIVE,List.of("2025"),1)));
        assertThat(command(first,slot(PUBLIC_ELECTIVE,List.of("2025"),2)).facts()).hasSize(2);
    }
    @Test void noImplicitAllOrReusingOneExcerpt() {
        assertThatIllegalArgumentException().isThrownBy(()->slot(COMMON,List.of(),1));
        assertThatIllegalArgumentException().isThrownBy(()->slot(COMMON,List.of("ALL"),1));
        var s=slot(COMMON,years,1);
        assertThatIllegalArgumentException().isThrownBy(()->command(s,s));
    }
}
