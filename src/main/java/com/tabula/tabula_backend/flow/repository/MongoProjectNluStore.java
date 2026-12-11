package com.tabula.tabula_backend.flow.repository;

import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.*;
import com.tabula.tabula_backend.flow.service.FlowException;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;
import java.util.Optional;
import static com.mongodb.client.model.Filters.*;

@Repository
public class MongoProjectNluStore implements ProjectNluStore {
    private final ObjectProvider<MongoClient> clients;
    private final String database;
    private final ObjectMapper json;
    public MongoProjectNluStore(ObjectProvider<MongoClient> clients, @Value("${spring.mongodb.database:tabula}") String database, ObjectMapper json) {
        this.clients = clients; this.database = database; this.json = json;
    }
    private MongoCollection<Document> collection() {
        var client = clients.getIfAvailable();
        if (client == null) throw unavailable();
        return client.getDatabase(database).getCollection("project_nlu_libraries");
    }
    @Override public Optional<Stored> find(String portfolioId, String projectId) {
        try {
            var doc = collection().find(and(eq("_id", projectId), eq("portfolioId", portfolioId))).first();
            return Optional.ofNullable(doc).map(d -> new Stored(((Number) d.get("revision")).longValue(), json.readValue(d.getString("library"), Library.class)));
        } catch (MongoException ex) { throw unavailable(); }
    }
    @Override public boolean save(String portfolioId, String projectId, long expectedRevision, Library library) {
        var doc = new Document("_id", projectId).append("portfolioId", portfolioId).append("revision", expectedRevision + 1).append("library", json.writeValueAsString(library));
        try {
            if (expectedRevision == 0) {
                try { collection().insertOne(doc); return true; }
                catch (MongoWriteException ex) { if (ex.getError().getCode() == 11000) return false; throw ex; }
            }
            return collection().replaceOne(and(eq("_id", projectId), eq("portfolioId", portfolioId), eq("revision", expectedRevision)), doc).getModifiedCount() == 1;
        } catch (MongoException ex) { throw unavailable(); }
    }
    private static FlowException unavailable() {
        return new FlowException(HttpStatus.SERVICE_UNAVAILABLE, "NLU_LIBRARY_UNAVAILABLE", "Não foi possível acessar a biblioteca no MongoDB.");
    }
}
