package com.inuappcenter.team_2_project_server.domain.ai.service.rag;

import com.inuappcenter.team_2_project_server.domain.ai.client.FactChatClient;
import com.inuappcenter.team_2_project_server.domain.ai.dto.response.LabKeywordSuggestionResponseDto;
import com.inuappcenter.team_2_project_server.domain.ai.dto.response.LabRecommendationResponseDto;
import com.inuappcenter.team_2_project_server.domain.ai.dto.row.LabCandidateContextRow;
import com.inuappcenter.team_2_project_server.domain.ai.dto.row.LabCandidateRow;
import com.inuappcenter.team_2_project_server.domain.ai.dto.row.LabCategoryRow;
import com.inuappcenter.team_2_project_server.domain.ai.enums.SearchSourceType;
import com.inuappcenter.team_2_project_server.domain.ai.repository.LabSearchDocumentRepository;
import com.inuappcenter.team_2_project_server.domain.ai.service.rag.RecommendationPromptBuilder.CandidateContext;
import com.inuappcenter.team_2_project_server.domain.ai.service.rag.RecommendationPromptBuilder.RecommendationPick;
import com.inuappcenter.team_2_project_server.domain.ai.service.rag.RecommendationPromptBuilder.StudentRequest;
import com.inuappcenter.team_2_project_server.domain.laboratory.entity.Laboratory;
import com.inuappcenter.team_2_project_server.domain.laboratory.repository.LaboratoryRepository;
import com.inuappcenter.team_2_project_server.global.error.ex.ErrorCode;
import com.inuappcenter.team_2_project_server.global.error.ex.MyException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 연구실 추천 (RAG)
 * 0. (키워드 추천) 관심사 글로 후보 연구실을 찾고, 그 연구실들의 연구분야 카테고리를 키워드로 돌려준다. {@link #suggestKeywords}
 * 1. 관심사 글 + 고른 키워드로 검색 문장을 만들어 임베딩한다.
 * 2. 검색: 질문 벡터와 가까운 연구실 후보를 찾는다. (프로필 + 논문 유사도, {@link LabSearchDocumentRepository#findCandidates})
 *    벡터 검색은 질문과 멀어도 항상 후보를 돌려주므로, 연구와 관계없는 입력이면 여기서 멈춘다. {@link #isResearchRelated}
 * 3. 선택: 후보들의 프로필과 관련 논문을 LLM에 주고, 질문에 맞는 연구실을 최대 3개 고르게 한다.
 * 4. LLM이 고른 id가 후보 안에 있는지 검증하고(없는 연구실을 지어내지 못하게), 연구실 정보는 DB에서 채운다.
 * <p>
 * 외부 API(임베딩, LLM) 호출 동안 DB 연결을 잡고 있지 않도록 메서드 전체를 트랜잭션으로 묶지 않는다.
 * DB 조회는 각 리포지토리 호출 단위의 읽기 트랜잭션으로 처리된다.
 */
@Slf4j
@Service
public class LabRecommendationService {

    // LLM에 넘길 후보 연구실 수. 평가셋에서 후보 20개 안에 핵심 정답이 들어온 비율이 99%였다
    static final int CANDIDATE_COUNT = 20;
    // 후보마다 프롬프트에 붙일 관련 논문 수
    static final int PAPERS_PER_CANDIDATE = 3;
    // 검색 점수 = 프로필 유사도 70% + 가까운 논문 3편 평균 유사도 30% (평가셋에서 가장 좋았던 조합)
    static final double PROFILE_WEIGHT = 0.7;
    static final int PAPER_TOP_N = 3;
    // 최종 추천 최대 개수
    static final int MAX_RECOMMENDATIONS = 3;
    // 키워드 추천: 카테고리를 모을 후보 연구실 수. 너무 많으면 질문과 먼 연구실의 카테고리까지 섞인다
    static final int KEYWORD_CANDIDATE_COUNT = 10;
    // 키워드 추천 최대 개수
    static final int MAX_KEYWORDS = 5;
    // 연구와 관계없는 입력 판별: 1위 후보 점수가 이 값 이상이면 키워드에 안 걸려도 관련 있는 입력으로 본다.
    // 평가셋 + 짧은 키워드 114개는 키워드 또는 이 점수로 모두 통과하고, 엉뚱한 입력 24개 중 21개가 걸러졌다 ("된장찌개" 0.239)
    static final double MIN_RELEVANCE_SCORE = 0.30;

    private final LabSearchDocumentRepository labSearchDocumentRepository;
    private final LaboratoryRepository laboratoryRepository;
    private final FactChatClient factChatClient;
    private final RecommendationPromptBuilder promptBuilder;
    private final String embeddingModel;
    private final String chatModel;

    public LabRecommendationService(
            LabSearchDocumentRepository labSearchDocumentRepository,
            LaboratoryRepository laboratoryRepository,
            FactChatClient factChatClient,
            RecommendationPromptBuilder promptBuilder,
            @Value("${ai.recommendation.embedding-model}") String embeddingModel,
            @Value("${ai.recommendation.chat-model}") String chatModel
    ) {
        this.labSearchDocumentRepository = labSearchDocumentRepository;
        this.laboratoryRepository = laboratoryRepository;
        this.factChatClient = factChatClient;
        this.promptBuilder = promptBuilder;
        this.embeddingModel = embeddingModel;
        this.chatModel = chatModel;
    }

    // pgvector에 넘길 벡터 문자열: '[0.1,0.2,...]'
    static String toVectorLiteral(float[] vector) {
        StringJoiner joiner = new StringJoiner(",", "[", "]");
        for (float value : vector) {
            joiner.add(Float.toString(value));
        }
        return joiner.toString();
    }

    // 검색(임베딩)용 문장. 벡터 검색은 JSON보다 자연스러운 문장일 때 정확하므로 LLM에 넘기는 JSON과 따로 만든다
    static String toSearchText(StudentRequest request) {
        if (request.keywords().isEmpty()) {
            return request.interest();
        }
        return request.interest() + "\n관심 분야: " + String.join(", ", request.keywords());
    }

    // 앞뒤 공백 제거, 빈 값과 중복 제거
    private static StudentRequest normalize(String interest, List<String> keywords) {
        List<String> normalizedKeywords = keywords == null ? List.of() : keywords.stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(keyword -> !keyword.isEmpty())
                .distinct()
                .toList();
        return new StudentRequest(interest.strip(), normalizedKeywords);
    }

    /**
     * 키워드 추천: 관심사 글과 가까운 후보 연구실들이 가진 연구분야 카테고리를 최대 5개 돌려준다.
     * 순서: 카테고리마다 그 카테고리를 가진 후보 연구실의 순위 점수 1/(순위+1)을 더해 큰 순 -> 같으면 이름 순.
     * 1위 연구실 카테고리가 가장 앞에 오고, 여러 상위 연구실이 함께 가진 카테고리도 앞쪽에 남는다.
     * (가진 연구실 수만 세면 질문과 먼 하위 후보들이 공통으로 가진 카테고리가 앞에 오는 문제가 있었다. 평가셋에서 1위 키워드 적중 0.66 -> 0.85)
     * 실제 후보 연구실의 카테고리만 나오므로, 어떤 키워드를 골라도 추천할 연구실이 있다.
     * 연구와 관계없는 입력이면 빈 목록을 돌려준다.
     */
    public LabKeywordSuggestionResponseDto suggestKeywords(String interest) {
        String text = interest.strip();
        String queryVector = embed(text);

        List<LabCandidateRow> candidates = labSearchDocumentRepository
                .findCandidates(queryVector, PROFILE_WEIGHT, PAPER_TOP_N, KEYWORD_CANDIDATE_COUNT);
        if (candidates.isEmpty()) {
            // 키워드는 없어도 직접 입력으로 진행할 수 있으므로 오류 대신 빈 목록
            log.warn("키워드 추천 후보 연구실이 없음. 검색 문서 인덱싱이 되어 있는지 확인 필요");
            return new LabKeywordSuggestionResponseDto(List.of());
        }
        if (!isResearchRelated(text, candidates)) {
            return new LabKeywordSuggestionResponseDto(List.of());
        }
        List<Long> candidateIds = candidates.stream().map(LabCandidateRow::getLaboratoryId).toList();

        Map<Long, Integer> rankOf = new HashMap<>();
        for (int rank = 0; rank < candidateIds.size(); rank++) {
            rankOf.put(candidateIds.get(rank), rank);
        }
        Map<String, Double> score = new HashMap<>();
        for (LabCategoryRow row : labSearchDocumentRepository.findCategoriesOfLaboratories(candidateIds)) {
            if (row.getCategoryName() == null) {
                continue;
            }
            score.merge(row.getCategoryName(), 1.0 / (rankOf.get(row.getLaboratoryId()) + 1), Double::sum);
        }

        List<String> keywords = score.keySet().stream()
                .sorted(Comparator.<String>comparingDouble(score::get).reversed()
                        .thenComparing(Comparator.naturalOrder()))
                .limit(MAX_KEYWORDS)
                .toList();
        return new LabKeywordSuggestionResponseDto(keywords);
    }

    public LabRecommendationResponseDto recommend(String interest, List<String> keywords) {
        StudentRequest request = normalize(interest, keywords);

        // 1. 검색 문장 임베딩. 실패하면 검색 자체를 할 수 없으므로 오류 응답
        String queryVector = embed(toSearchText(request));

        // 2. 검색: 후보 연구실
        List<LabCandidateRow> candidates = labSearchDocumentRepository
                .findCandidates(queryVector, PROFILE_WEIGHT, PAPER_TOP_N, CANDIDATE_COUNT);
        if (candidates.isEmpty()) {
            // 검색 문서가 아직 만들어지지 않은 상태 (인덱싱 전)
            log.error("연구실 추천 후보가 없음. 검색 문서 인덱싱이 되어 있는지 확인 필요");
            throw new MyException(ErrorCode.RECOMMENDATION_UNAVAILABLE);
        }
        // 연구와 관계없는 입력이면 LLM을 부르지 않고 맞는 연구실 없음으로 응답
        String relevanceText = request.interest() + " " + String.join(" ", request.keywords());
        if (!isResearchRelated(relevanceText, candidates)) {
            return new LabRecommendationResponseDto(true, List.of());
        }
        List<Long> candidateIds = candidates.stream().map(LabCandidateRow::getLaboratoryId).toList();

        // 3. 선택: LLM이 후보 중 최대 3개를 고른다. 실패하면 검색 순위 상위 3개로 대체 (추천 이유 없음)
        Map<Long, CandidateContext> contexts = loadContexts(queryVector, candidateIds);
        String userMessage = promptBuilder.buildUserMessage(request, candidateIds, contexts);
        List<RecommendationPick> picks = factChatClient.chat(chatModel, RecommendationPromptBuilder.SYSTEM_PROMPT, userMessage)
                .flatMap(promptBuilder::parse)
                .map(selected -> keepCandidatesOnly(selected, candidateIds))
                .orElse(null);

        boolean fallback = picks == null;
        if (fallback) {
            log.warn("LLM 연구실 선택 실패, 검색 순위로 대체");
            picks = candidateIds.stream()
                    .limit(MAX_RECOMMENDATIONS)
                    .map(laboratoryId -> new RecommendationPick(laboratoryId, null))
                    .toList();
        }

        // 4. 연구실 정보는 LLM 답이 아니라 DB에서 채운다
        Map<Long, Laboratory> laboratories = laboratoryRepository
                .findWithProfessorByIdIn(picks.stream().map(RecommendationPick::laboratoryId).toList()).stream()
                .collect(Collectors.toMap(Laboratory::getId, Function.identity()));
        List<LabRecommendationResponseDto.Item> items = picks.stream()
                .filter(pick -> laboratories.containsKey(pick.laboratoryId()))
                .map(pick -> LabRecommendationResponseDto.Item.of(laboratories.get(pick.laboratoryId()), pick.reason()))
                .toList();

        return new LabRecommendationResponseDto(!fallback && items.isEmpty(), items);
    }

    /**
     * 연구와 관계있는 입력인지: 1위 후보 점수가 기준 이상이거나, 입력에 우리 연구분야 키워드/카테고리가 들어 있으면 관계있다고 본다.
     * 점수만으로는 짧은 정상 입력("나노" 0.234)과 엉뚱한 입력("된장찌개" 0.239)이 겹치고,
     * 키워드만으로는 DB에 없는 표현("코로나 바이러스 감염")을 놓치므로 둘을 함께 쓴다.
     * 점수로 통과하면 키워드는 조회하지 않는다.
     */
    private boolean isResearchRelated(String text, List<LabCandidateRow> candidates) {
        Double topScore = candidates.getFirst().getScore();
        if (topScore != null && topScore >= MIN_RELEVANCE_SCORE) {
            return true;
        }
        boolean related = ResearchTermMatcher.matchesAny(text, labSearchDocumentRepository.findResearchTerms());
        if (!related) {
            log.info("연구와 관계없는 입력으로 판단 (topScore={})", topScore);
        }
        return related;
    }

    // 문장을 임베딩해 pgvector 문자열로. 실패하면 검색 자체를 할 수 없으므로 오류 응답
    private String embed(String text) {
        float[] vector = factChatClient.embed(embeddingModel, List.of(text))
                .map(List::getFirst)
                .orElseThrow(() -> new MyException(ErrorCode.RECOMMENDATION_UNAVAILABLE));
        return toVectorLiteral(vector);
    }

    // 연구실마다 프로필 1개와 질문과 가까운 논문 몇 개
    private Map<Long, CandidateContext> loadContexts(String queryVector, List<Long> candidateIds) {
        Map<Long, String> profiles = new HashMap<>();
        Map<Long, List<String>> papers = new HashMap<>();
        for (LabCandidateContextRow row : labSearchDocumentRepository.findCandidateContexts(queryVector, candidateIds, PAPERS_PER_CANDIDATE)) {
            if (SearchSourceType.PROFILE.name().equals(row.getSourceType())) {
                profiles.put(row.getLaboratoryId(), row.getContent());
            } else {
                papers.computeIfAbsent(row.getLaboratoryId(), id -> new ArrayList<>()).add(row.getContent());
            }
        }

        Map<Long, CandidateContext> contexts = new HashMap<>();
        for (Long laboratoryId : candidateIds) {
            contexts.put(laboratoryId, new CandidateContext(profiles.get(laboratoryId), papers.getOrDefault(laboratoryId, List.of())));
        }
        return contexts;
    }

    // LLM이 후보에 없는 연구실을 지어냈으면 버리고, 중복을 빼고 최대 3개만 남긴다
    private List<RecommendationPick> keepCandidatesOnly(List<RecommendationPick> selected, List<Long> candidateIds) {
        Set<Long> candidates = new HashSet<>(candidateIds);
        Set<Long> seen = new HashSet<>();
        List<RecommendationPick> valid = new ArrayList<>();
        for (RecommendationPick pick : selected) {
            if (!candidates.contains(pick.laboratoryId())) {
                log.warn("LLM이 후보에 없는 연구실을 추천해서 제외함 (laboratoryId={})", pick.laboratoryId());
                continue;
            }
            if (seen.add(pick.laboratoryId()) && valid.size() < MAX_RECOMMENDATIONS) {
                valid.add(pick);
            }
        }
        return valid;
    }
}
