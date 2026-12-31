package com.inuappcenter.team_2_project_server.domain.ai.service.rag;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 입력에 우리 연구분야 키워드나 카테고리 이름이 들어 있는지 본다. ("된장찌개"처럼 연구와 관계없는 입력을 거르는 데 쓴다)
 * 1. 입력 안에 키워드가 통째로 들어 있으면 걸린다. ("수소 연료전지 연구실" -> 연료전지)
 * 2. 입력의 단어(2글자 이상)가 키워드 안에 들어 있어도 걸린다. ("나노" -> 나노소재)
 * 공백은 무시하고 영문은 대소문자를 구분하지 않는다.
 */
public final class ResearchTermMatcher {

    // 2번 규칙에서 뺄 흔한 단어. 여러 키워드에 들어 있어 "맛있는 음식 분석"도 걸리게 만든다
    private static final Set<String> COMMON_WORDS = Set.of(
            "연구", "연구실", "분석", "시스템", "개발", "설계", "기술", "기반", "응용",
            "공학", "관리", "평가", "이론", "방법", "모델", "처리", "활용"
    );
    // 1번 규칙에서 쓸 키워드 최소 길이. "암", "웹" 같은 한 글자 키워드는 다른 단어 안에 흔히 들어 있다
    private static final int MIN_TERM_LENGTH = 2;
    private static final Pattern WORD = Pattern.compile("[가-힣A-Za-z0-9]{2,}");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private ResearchTermMatcher() {
    }

    public static boolean matchesAny(String text, Collection<String> terms) {
        String normalizedText = normalize(text);
        List<String> normalizedTerms = terms.stream()
                .filter(Objects::nonNull)
                .map(ResearchTermMatcher::normalize)
                .filter(term -> term.length() >= MIN_TERM_LENGTH)
                .toList();

        if (normalizedTerms.stream().anyMatch(normalizedText::contains)) {
            return true;
        }
        Matcher matcher = WORD.matcher(text);
        while (matcher.find()) {
            String word = matcher.group().toLowerCase(Locale.ROOT);
            if (!COMMON_WORDS.contains(word) && normalizedTerms.stream().anyMatch(term -> term.contains(word))) {
                return true;
            }
        }
        return false;
    }

    private static String normalize(String value) {
        return WHITESPACE.matcher(value).replaceAll("").toLowerCase(Locale.ROOT);
    }
}
