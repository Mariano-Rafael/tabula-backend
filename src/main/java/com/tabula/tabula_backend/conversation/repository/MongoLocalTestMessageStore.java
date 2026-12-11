package com.tabula.tabula_backend.conversation.repository;

import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.tabula.tabula_backend.conversation.dto.LocalTestDtos.Message;
import com.tabula.tabula_backend.conversation.service.ConversationException;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Sorts.ascending;

@Repository
public class MongoLocalTestMessageStore implements LocalTestMessageStore {
    private final ObjectProvider<MongoClient> clients;
    private final String database;
    private final ObjectMapper json;
    private volatile boolean indexed;

    public MongoLocalTestMessageStore(ObjectProvider<MongoClient> clients, @Value("${spring.mongodb.database:tabula}") String database, ObjectMapper json) {
        this.clients = clients;
        this.database = database;
        this.json = json;
    }

    private MongoCollection<Document> collection() {
        var client = clients.getIfAvailable();
        if (client == null) throw unavailable();
        var collection = client.getDatabase(database).getCollection("local_test_messages");
        if (!indexed) synchronized (this) {
            if (!indexed) {
                collection.createIndex(Indexes.compoundIndex(Indexes.ascending("conversationId"), Indexes.ascending("sequence")), new IndexOptions().unique(true));
                indexed = true;
            }
        }
        return collection;
    }

    @Override
    public void put(String portfolioId, String conversationId, Message message) {
        String payload = json.writeValueAsString(message);
        var doc = new Document("_id", conversationId + ":" + message.id()).append("portfolioId", portfolioId)
                .append("conversationId", conversationId).append("sequence", message.sequence()).append("payload", payload)
                .append("createdAt", java.time.Instant.now().toString());
        try {
            try {
                collection().insertOne(doc);
            } catch (MongoWriteException ex) {
                if (ex.getError().getCode() != 11000) throw ex;
                var previous = collection().find(eq("_id", doc.getString("_id"))).first();
                if (previous == null || !portfolioId.equals(previous.getString("portfolioId"))
                        || !payload.equals(previous.getString("payload"))) {
                    throw new ConversationException(HttpStatus.CONFLICT, "LOCAL_MESSAGE_CONFLICT", "Mensagem ou sequência já utilizada com outros dados.");
                }
            }
        } catch (MongoException ex) { throw unavailable(); }
    }

    @Override
    public List<Message> list(String portfolioId, String conversationId) {
        try {
            var result = new ArrayList<Message>();
            for (var doc : collection().find(and(eq("portfolioId", portfolioId), eq("conversationId", conversationId))).sort(ascending("sequence"))) {
                result.add(json.readValue(doc.getString("payload"), Message.class));
            }
            return result;
        } catch (MongoException ex) { throw unavailable(); }
    }

    private static ConversationException unavailable() {
        return new ConversationException(HttpStatus.SERVICE_UNAVAILABLE, "CONVERSATION_STORAGE_UNAVAILABLE", "Documentos de conversa indisponíveis.");
    }
}
