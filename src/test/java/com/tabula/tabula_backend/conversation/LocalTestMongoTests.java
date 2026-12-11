package com.tabula.tabula_backend.conversation;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.tabula.tabula_backend.conversation.dto.LocalTestDtos.Message;
import com.tabula.tabula_backend.conversation.repository.MongoLocalTestMessageStore;
import com.tabula.tabula_backend.conversation.service.ConversationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.UUID;
import static com.mongodb.client.model.Filters.eq;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfSystemProperty(named = "tabula.local-test.mongo.verify", matches = "true")
class LocalTestMongoTests {
    @Test void savesOrdersAndRejectsConflictingReplays() {
        String conversation = UUID.randomUUID().toString();
        String portfolio = UUID.randomUUID().toString();
        try (MongoClient client = MongoClients.create("mongodb://localhost:27017")) {
            @SuppressWarnings("unchecked") ObjectProvider<MongoClient> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(client);
            var store = new MongoLocalTestMessageStore(provider, "tabula_local_test_verification", JsonMapper.builder().build());
            var first = new Message(UUID.randomUUID(), 1, "user", "Olá", null, null);
            var second = new Message(UUID.randomUUID(), 2, "bot", "Olá!", "node", List.of());
            try {
                store.put(portfolio, conversation, first);
                store.put(portfolio, conversation, first);
                store.put(portfolio, conversation, second);
                assertThat(store.list(portfolio, conversation)).containsExactly(first, second);
                var conflicting = new Message(first.id(), 1, "user", "Alterado", null, null);
                assertThatThrownBy(() -> store.put(portfolio, conversation, conflicting)).isInstanceOf(ConversationException.class);
                var duplicateSequence = new Message(UUID.randomUUID(), 1, "user", "Outro", null, null);
                assertThatThrownBy(() -> store.put(portfolio, conversation, duplicateSequence)).isInstanceOf(ConversationException.class);
                assertThat(store.list("outro-portfolio", conversation)).isEmpty();
            } finally {
                client.getDatabase("tabula_local_test_verification").getCollection("local_test_messages").deleteMany(eq("conversationId", conversation));
            }
        }
    }
}
