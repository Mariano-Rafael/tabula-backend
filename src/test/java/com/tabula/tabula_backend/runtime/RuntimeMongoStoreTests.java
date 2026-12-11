package com.tabula.tabula_backend.runtime;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.tabula.tabula_backend.runtime.repository.MongoRuntimeDocumentStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.ObjectProvider;
import java.util.UUID;
import static com.mongodb.client.model.Filters.eq;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Uses a dedicated local test database and removes only its own document. */
@EnabledIfSystemProperty(named = "tabula.runtime.mongo.verify", matches = "true")
class RuntimeMongoStoreTests {
    @Test void majorityWriteAndReadPreserveContentAndScope() {
        String id = UUID.randomUUID().toString();
        String portfolio = UUID.randomUUID().toString();
        String session = UUID.randomUUID().toString();
        try (MongoClient client = MongoClients.create("mongodb://localhost:27017")) {
            @SuppressWarnings("unchecked") ObjectProvider<MongoClient> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(client);
            var store = new MongoRuntimeDocumentStore(provider, "tabula_local_test_verification");
            String payload = "{\"number\":123456789012345678901234567890,\"text\":\"Olá\"}";
            try {
                store.insert(id, portfolio, session, payload);
                assertThat(store.find(id, portfolio, session)).contains(payload);
                assertThat(store.find(id, "other", session)).isEmpty();
                assertThat(store.find(id, portfolio, "other")).isEmpty();
            } finally {
                client.getDatabase("tabula_local_test_verification").getCollection("runtime_documents").deleteOne(eq("_id", id));
            }
        }
    }
}
