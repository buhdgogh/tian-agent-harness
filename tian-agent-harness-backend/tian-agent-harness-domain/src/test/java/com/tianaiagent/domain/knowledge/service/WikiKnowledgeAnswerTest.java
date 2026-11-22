package com.tianaiagent.domain.knowledge.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.knowledge.adapter.port.AnswerModel;
import com.tianaiagent.domain.knowledge.adapter.port.KnowledgeIndex;
import com.tianaiagent.domain.knowledge.adapter.port.WikiStore;
import com.tianaiagent.domain.knowledge.adapter.repository.KnowledgeRepository;
import com.tianaiagent.domain.knowledge.model.entity.KnowledgeSpace;
import com.tianaiagent.domain.knowledge.model.entity.WikiSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class WikiKnowledgeAnswerTest {
    private static final String SPACE = "0123456789abcdef0123456789abcdef";
    private static final String QUESTION = "北辰项目交付日期";
    private final KnowledgeRepository repository = mock(KnowledgeRepository.class);
    private final IndexService index = mock(IndexService.class);
    private final WikiStore store = mock(WikiStore.class);
    private final AnswerModel model = mock(AnswerModel.class);
    private final WikiGraphService wiki = new WikiGraphService(repository, index, store, model, new ObjectMapper(),
            null, Runnable::run, 1);
    private final KnowledgeAnswerService answers = new KnowledgeAnswerService(index, model,
            new EvidenceAssessmentService(0.15, 0.35, 1), wiki);

    @BeforeEach
    void prepare() {
        when(index.space(SPACE)).thenReturn(new KnowledgeSpace(SPACE, "北辰", false));
        var page = new WikiSnapshot.Page("delivery", WikiSnapshot.Kind.CONCEPTS, "北辰项目交付日期",
                "北辰项目于 6 月 3 日交付。", List.of("doc-1"), List.of());
        when(store.load(SPACE)).thenReturn(Optional.of(new WikiSnapshot("version-1", "", Map.of("doc-1", "r1"),
                List.of(page), null)));
        sources("r1");
        when(index.retrieve(SPACE, QUESTION, 8)).thenReturn(new KnowledgeIndex.Retrieval(QUESTION, List.of(),
                "hybrid-sqlite-keyword-mmr", 8, 8, "java-mmr", List.of(QUESTION)));
    }

    @Test
    void citesWikiAndKeepsOriginalDocumentReference() {
        linkedPages();
        when(model.generate(anyString(), anyString())).thenReturn(Optional.of("{\"answer\":\"6 月 3 日 [1]\"}"));

        var result = answers.queryWithSources(SPACE, QUESTION, 8);

        assertThat(result.retrievalMode()).isEqualTo("wiki");
        assertThat(result.sources().getFirst().documentId()).isEqualTo("doc-1");
        assertThat(result.sources().getFirst().metadata()).containsEntry("wiki_page_id", "delivery");
        verify(model).generate(anyString(), anyString());
        verify(index, never()).retrieve(anyString(), anyString(), anyInt());
    }

    @Test
    void expandsOutgoingAndIncomingLinksOnTheSecondAttempt() throws Exception {
        linkedPages();
        when(model.generate(anyString(), anyString())).thenReturn(Optional.of("{\"answer\":\"\"}"),
                Optional.of("{\"answer\":\"6 月 3 日 [1]，由罗工负责 [2]，韩工审批 [3]\"}"));

        var result = answers.queryWithSources(SPACE, QUESTION, 8);

        assertThat(result.retrievalMode()).isEqualTo("wiki");
        assertThat(result.sources()).extracting(KnowledgeIndex.Evidence::documentId)
                .containsExactly("doc-1", "doc-2", "doc-3");
        var input = ArgumentCaptor.forClass(String.class);
        verify(model, times(2)).generate(anyString(), input.capture());
        var json = new ObjectMapper();
        assertThat(json.readTree(input.getAllValues().get(0)).path("pages").findValuesAsText("title"))
                .containsExactly("北辰项目交付日期");
        assertThat(json.readTree(input.getAllValues().get(1)).path("pages").findValuesAsText("title"))
                .containsExactly("北辰项目交付日期", "责任人名单", "审批清单");
        verify(index, never()).retrieve(anyString(), anyString(), anyInt());
    }

    @Test
    void fallsBackToRagAfterOneHopRemainsInsufficient() {
        linkedPages();
        when(model.generate(anyString(), anyString())).thenReturn(Optional.of("{\"answer\":\"\"}"));

        assertThat(answers.queryWithSources(SPACE, QUESTION, 8).retrievalMode()).contains("sqlite");

        verify(model, times(2)).generate(anyString(), anyString());
        verify(index).retrieve(SPACE, QUESTION, 8);
    }

    @Test
    void fallsBackToRagWhenWikiCannotAnswerOrCitesAnUnknownPage() {
        when(model.generate(anyString(), anyString())).thenReturn(Optional.of("{\"answer\":\"\"}"),
                Optional.of("{\"answer\":\"6 月 3 日 [99]\"}"));

        assertThat(answers.queryWithSources(SPACE, QUESTION, 8).evidenceLevel()).isEqualTo("NO_RELEVANT_EVIDENCE");
        assertThat(answers.queryWithSources(SPACE, QUESTION, 8).retrievalMode()).contains("sqlite");
        verify(index, times(2)).retrieve(SPACE, QUESTION, 8);
    }

    @Test
    void fallsBackWhenOriginalDocumentHasChanged() {
        sources("r2");

        assertThat(answers.queryWithSources(SPACE, QUESTION, 8).retrievalMode()).contains("sqlite");
        verifyNoInteractions(model);
    }

    private void sources(String revision) {
        when(repository.wikiSources(eq(SPACE), anyInt())).thenReturn(List.of(
                new KnowledgeRepository.WikiSource("doc-1", "交付计划", revision, Map.of())));
    }

    private void linkedPages() {
        var pages = List.of(
                new WikiSnapshot.Page("delivery", WikiSnapshot.Kind.CONCEPTS, "北辰项目交付日期", "6 月 3 日。",
                        List.of("doc-1"), List.of("staff", "missing")),
                new WikiSnapshot.Page("staff", WikiSnapshot.Kind.ENTITIES, "责任人名单", "罗工负责。",
                        List.of("doc-2"), List.of("delivery", "two-hops")),
                new WikiSnapshot.Page("approval", WikiSnapshot.Kind.CONCEPTS, "审批清单", "韩工审批。",
                        List.of("doc-3"), List.of("delivery")),
                new WikiSnapshot.Page("two-hops", WikiSnapshot.Kind.CONCEPTS, "后续说明", "仅能两跳到达。",
                        List.of("doc-3"), List.of()));
        var revisions = Map.of("doc-1", "r1", "doc-2", "r1", "doc-3", "r1");
        when(store.load(SPACE)).thenReturn(Optional.of(new WikiSnapshot("version-2", "", revisions, pages, null)));
        when(repository.wikiSources(eq(SPACE), anyInt())).thenReturn(revisions.keySet().stream()
                .map(id -> new KnowledgeRepository.WikiSource(id, id, "r1", Map.of())).toList());
    }
}
