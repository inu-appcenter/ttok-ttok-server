package com.inuappcenter.team_2_project_server.ai;

import com.inuappcenter.team_2_project_server.domain.ai.service.rag.ResearchTermMatcher;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ResearchTermMatcherTest {

    private static final List<String> TERMS = Arrays.asList(
            "연료전지", "나노소재", "Machine Learning", "분석화학", "빅데이터분석", "암", "웹", null
    );

    @Test
    void matches_when_text_contains_term() {
        assertThat(ResearchTermMatcher.matchesAny("수소 연료전지 연구하는 연구실", TERMS)).isTrue();
    }

    @Test
    void matches_when_word_in_text_is_part_of_term() {
        assertThat(ResearchTermMatcher.matchesAny("나노", TERMS)).isTrue();
    }

    @Test
    void ignores_whitespace_and_case() {
        assertThat(ResearchTermMatcher.matchesAny("machinelearning 공부", TERMS)).isTrue();
        assertThat(ResearchTermMatcher.matchesAny("연료 전지", TERMS)).isTrue();
    }

    @Test
    void does_not_match_unrelated_text() {
        assertThat(ResearchTermMatcher.matchesAny("된장찌개", TERMS)).isFalse();
    }

    @Test
    void does_not_match_by_common_word_only() {
        // "분석"은 분석화학, 빅데이터분석에 들어 있지만 흔한 단어라 걸리지 않는다
        assertThat(ResearchTermMatcher.matchesAny("맛있는 음식 분석", TERMS)).isFalse();
    }

    @Test
    void does_not_match_by_one_letter_term() {
        // 한 글자 키워드("암", "웹")는 다른 단어 안에 흔히 들어 있어 쓰지 않는다
        assertThat(ResearchTermMatcher.matchesAny("암기 잘하는 법", TERMS)).isFalse();
        assertThat(ResearchTermMatcher.matchesAny("웹툰 보기", TERMS)).isFalse();
    }

    @Test
    void does_not_match_when_no_terms() {
        assertThat(ResearchTermMatcher.matchesAny("수소 연료전지", List.of())).isFalse();
    }
}
