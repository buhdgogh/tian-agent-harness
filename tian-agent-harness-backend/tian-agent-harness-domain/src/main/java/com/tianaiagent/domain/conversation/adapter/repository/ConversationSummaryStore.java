package com.tianaiagent.domain.conversation.adapter.repository;

import java.util.List;
import java.util.Optional;

/** Durable per-conversation summaries. Semantic retrieval is maintained separately. */
public interface ConversationSummaryStore {
    Optional<Summary> find(String memoryKey);
    void save(Summary summary);
    int delete(String memoryKey);

    record Summary(String memoryKey, String summary, List<String> confirmedFacts,
                   int sourceMessageCount, String updatedAt) {}
}
