package com.tianaiagent.infrastructure.dao.po;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("agent_memory_summary")
public record ConversationSummaryRow(@TableId(type = IdType.INPUT) String memoryKey, String summaryText,
                                     String factsJson, int sourceMessageCount, String updatedAt) {}
