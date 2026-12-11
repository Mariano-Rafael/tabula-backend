package com.tabula.tabula_backend.conversation.repository;

import com.tabula.tabula_backend.conversation.dto.LocalTestDtos.Message;
import java.util.List;

public interface LocalTestMessageStore {
    void put(String portfolioId, String conversationId, Message message);
    List<Message> list(String portfolioId, String conversationId);
}
