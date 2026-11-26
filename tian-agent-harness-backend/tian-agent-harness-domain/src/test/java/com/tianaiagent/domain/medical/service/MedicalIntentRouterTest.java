package com.tianaiagent.domain.medical.service;


import com.tianaiagent.domain.medical.adapter.port.IMedicalQueryRewritePort;
import org.junit.jupiter.api.Test;
import com.tianaiagent.domain.medical.adapter.port.IIntentClassificationPort;
import com.tianaiagent.domain.medical.model.valobj.IntentClassificationVO;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.medical.service.routing.MedicalIntentRouter;
import com.tianaiagent.domain.medical.service.routing.factory.IntentRoutingRuleFilterFactory;
import com.tianaiagent.domain.medical.service.routing.filter.*;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class MedicalIntentRouterTest {
    @Test void emergencyStopsTheChainBeforeRewriteAndModel() {
        var rewriter = mock(IMedicalQueryRewritePort.class);
        var model = mock(IIntentClassificationPort.class);
        var router = router(new MedicalSafetyService(), rewriter, model);
        assertEquals(List.of("EMERGENCY"), router.route("我正在胸痛", List.of(new UserMessage("之前的问题"))).intentTypes());
        verifyNoInteractions(rewriter);
        verify(model, never()).classify(anyString(), anyList(), anyBoolean());
    }

    @Test void inventoryStopsBeforeKeywordAndModelClassification() {
        var model = mock(IIntentClassificationPort.class);
        var rewriter = mock(IMedicalQueryRewritePort.class);
        var router = router(new MedicalSafetyService(), rewriter, model);
        var route = router.route("当前有哪些 MCP 工具？", List.of(), false);
        assertEquals(List.of("MCP_TOOL_INVENTORY"), route.intentTypes());
        assertEquals("UNASSESSED", route.riskLevel());
        verifyNoInteractions(rewriter);
        verify(model, never()).classify(anyString(), anyList(), anyBoolean());
    }

    @Test void generalRequestsSkipMedicalSafetyAndUseModelLeaf() {
        var safety = mock(MedicalSafetyService.class);
        var model = mock(IIntentClassificationPort.class);
        when(model.classify(anyString(), anyList(), anyBoolean())).thenReturn(response("{\"intentTypes\":[\"OTHER\"],\"confidence\":0.8,\"requiresWorkflow\":false}"));
        var router = router(safety, mock(IMedicalQueryRewritePort.class), model);
        var route = router.route("解释 Java 集合", List.of(), false);
        assertEquals("LLM", route.strategy());
        assertEquals(List.of("OTHER"), route.intentTypes());
        assertFalse(route.requiresWorkflow());
        verifyNoInteractions(safety);
    }

    @Test void modelFailureKeepsRewriteAndMultiIntentFallback() {
        var model = mock(IIntentClassificationPort.class);
        var rewriter = mock(IMedicalQueryRewritePort.class);
        when(rewriter.doQueryRewrite(anyString())).thenReturn("改写后的完整问题");
        when(model.classify(anyString(), anyList(), anyBoolean())).thenThrow(new IllegalStateException("unavailable"));
        var router = router(new MedicalSafetyService(), rewriter, model);
        var route = router.route("总结文档", List.of(new UserMessage("上一个问题")), false);
        assertEquals("KEYWORD_FALLBACK", route.strategy());
        assertEquals("改写后的完整问题", route.standaloneQuestion());
        assertTrue(route.intentTypes().containsAll(List.of("REPORT_GENERATION", "DOCUMENT_PROCESSING")));
        assertTrue(route.requiresWorkflow());
    }

    @Test void rejectsBlankInputBeforeInvokingAnyDownstreamNode() {
        var safety = mock(MedicalSafetyService.class);
        var model = mock(IIntentClassificationPort.class);
        var rewriter = mock(IMedicalQueryRewritePort.class);
        var router = router(safety, rewriter, model);
        assertThrows(IllegalArgumentException.class, () -> router.route(" ", List.of()));
        verifyNoInteractions(safety, rewriter);
        verify(model, never()).classify(anyString(), anyList(), anyBoolean());
    }

    @Test void concurrentInvocationsDoNotShareRiskOrIntentContext() {
        var router = router(new MedicalSafetyService(), mock(IMedicalQueryRewritePort.class), mock(IIntentClassificationPort.class));
        java.util.stream.IntStream.range(0, 100).parallel().forEach(index -> {
            boolean medical = index % 2 == 0;
            var route = router.route(medical ? "药物剂量与禁忌" : "有哪些工具", List.of(), medical);
            assertEquals(medical ? "HIGH" : "UNASSESSED", route.riskLevel());
            assertEquals(List.of(medical ? "MEDICATION" : "TOOL_INVENTORY"), route.intentTypes());
        });
    }

    private IntentClassificationVO response(String json) throws RuntimeException {
        try { return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, IntentClassificationVO.class); }
        catch (com.fasterxml.jackson.core.JsonProcessingException failure) { throw new IllegalArgumentException(failure); }
    }

    private MedicalIntentRouter router(MedicalSafetyService safety, IMedicalQueryRewritePort rewriter,
                                       IIntentClassificationPort classification) {
        return new MedicalIntentRouter(new IntentRoutingRuleFilterFactory(new SafetyAssessmentFilter(safety),
                new ToolInventoryFilter(), new KeywordIntentFilter(),
                new ModelIntentFilter(classification, rewriter)));
    }

    @Test
    void routesHighConfidenceMedicationRequestWithoutLlmFallback() {
        MedicalIntentRouter router = router(new MedicalSafetyService(),
                mock(IMedicalQueryRewritePort.class), mock(IIntentClassificationPort.class));

        IntentRoutingDecisionVO decision = router.route(
                "请查询这个药物的剂量、禁忌和不良反应", List.of());

        assertEquals("KEYWORD", decision.strategy());
        assertEquals(List.of("MEDICATION"), decision.intentTypes());
        assertFalse(decision.requiresWorkflow());
        assertEquals("HIGH", decision.riskLevel());
    }
}
