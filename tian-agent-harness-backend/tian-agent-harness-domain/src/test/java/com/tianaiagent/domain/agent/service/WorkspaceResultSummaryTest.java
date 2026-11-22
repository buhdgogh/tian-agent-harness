package com.tianaiagent.domain.agent.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.tianaiagent.domain.agent.service.LocalWorkspaceReads.Action;
import static com.tianaiagent.domain.agent.service.LocalWorkspaceReads.Role;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class WorkspaceResultSummaryTest {
    @Test
    void abbreviatesSequencesAndOrdinaryLogsWithoutChangingEvidence() {
        for (String prefix : List.of("", "processed file-")) {
            String raw = IntStream.rangeClosed(1, 100).mapToObj(n -> prefix + n).collect(Collectors.joining("\n"));
            var receipt = test("python report.py", true, 0, raw);
            String summary = DesktopWorkspaceAgent.testSummary(mock(AgentRunAudit.Run.class), List.of(receipt));
            assertTrue(summary.contains("测试通过"));
            assertTrue(summary.contains(prefix + "1\n…（省略 98 行）\n" + prefix + "100"));
            assertFalse(summary.contains(prefix + "50\n"));
            assertEquals(raw, receipt.output());
        }
    }

    @Test
    void keepsFailuresVisibleEvenAfterManySuccessfulCommands() {
        var receipts = new ArrayList<LocalWorkspaceReads.Receipt>();
        for (int n = 0; n < 8; n++) receipts.add(test("success-" + n, true, 0, "ok"));
        receipts.add(test("python broken.py", false, 1,
                "loading\nprogress\nValueError: invalid field\ncleanup\nfinished"));
        String summary = DesktopWorkspaceAgent.testSummary(mock(AgentRunAudit.Run.class), receipts);
        assertTrue(summary.contains("通过 8/9 项测试"));
        assertTrue(summary.contains("python broken.py（退出码 1）"));
        assertTrue(summary.contains("ValueError: invalid field"));
        assertFalse(summary.contains("loading"));
        assertTrue(summary.contains("其余 6 项见执行详情"));
    }

    @Test
    void doesNotClaimMissingOrFailedTestsPassed() {
        var root = mock(AgentRunAudit.Run.class);
        assertEquals("本轮未执行测试。", DesktopWorkspaceAgent.testSummary(root, List.of()));
        String missing = DesktopWorkspaceAgent.testSummary(root, List.of(test("python app.py", true, null, "")));
        assertTrue(missing.contains("通过 0/1 项测试"));
        assertTrue(missing.contains("未取得退出码"));
    }

    @Test
    void boundsLongSingleLinesAndPreservesUnicodeAndTail() {
        String raw = "🙂".repeat(1000) + "THE_END";
        String preview = WorkspaceResultSummary.output(raw, false);
        assertTrue(preview.endsWith("THE_END"));
        assertEquals(101, preview.codePointCount(0, preview.length()));
        assertFalse(preview.contains("\uFFFD"));
        assertEquals("Hello, World!", WorkspaceResultSummary.output("Hello, World!\n", false));
        assertEquals("", WorkspaceResultSummary.output(null, false));
    }

    @Test
    void reportsChangedBehaviorWithoutDumpingSourceOrAllPaths() {
        var receipts = IntStream.rangeClosed(1, 25).mapToObj(n -> new LocalWorkspaceReads.Receipt(
                Role.EDIT, Action.WRITE, "file-" + n + ".py", true, null, null, null)).toList();
        String summary = DesktopWorkspaceAgent.editSummary(receipts, "", "已增加批量数据处理。\n```python\nprint('source')\n```\n验证由测试阶段确认。");
        assertTrue(summary.contains("批量数据处理"));
        assertTrue(summary.contains("等 25 个文件"));
        assertFalse(summary.contains("print('source')"));
        assertFalse(summary.contains("file-25.py"));
        assertEquals("本轮没有写入文件。", DesktopWorkspaceAgent.editSummary(List.of(), "", "已修改"));
    }

    private static LocalWorkspaceReads.Receipt test(String command, boolean ok, Integer exit, String output) {
        return new LocalWorkspaceReads.Receipt(Role.TEST, Action.TEST, "", ok, exit, command, output);
    }
}
