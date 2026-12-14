package com.tabula.tabula_backend.runtime;

import com.tabula.tabula_backend.flow.dto.FlowDtos.FlowType;
import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.*;
import com.tabula.tabula_backend.flow.service.EditorVersionService;
import com.tabula.tabula_backend.flow.service.FlowJsonCodec;
import com.tabula.tabula_backend.flow.service.ProjectNluService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import com.tabula.tabula_backend.runtime.nlu.*;
import com.tabula.tabula_backend.runtime.repository.RuntimeDocumentStore;
import com.tabula.tabula_backend.runtime.service.*;
import java.nio.file.Path;
import java.util.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RuntimeNluTests {
    private static final Library SAMPLE_LIBRARY = new Library(
            List.of(
                    new Intent("segunda_via", List.of("Quero a segunda via do boleto", "Preciso de outro boleto", "Enviar boleto atualizado")),
                    new Intent("cancelamento", List.of("Quero cancelar meu plano", "Desejo encerrar minha assinatura", "Cancelar serviço")),
                    new Intent("suporte", List.of("Meu sistema está com erro", "Preciso de ajuda técnica", "Falar com o suporte"))
            ),
            List.of(
                    new Entity("cidade", List.of(
                            new EntityValue("São Paulo", List.of("SP", "Sampa")),
                            new EntityValue("Rio de Janeiro", List.of("RJ"))
                    ))
            )
    );

    private static final String ROUTING_CANVAS = """
      {
        "schemaVersion": 1,
        "nodes": [
          {"id": "start", "type": "question", "position": {"x": 0, "y": 0}, "data": {"isStart": true, "conditionType": "boolean", "conditionValue": "true", "text": "Como posso ajudar?"}},
          {"id": "boleto", "type": "question", "position": {"x": 0, "y": 100}, "data": {"conditionType": "intent", "conditionValue": "segunda_via", "text": "Gerando sua segunda via."}},
          {"id": "cidade_node", "type": "question", "position": {"x": 0, "y": 200}, "data": {"conditionType": "entity", "conditionValue": "cidade", "text": "Atendimento regional em $cidade (@cidade)."}},
          {"id": "fallback_node", "type": "question", "position": {"x": 0, "y": 300}, "data": {"text": "Não entendi. Pode reformular?"}}
        ],
        "edges": [
          {"id": "e1", "source": "start", "target": "boleto"},
          {"id": "e2", "source": "start", "target": "cidade_node"},
          {"id": "e3", "source": "start", "target": "fallback_node", "data": {"isFallback": true}}
        ],
        "viewport": {"x": 0, "y": 0, "zoom": 1}
      }
      """;

    @Test
    void entityMatcherHandlesAccentsSynonymsAndWordBoundaries() {
        var matchedSp = EntityMatcher.extract("Moro em SP e preciso de ajuda", SAMPLE_LIBRARY.entities());
        assertThat(matchedSp).hasSize(1);
        assertThat(matchedSp.getFirst().entity()).isEqualTo("cidade");
        assertThat(matchedSp.getFirst().value()).isEqualTo("São Paulo");

        var matchedAccent = EntityMatcher.extract("Sou de sao paulo capital", SAMPLE_LIBRARY.entities());
        assertThat(EntityMatcher.entityNames(matchedAccent)).containsExactly("cidade");

        // "sp" inside "resposta" must NOT match the synonym "SP".
        var noFalsePositive = EntityMatcher.extract("Aguardo uma resposta rápida", SAMPLE_LIBRARY.entities());
        assertThat(noFalsePositive).isEmpty();
    }

    @Test
    void lexicalClassifierMatchesIntentAndFallsBackWhenUnrelated() {
        var classifier = new LexicalNluClassifier(0.35, 0.05);

        var boleto = classifier.classify("p1", "Quero outro boleto por favor", SAMPLE_LIBRARY, 3);
        assertThat(boleto.intent()).isEqualTo("segunda_via");
        assertThat(boleto.confidence()).isGreaterThanOrEqualTo(0.35);
        assertThat(boleto.provider()).isEqualTo("lexical");
        assertThat(boleto.libraryRevision()).isEqualTo(3);

        var unrelated = classifier.classify("p1", "Qual a previsão do tempo para amanhã?", SAMPLE_LIBRARY, 3);
        assertThat(unrelated.intent()).isNull();
    }

    @Test
    void onnxClassifierFailsClosedWhenModelFilesAreMissing() {
        var classifier = new OnnxEmbeddingNluClassifier(
                Path.of("target/nonexistent-model/model_quantized.onnx"),
                Path.of("target/nonexistent-model/tokenizer.json"),
                "query: ", "query: ", 0.80, 0.02
        );
        assertThatThrownBy(() -> classifier.classify("p1", "Quero outro boleto", SAMPLE_LIBRARY, 1))
                .isInstanceOf(NluUnavailableException.class);
    }

    @Test
    void runtimeSessionRoutesByIntentEntityAndFallbackAndSurfaces503OnNluFailure() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V10__runtime_sessions.sql"),
                new ClassPathResource("db/migration/V11__runtime_session_close_and_listing.sql"),
                new ClassPathResource("db/migration/V12__runtime_session_opened_at.sql"),
                new ClassPathResource("db/migration/V13__runtime_session_closed_at.sql")
        ).execute(ds);
        var sql = new JdbcTemplate(ds);
        var json = new ObjectMapper();
        var codec = new FlowJsonCodec(json);
        var portfolios = mock(PortfolioService.class);
        var versions = mock(EditorVersionService.class);
        var preparation = mock(SavedCanvasPreparationService.class);
        var nluService = mock(ProjectNluService.class);
        var store = new InMemoryStore();
        var actor = new AccountPrincipal("owner", 1);

        @SuppressWarnings("unchecked")
        Map<String, Object> parsedCanvas = json.readerFor(Map.class)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .readValue(ROUTING_CANVAS);
        var graph = LocalRuntime.compile(parsedCanvas).graph();
        when(preparation.prepare(eq(actor), eq("project"), eq("flow"), eq("version"), eq(1L), anyString()))
                .thenReturn(new SavedCanvasPreparationService.Prepared(
                        "project", "portfolio", "flow", "version", 1,
                        codec.validate(ROUTING_CANVAS, FlowType.LOCAL),
                        ROUTING_CANVAS, graph, LocalRuntime.start(graph, Map.of())));
        when(nluService.read(actor, "project")).thenReturn(new Stored(5, SAMPLE_LIBRARY));

        var lexicalService = new RuntimeSessionService(
                sql, new DataSourceTransactionManager(ds), portfolios, preparation, versions,
                store, codec, json, nluService, new LexicalNluClassifier(0.35, 0.05)
        );

        // 1. Intent match -> boleto
        var s1 = lexicalService.open(actor, "project", "flow", "version", 1, ROUTING_CANVAS, "open-1");
        var t1 = lexicalService.turn(actor, s1.id(), "\"1\"", "turn-1", "Preciso de outro boleto");
        assertThat(t1.outputs()).extracting(LocalRuntime.Output::nodeId).containsExactly("boleto");
        assertThat(t1.recognition()).isNotNull();
        assertThat(t1.recognition().intent()).isEqualTo("segunda_via");
        assertThat(t1.recognition().libraryRevision()).isEqualTo(5);

        // Replay preserves original recognition without recomputing.
        var t1Replay = lexicalService.turn(actor, s1.id(), "\"1\"", "turn-1", "Preciso de outro boleto");
        assertThat(t1Replay).isEqualTo(t1);
        assertThat(lexicalService.get(actor, s1.id()).current().recognition()).isEqualTo(t1.recognition());

        // 2. Entity match -> cidade_node
        var s2 = lexicalService.open(actor, "project", "flow", "version", 1, ROUTING_CANVAS, "open-2");
        var t2 = lexicalService.turn(actor, s2.id(), "\"1\"", "turn-2", "Estou em SP");
        assertThat(t2.outputs()).extracting(LocalRuntime.Output::nodeId).containsExactly("cidade_node");
        assertThat(t2.outputs()).extracting(LocalRuntime.Output::text).containsExactly("Atendimento regional em São Paulo (São Paulo).");
        assertThat(t2.recognition().entities()).containsExactly("cidade");

        // 3. Unrelated message -> fallback_node
        var s3 = lexicalService.open(actor, "project", "flow", "version", 1, ROUTING_CANVAS, "open-3");
        var t3 = lexicalService.turn(actor, s3.id(), "\"1\"", "turn-3", "Qual a previsão do tempo?");
        assertThat(t3.outputs()).extracting(LocalRuntime.Output::nodeId).containsExactly("fallback_node");
        assertThat(t3.recognition().intent()).isNull();

        // Analytics aggregates all turns across the 3 sessions
        var stats = lexicalService.analytics(actor, "project", "flow", null, null);
        assertThat(stats.totalSessions()).isEqualTo(3);
        assertThat(stats.totalTurns()).isEqualTo(3);
        assertThat(stats.recognizedTurns()).isEqualTo(1);
        assertThat(stats.fallbackTurns()).isEqualTo(2);
        assertThat(stats.topIntents()).extracting(RuntimeSessionService.IntentStat::intent).containsExactly("segunda_via");
        assertThat(stats.topEntities()).extracting(RuntimeSessionService.EntityStat::entity).containsExactly("cidade");

        // 4. NLU engine failure -> 503 RUNTIME_NLU_UNAVAILABLE, revision stays 1 (no silent fallback)
        NluClassifier failingClassifier = new NluClassifier() {
            @Override public Recognition classify(String p, String t, Library l, long r) { throw new NluUnavailableException("offline"); }
            @Override public String providerName() { return "onnx"; }
        };
        var failingService = new RuntimeSessionService(
                sql, new DataSourceTransactionManager(ds), portfolios, preparation, versions,
                store, codec, json, nluService, failingClassifier
        );
        var s4 = failingService.open(actor, "project", "flow", "version", 1, ROUTING_CANVAS, "open-4");
        assertThatThrownBy(() -> failingService.turn(actor, s4.id(), "\"1\"", "turn-4", "Quero outro boleto"))
                .isInstanceOf(RuntimePreparationException.class)
                .satisfies(ex -> {
                    var err = (RuntimePreparationException) ex;
                    assertThat(err.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(err.code()).isEqualTo("RUNTIME_NLU_UNAVAILABLE");
                });
        assertThat(failingService.get(actor, s4.id()).current().revision()).isEqualTo(1);
    }

    private static final class InMemoryStore implements RuntimeDocumentStore {
        private final Map<String, String> docs = new HashMap<>();
        @Override public void insert(String id, String portfolioId, String sessionId, String content) { docs.put(id, content); }
        @Override public Optional<String> find(String id, String portfolioId, String sessionId) { return Optional.ofNullable(docs.get(id)); }
    }
}
