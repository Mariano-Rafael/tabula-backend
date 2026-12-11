package com.tabula.tabula_backend.flow;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.*;
import com.tabula.tabula_backend.flow.repository.MongoProjectNluStore;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;
import static com.mongodb.client.model.Filters.eq;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@EnabledIfSystemProperty(named = "tabula.nlu.mongo.verify", matches = "true")
class LocalProjectNluMongoTests {
    @Test void savesAndProtectsRevisionsAndPortfolio() {
        String project = UUID.randomUUID().toString(), portfolio = UUID.randomUUID().toString();
        try (MongoClient client = MongoClients.create("mongodb://localhost:27017")) {
            @SuppressWarnings("unchecked") ObjectProvider<MongoClient> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(client);
            var store = new MongoProjectNluStore(provider, "tabula_local_test_verification", JsonMapper.builder().build());
            var library = new Library(List.of(new Intent("oi", List.of("Olá"))), List.of());
            try {
                assertThat(store.save(portfolio, project, 0, library)).isTrue();
                assertThat(store.find(portfolio, project)).contains(new Stored(1, library));
                assertThat(store.save(portfolio, project, 0, library)).isFalse();
                assertThat(store.save("outro", project, 1, library)).isFalse();
                assertThat(store.save(portfolio, project, 1, library)).isTrue();
                assertThat(store.find(portfolio, project)).contains(new Stored(2, library));
            } finally { client.getDatabase("tabula_local_test_verification").getCollection("project_nlu_libraries").deleteOne(eq("_id", project)); }
        }
    }
}
