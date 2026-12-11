package com.tabula.tabula_backend.runtime.repository;

import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.tabula.tabula_backend.runtime.service.RuntimePreparationException;
import java.util.List;
import java.util.Optional;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import static com.mongodb.client.model.Filters.*;

@Repository
public class MongoRuntimeDocumentStore implements RuntimeDocumentStore {
    private final ObjectProvider<MongoClient> clients;
    private final String database;
    public MongoRuntimeDocumentStore(ObjectProvider<MongoClient> clients, @Value("${spring.mongodb.database:tabula}") String database) {
        this.clients = clients;
        this.database = database;
    }
    private com.mongodb.client.MongoCollection<Document> collection() {
        var client = clients.getIfAvailable();
        if (client == null) throw unavailable();
        return client.getDatabase(database).getCollection("runtime_documents")
                .withWriteConcern(WriteConcern.MAJORITY).withReadConcern(ReadConcern.MAJORITY);
    }
    public void insert(String id, String portfolioId, String sessionId, String content) {
        try {
            collection().insertOne(new Document("_id", id).append("portfolioId", portfolioId).append("sessionId", sessionId).append("content", content));
        } catch (MongoException ex) { throw unavailable(); }
    }
    public Optional<String> find(String id, String portfolioId, String sessionId) {
        try {
            var d = collection().find(and(eq("_id", id), eq("portfolioId", portfolioId), eq("sessionId", sessionId))).first();
            return d == null ? Optional.empty() : Optional.ofNullable(d.getString("content"));
        } catch (MongoException ex) { throw unavailable(); }
    }
    private static RuntimePreparationException unavailable() {
        return new RuntimePreparationException(HttpStatus.SERVICE_UNAVAILABLE, "RUNTIME_STORAGE_UNAVAILABLE", "Armazenamento de runtime indisponível.", List.of());
    }
}
