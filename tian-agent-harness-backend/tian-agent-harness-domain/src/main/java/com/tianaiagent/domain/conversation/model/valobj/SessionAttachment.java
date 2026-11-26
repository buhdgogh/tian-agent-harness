package com.tianaiagent.domain.conversation.model.valobj;

/** Session-only metadata. Storage paths and parsed contents are never returned by the list API. */
public record SessionAttachment(String id, String fileName, long size, String status,
                                int textLength, String error, String createdAt) {
    public SessionAttachment parsed(String text) {
        return new SessionAttachment(id, fileName, size, "READY", text.length(), null, createdAt);
    }
    public SessionAttachment failed(String reason) {
        return new SessionAttachment(id, fileName, size, "FAILED", 0, reason, createdAt);
    }
}
