package com.zhku.knowledge.notice;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class NoticePublicationWindowTest {
    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant END = START.plusSeconds(86400);
    private static final String URL = "https://example.invalid/registration";

    private NoticeFact window(int start, int end) {
        return new NoticeFact(NoticeFactType.COURSE_SELECTION, START.plusSeconds(start),
                START.plusSeconds(end), URL, true, true);
    }

    private NoticePublicationCommand command(NoticeFact... windows) {
        return new NoticePublicationCommand(new AcademicTerm("2026-2027-2"), START, END, URL, List.of(windows));
    }

    @Test void refusesTwoWindowsWithoutAudienceOrCourseCategoryKeys() {
        assertThatIllegalArgumentException().isThrownBy(() -> command(window(10, 20), window(30, 40)));
    }

    @Test void refusesFactsOutsideTheReviewedNoticeWindow() {
        assertThatIllegalArgumentException().isThrownBy(() -> command(window(-1, 20)));
        assertThatIllegalArgumentException().isThrownBy(() -> command(window(20, 86401)));
    }

    @Test void permitsContainedWindowAndKeepsRulesAfterSelectionEnds() {
        var cmd = command(window(10, 20));
        assertThat(cmd.validTo()).isEqualTo(END);
        assertThat(cmd.facts().getFirst().isActiveAt(START.plusSeconds(20))).isFalse();
        assertThat(command(window(0, 86400)).facts()).hasSize(1);
    }
}
