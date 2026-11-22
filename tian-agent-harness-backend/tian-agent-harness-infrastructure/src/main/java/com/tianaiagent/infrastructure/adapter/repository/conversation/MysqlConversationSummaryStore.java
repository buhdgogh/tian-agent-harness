package com.tianaiagent.infrastructure.adapter.repository.conversation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.conversation.adapter.repository.ConversationSummaryStore;
import com.tianaiagent.infrastructure.adapter.repository.MysqlWorkspaceDatabase;
import com.tianaiagent.infrastructure.dao.mysql.ConversationSummaryMapper;
import com.tianaiagent.infrastructure.dao.po.ConversationSummaryRow;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
@ConditionalOnProperty(name = "agent.persistence.mysql.enabled", havingValue = "true")
public class MysqlConversationSummaryStore implements ConversationSummaryStore {
    private final ConversationSummaryMapper rows;
    private final ObjectMapper json;

    public MysqlConversationSummaryStore(MysqlWorkspaceDatabase database, ObjectMapper json) {
        this.rows = database.mapper(ConversationSummaryMapper.class);
        this.json = json;
    }

    @Override public Optional<Summary> find(String memoryKey) {
        return Optional.ofNullable(rows.selectById(memoryKey)).map(row -> {
            try {
                List<String> facts = json.readValue(row.factsJson(), new TypeReference<>() {});
                return new Summary(memoryKey, row.summaryText(), facts, row.sourceMessageCount(), row.updatedAt());
            } catch (JsonProcessingException error) { throw new IllegalStateException("读取会话摘要失败", error); }
        });
    }

    @Override public void save(Summary summary) {
        try {
            rows.save(new ConversationSummaryRow(summary.memoryKey(), summary.summary(),
                    json.writeValueAsString(summary.confirmedFacts()), summary.sourceMessageCount(), summary.updatedAt()));
        } catch (JsonProcessingException error) { throw new IllegalStateException("保存会话摘要失败", error); }
    }

    @Override public int delete(String memoryKey) { return rows.deleteById(memoryKey); }
}
