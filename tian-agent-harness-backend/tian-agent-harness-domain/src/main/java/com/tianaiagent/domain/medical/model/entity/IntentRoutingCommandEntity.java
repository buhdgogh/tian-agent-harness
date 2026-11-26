package com.tianaiagent.domain.medical.model.entity;

import org.springframework.ai.chat.messages.Message;
import java.util.List;

/** 单次意图识别命令，携带当前会话的输入。 */
public record IntentRoutingCommandEntity(String message, List<Message> history, boolean medical) {}
