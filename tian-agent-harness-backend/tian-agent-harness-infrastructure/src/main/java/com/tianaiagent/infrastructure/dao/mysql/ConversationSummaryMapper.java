package com.tianaiagent.infrastructure.dao.mysql;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tianaiagent.infrastructure.dao.po.ConversationSummaryRow;
import org.apache.ibatis.annotations.Insert;

public interface ConversationSummaryMapper extends BaseMapper<ConversationSummaryRow> {
    @Insert("""
            INSERT INTO agent_memory_summary(memory_key,summary_text,facts_json,source_message_count,updated_at)
            VALUES (#{memoryKey},#{summaryText},#{factsJson},#{sourceMessageCount},#{updatedAt})
            ON DUPLICATE KEY UPDATE summary_text=VALUES(summary_text), facts_json=VALUES(facts_json),
                source_message_count=VALUES(source_message_count), updated_at=VALUES(updated_at)
            """)
    int save(ConversationSummaryRow summary);
}
