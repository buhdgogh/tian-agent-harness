package com.tianaiagent.domain.conversation.adapter.repository;

import com.tianaiagent.domain.conversation.model.valobj.SessionAttachment;
import java.util.List;

public interface SessionAttachmentStore {
    SessionAttachment create(String conversationId, String fileName, byte[] bytes, int maximumFiles);
    List<SessionAttachment> list(String conversationId);
    byte[] original(String conversationId, String id);
    String text(String conversationId, String id);
    void complete(String conversationId, SessionAttachment attachment, String text);
    void fail(String conversationId, SessionAttachment attachment, String reason);
    void delete(String conversationId, String id);
    void clear(String conversationId);
    boolean isPrivate(String conversationId);
    void recoverPending();
}
