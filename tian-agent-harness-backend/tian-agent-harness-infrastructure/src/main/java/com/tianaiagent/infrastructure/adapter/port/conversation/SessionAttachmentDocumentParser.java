package com.tianaiagent.infrastructure.adapter.port.conversation;

import com.tianaiagent.domain.agent.model.valobj.PersonalTool;
import com.tianaiagent.domain.agent.service.ToolCredentialService;
import com.tianaiagent.domain.conversation.adapter.port.SessionAttachmentParser;
import com.tianaiagent.domain.knowledge.adapter.port.DocumentSource.LoadedSource;
import com.tianaiagent.domain.knowledge.adapter.port.MultimodalDocumentParser;
import com.tianaiagent.domain.knowledge.adapter.port.MultimodalDocumentParser.ParseOptions;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.UUID;

/** Reuses parsing clients only; no knowledge-base files, caches or indexes are written. */
@Slf4j
@RequiredArgsConstructor
public final class SessionAttachmentDocumentParser implements SessionAttachmentParser {
    private final MultimodalDocumentParser mineru;
    private final ToolCredentialService credentials;
    private final SessionAttachmentParser tika;

    @Override
    public String parse(String fileName, byte[] bytes) {
        return parse(null, fileName, bytes);
    }

    @Override
    public String parse(String ownerId, String fileName, byte[] bytes) {
        String reason = "MinerU 未启用或未配置当前账号的 Token";
        if (mineru != null && credentials != null && ownerId != null) {
            try {
                var personal = mineru.withToken(credentials.resolve(ownerId, PersonalTool.MINERU));
                if (personal.isAvailable()) {
                    var options = new ParseOptions(UUID.randomUUID().toString(), "vlm", true, true, true, "ch");
                    String text = personal.parseUpload(new LoadedSource(bytes, fileName, null), options);
                    if (text != null && !text.isBlank() && text.length() <= 2_000_000) return text.strip();
                    reason = text != null && text.length() > 2_000_000 ? "MinerU 正文超过 200 万字符上限" : "MinerU 未返回有效正文";
                }
            } catch (RuntimeException failure) {
                reason = failureReason(failure);
                // Keep tokens, document contents and upstream response bodies out of logs.
                log.warn("{}，回退 Tika", reason);
            }
        }
        try {
            String text = tika.parse(fileName, bytes);
            if (text == null || text.isBlank()) throw new IllegalStateException("Tika 正文为空");
            return text;
        } catch (RuntimeException failure) {
            throw new ParsingException("解析失败：" + reason + "；Tika 也未能提取正文", failure);
        }
    }

    private static String failureReason(RuntimeException failure) {
        String message = failure.getMessage();
        if (message == null || !message.matches("MinerU HTTP \\d{3}")) return "MinerU 解析请求失败，请检查服务或网络";
        return switch (message.substring(message.length() - 3)) {
            case "401" -> "MinerU 鉴权失败（HTTP 401），Token 无效或已过期，请在配置中心更新当前账号的 Token";
            case "403" -> "MinerU 拒绝访问（HTTP 403），请检查当前账号的权限";
            case "429" -> "MinerU 请求受限（HTTP 429），请检查额度或稍后重试";
            default -> "MinerU 服务返回 HTTP " + message.substring(message.length() - 3);
        };
    }
}
