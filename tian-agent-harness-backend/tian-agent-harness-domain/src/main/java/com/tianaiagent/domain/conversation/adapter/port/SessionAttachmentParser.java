package com.tianaiagent.domain.conversation.adapter.port;

public interface SessionAttachmentParser {
    String parse(String fileName, byte[] bytes);

    default String parse(String ownerId, String fileName, byte[] bytes) {
        return parse(fileName, bytes);
    }

    /** Only a sanitized, user-facing explanation may be passed to this exception. */
    final class ParsingException extends IllegalStateException {
        public ParsingException(String message, Throwable cause) { super(message, cause); }
    }
}
