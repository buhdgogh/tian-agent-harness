package com.tianaiagent.domain.agent.service;

import java.util.List;
import java.util.regex.Pattern;

/** Presentation only: tool responses and verification inputs retain their original output. */
final class WorkspaceResultSummary {
    private static final Pattern DIAGNOSTIC = Pattern.compile(
            "(?i)error|exception|failed|fatal|失败|错误|超时");

    private WorkspaceResultSummary() {}

    static String output(String output, boolean failed) {
        if (output == null || output.isBlank()) return "";
        List<String> lines = output.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        if (lines.isEmpty()) return "";
        int first = 0;
        if (failed) {
            // Prefer a diagnostic over progress logs, including when more logs follow the error.
            for (int i = 0; i < lines.size(); i++) {
                if (DIAGNOSTIC.matcher(lines.get(i)).find()) first = i;
            }
        }
        String preview = compact(lines.get(first), 100);
        int last = lines.size() - 1;
        if (first < last) {
            preview += (last - first > 1 ? "\n…（省略 " + (last - first - 1) + " 行）\n" : "\n")
                    + compact(lines.get(last), 100);
        }
        if (first > 0) preview = "…（省略前 " + first + " 行）\n" + preview;
        return preview;
    }

    static String narrative(String text) {
        if (text == null || text.isBlank()) return "";
        // Source code belongs in files, not in the completion summary.
        String prose = text.replaceAll("(?s)```.*?(?:```|$)", "").strip();
        return compact(prose.lines().limit(3).collect(java.util.stream.Collectors.joining("\n")), 360);
    }

    static String paths(List<String> paths) {
        String preview = paths.stream().limit(6).map(path -> compact(path, 100))
                .collect(java.util.stream.Collectors.joining("、"));
        return paths.size() > 6 ? preview + "等 " + paths.size() + " 个文件" : preview;
    }

    static String compact(String text, int limit) {
        int length = text.codePointCount(0, text.length());
        if (length <= limit) return text;
        int head = limit * 2 / 3;
        return text.substring(0, text.offsetByCodePoints(0, head)) + "…"
                + text.substring(text.offsetByCodePoints(0, length - (limit - head)));
    }
}
