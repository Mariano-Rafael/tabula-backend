package com.tabula.tabula_backend.runtime;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.tabula.tabula_backend.TabulaBackendApplication;
import com.tabula.tabula_backend.flow.dto.EditorDtos;
import com.tabula.tabula_backend.flow.dto.FlowDtos.FlowType;
import com.tabula.tabula_backend.flow.model.Flow;
import com.tabula.tabula_backend.flow.repository.DiagramDocumentStore;
import com.tabula.tabula_backend.flow.repository.FlowRepository;
import com.tabula.tabula_backend.flow.service.FlowJsonCodec;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.identity.model.AccountUser;
import com.tabula.tabula_backend.identity.repository.UserRepository;
import com.tabula.tabula_backend.portfolio.dto.PortfolioDtos;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static com.mongodb.client.model.Filters.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Opt-in only. Both databases must already exist and be dedicated to this test.
 * No application properties, .env, environment configuration, IBM or NLP are loaded.
 * The Mongo user must be able to list databases so absence can be rejected before writes.
 */
@EnabledIfSystemProperty(named = "tabula.runtime.real-databases.verify", matches = "true")
class RuntimeRealDatabasesTests {
    private static final String DB_NAME = "tabula_runtime_test[a-zA-Z0-9_]*";
    private static final Pattern MYSQL_URL = Pattern.compile("jdbc:mysql://localhost(?::[0-9]{1,5})?/" + DB_NAME);
    // No URI options, replica-set seeds, SRV, escaped hosts or arbitrary auth database.
    private static final Pattern MONGO_URI = Pattern.compile("mongodb://(?:[^/@?#\\s]+@)?localhost(?::[0-9]{1,5})?(?:/(" + DB_NAME + "))?");
    private static final String CANVAS = """
      {"schemaVersion":1,"nodes":[
        {"id":"a","type":"question","position":{"x":0,"y":0},"data":{"isStart":true,"conditionType":"boolean","conditionValue":"true","text":"Olá"}},
        {"id":"b","type":"text","position":{"x":0,"y":10},"data":{"conditionType":"boolean","conditionValue":"true","text":"Obrigado"}}
      ],"edges":[{"id":"e","source":"a","target":"b"}],"viewport":{"x":0,"y":0,"zoom":1}}
      """;

    record Settings(String mysqlUrl, String mysqlUser, String mysqlPassword, String mongoUri, String mongoDatabase) {
        @Override public String toString() { return "Settings[redacted]"; }
        static Settings load() {
            return validate(required("RUNTIME_TEST_MYSQL_URL"), required("RUNTIME_TEST_MYSQL_USERNAME"),
                    required("RUNTIME_TEST_MYSQL_PASSWORD"), required("RUNTIME_TEST_MONGODB_URI"),
                    required("RUNTIME_TEST_MONGODB_DATABASE"));
        }
        static Settings validate(String mysql, String user, String password, String mongo, String database) {
            var match = MONGO_URI.matcher(mongo);
            if (!MYSQL_URL.matcher(mysql).matches() || !database.matches(DB_NAME) || !match.matches()
                    || (match.group(1) != null && !database.equals(match.group(1)))) {
                throw new IllegalArgumentException("Unsafe runtime test database configuration; expected dedicated tabula_runtime_test* databases on localhost without URL options");
            }
            // Direct mode prevents a local replica-set seed from redirecting operations to other hosts.
            return new Settings(mysql, user, password, mongo + (match.group(1) == null ? "/" : "")
                    + "?directConnection=true&serverSelectionTimeoutMS=5000", database);
        }
        private static String required(String name) {
            String value = System.getenv(name);
            if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing required " + name);
            return value;
        }
    }

    @Test void persistsLocalSessionAcrossMysqlAndMongoWithAuthorizationAndReplay() throws Exception {
        Settings settings = Settings.load(); // Validate everything before opening any context or connection.
        // Mongo driver's client-settings logs can include usernames; suppress them, including preflight.
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.mongodb.driver");
        var previousLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.OFF);
        try {
            verifyExistingMongoDatabase(settings);
            runWithIsolatedContext(settings);
        } finally {
            logger.setLevel(previousLevel);
        }
    }

    private static void verifyExistingMongoDatabase(Settings settings) {
        boolean exists = false;
        try (MongoClient preflight = MongoClients.create(settings.mongoUri())) {
            for (String name : preflight.listDatabaseNames()) if (settings.mongoDatabase().equals(name)) exists = true;
        } catch (RuntimeException ex) {
            // Do not include driver exception messages, which may contain connection details.
            throw new IllegalStateException("Unable to verify the dedicated Mongo test database");
        }
        if (!exists) throw new IllegalStateException("Dedicated Mongo test database must already exist and be visible to the test user");
    }

    private void runWithIsolatedContext(Settings settings) throws Exception {
        // Do not load application.properties or .env, nor inherit arbitrary Spring/IBM process settings.
        var environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().addFirst(new MapPropertySource("runtime-test-only", Map.ofEntries(
                Map.entry("spring.config.location", "optional:classpath:/runtime-real-databases-no-config.properties"),
                Map.entry("spring.datasource.url", settings.mysqlUrl()),
                Map.entry("spring.datasource.username", settings.mysqlUser()),
                Map.entry("spring.datasource.password", settings.mysqlPassword()),
                Map.entry("spring.mongodb.uri", settings.mongoUri()),
                Map.entry("spring.mongodb.database", settings.mongoDatabase()),
                Map.entry("spring.jpa.hibernate.ddl-auto", "validate"),
                Map.entry("spring.jpa.open-in-view", "false"),
                Map.entry("app.bootstrap-admin.enabled", "false"),
                Map.entry("logging.level.org.mongodb.driver", "OFF"),
                Map.entry("server.port", "0"))));
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(TabulaBackendApplication.class)
                .environment(environment).web(WebApplicationType.SERVLET).run()) {
            runScenario((WebApplicationContext) context, settings.mongoDatabase());
        }
    }

    private void runScenario(WebApplicationContext context, String database) throws Exception {
        var users = context.getBean(UserRepository.class);
        var portfolios = context.getBean(PortfolioService.class);
        var flows = context.getBean(FlowRepository.class);
        var diagrams = context.getBean(DiagramDocumentStore.class);
        var codec = context.getBean(FlowJsonCodec.class);
        var sql = context.getBean(JdbcTemplate.class);
        var mongo = context.getBean(MongoClient.class).getDatabase(database);
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        AccountUser owner = null, outsider = null;
        String portfolio = null, project = null, flow = null, version = null, document = null;
        try {
            owner = users.saveAndFlush(new AccountUser("Runtime owner", UUID.randomUUID() + "@example.invalid", "unused", false));
            outsider = users.saveAndFlush(new AccountUser("Runtime outsider", UUID.randomUUID() + "@example.invalid", "unused", false));
            var actor = new AccountPrincipal(owner.getId(), owner.getAuthVersion());
            portfolio = portfolios.create(actor, new PortfolioDtos.Create("Runtime test", null)).id();
            project = portfolios.createProject(actor, portfolio, new PortfolioDtos.Create("Runtime test", null)).id();
            flow = flows.saveAndFlush(new Flow(project, "Runtime test", "LOCAL")).getId();
            version = UUID.randomUUID().toString();
            document = UUID.randomUUID().toString();
            String checksum = codec.validate(CANVAS, FlowType.LOCAL);
            diagrams.put(new EditorDtos.Document(document, version, flow, project, portfolio, checksum, CANVAS));
            sql.update("INSERT INTO diagram_flows(flow_id,target_id) VALUES (?,NULL)", flow);
            sql.update("INSERT INTO diagram_versions(id,flow_id,project_id,version_number,name,revision,document_id,checksum,author_id,created_at,request_key,request_hash) VALUES (?,?,?,1,'Test',1,?,?,?,?,?,?)",
                    version, flow, project, document, checksum, owner.getId(), Instant.now().toString(), UUID.randomUUID().toString(), checksum);

            var auth = auth(owner);
            var stranger = auth(outsider);
            String url = "/api/v1/projects/" + project + "/runtime-sessions";
            String body = "{\"flowId\":\"" + flow + "\",\"versionId\":\"" + version + "\",\"revision\":1,\"canvas\":" + CANVAS + "}";
            mvc.perform(post(url).with(auth).header("Idempotency-Key", "open").contentType("application/json").content(body))
                    .andExpect(status().isForbidden());
            mvc.perform(post(url).with(stranger).with(csrf()).header("Idempotency-Key", "open").contentType("application/json").content(body))
                    .andExpect(status().isNotFound());
            var response = mvc.perform(post(url).with(auth).with(csrf()).header("Idempotency-Key", "open").contentType("application/json").content(body))
                    .andExpect(status().isCreated()).andExpect(header().string("ETag", "\"1\""))
                    .andExpect(jsonPath("$.outputs[0].text").value("Olá")).andReturn();
            String id = com.jayway.jsonpath.JsonPath.read(response.getResponse().getContentAsString(), "$.id");
            mvc.perform(get("/api/v1/runtime-sessions/" + id)).andExpect(status().isUnauthorized());
            mvc.perform(get("/api/v1/runtime-sessions/" + id).with(stranger)).andExpect(status().isNotFound());
            mvc.perform(post("/api/v1/runtime-sessions/" + id + "/turns").with(auth).header("If-Match", "\"1\"")
                            .header("Idempotency-Key", "turn").contentType("application/json").content("{\"text\":\"Tudo bem\"}"))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/runtime-sessions/" + id + "/turns").with(stranger).with(csrf()).header("If-Match", "\"1\"")
                            .header("Idempotency-Key", "turn").contentType("application/json").content("{\"text\":\"Tudo bem\"}"))
                    .andExpect(status().isNotFound());
            // Fail the SQL publication after the real Mongo document was inserted.
            // The check applies only to this test's UUID; the schema is dedicated to testing.
            UUID.fromString(id);
            String guard = "runtime_test_" + id.replace("-", "").substring(0, 12);
            sql.execute("ALTER TABLE runtime_session_events ADD CONSTRAINT `" + guard + "` CHECK (session_id <> '" + id + "' OR revision <= 1)");
            try {
                mvc.perform(post("/api/v1/runtime-sessions/" + id + "/turns").with(auth).with(csrf()).header("If-Match", "\"1\"")
                                .header("Idempotency-Key", "turn").contentType("application/json").content("{\"text\":\"Tudo bem\"}"))
                        .andExpect(status().isServiceUnavailable());
                assertThat(sql.queryForObject("SELECT revision FROM runtime_sessions WHERE id=?", Long.class, id)).isEqualTo(1L);
            } finally {
                sql.execute("ALTER TABLE runtime_session_events DROP CHECK `" + guard + "`");
            }
            // Replaying the same intention publishes exactly one event, and a second replay returns it unchanged.
            for (int attempt = 0; attempt < 2; attempt++) {
                mvc.perform(post("/api/v1/runtime-sessions/" + id + "/turns").with(auth).with(csrf()).header("If-Match", "\"1\"")
                                .header("Idempotency-Key", "turn").contentType("application/json").content("{\"text\":\"Tudo bem\"}"))
                        .andExpect(status().isOk()).andExpect(header().string("ETag", "\"2\""))
                        .andExpect(jsonPath("$.outputs[0].text").value("Obrigado"));
            }
            mvc.perform(get("/api/v1/runtime-sessions/" + id).with(auth)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.revision").value(2)).andExpect(jsonPath("$.history.length()").value(2))
                    .andExpect(jsonPath("$.history[1].text").value("Tudo bem"));
            mvc.perform(get(url).with(auth)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalElements").value(1)).andExpect(jsonPath("$.items[0].id").value(id));
            mvc.perform(get(url).with(stranger)).andExpect(status().isNotFound());
            mvc.perform(get("/api/v1/runtime-sessions/" + id + "/events?page=0&size=1").with(auth))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                    .andExpect(jsonPath("$.items[0].revision").value(1));
            for (int attempt = 0; attempt < 2; attempt++) {
                mvc.perform(post("/api/v1/runtime-sessions/" + id + "/close").with(auth).with(csrf())
                                .header("If-Match", "\"2\"").header("Idempotency-Key", "close"))
                        .andExpect(status().isOk()).andExpect(header().string("ETag", "\"3\""))
                        .andExpect(jsonPath("$.sessionStatus").value("CLOSED"));
            }
            mvc.perform(get("/api/v1/runtime-sessions/" + id + "/events?page=1&size=2").with(auth))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(3))
                    .andExpect(jsonPath("$.items[0].revision").value(3))
                    .andExpect(jsonPath("$.items[0].sessionStatus").value("CLOSED"));
            mvc.perform(post("/api/v1/runtime-sessions/" + id + "/turns").with(auth).with(csrf())
                            .header("If-Match", "\"3\"").header("Idempotency-Key", "new-turn")
                            .contentType("application/json").content("{\"text\":\"Não executar\"}"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RUNTIME_SESSION_CLOSED"));
            assertThat(sql.queryForObject("SELECT revision FROM runtime_sessions WHERE id=? AND portfolio_id=?", Long.class, id, portfolio)).isEqualTo(3L);
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_session_events WHERE session_id=?", Long.class, id)).isEqualTo(3L);
            assertThat(mongo.getCollection("diagrams").countDocuments(and(eq("_id", document), eq("portfolioId", portfolio)))).isEqualTo(1);
            var runtimeDocuments = mongo.getCollection("runtime_documents");
            // Snapshot, initial event, successful turn and one unreferenced blob from the injected SQL failure.
            assertThat(runtimeDocuments.countDocuments(and(eq("portfolioId", portfolio), eq("sessionId", id)))).isEqualTo(4);
            String snapshotId = sql.queryForObject("SELECT snapshot_id FROM runtime_sessions WHERE id=?", String.class, id);
            var snapshot = runtimeDocuments.find(and(eq("_id", snapshotId), eq("portfolioId", portfolio), eq("sessionId", id))).first();
            assertThat(snapshot).isNotNull();
            assertThat(snapshot.getString("content")).contains("Obrigado");
            var eventIds = sql.queryForList("SELECT document_id FROM runtime_session_events WHERE session_id=? ORDER BY revision", String.class, id);
            assertThat(eventIds).hasSize(3);
            assertThat(eventIds.get(0)).isNotEqualTo(eventIds.get(1));
            assertThat(eventIds.get(2)).isEqualTo(eventIds.get(1)); // close references the previous immutable document
            for (String eventId : eventIds) {
                assertThat(runtimeDocuments.countDocuments(and(eq("_id", eventId), eq("portfolioId", portfolio), eq("sessionId", id)))).isEqualTo(1);
            }
            var turn = runtimeDocuments.find(and(eq("_id", eventIds.get(1)), eq("portfolioId", portfolio), eq("sessionId", id))).first();
            assertThat(turn).isNotNull();
            assertThat(turn.getString("content")).contains("Tudo bem");

            // Real MySQL row locks: close and turn at the same revision cannot both win.
            var raceOpen = mvc.perform(post(url).with(auth).with(csrf()).header("Idempotency-Key", "race-open")
                            .contentType("application/json").content(body)).andExpect(status().isCreated()).andReturn();
            String raceId = com.jayway.jsonpath.JsonPath.read(raceOpen.getResponse().getContentAsString(), "$.id");
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            var gate = new java.util.concurrent.CountDownLatch(1);
            try {
                var turnFuture = pool.submit(() -> {
                    gate.await();
                    return mvc.perform(post("/api/v1/runtime-sessions/" + raceId + "/turns").with(auth).with(csrf())
                                    .header("If-Match", "\"1\"").header("Idempotency-Key", "race-turn")
                                    .contentType("application/json").content("{\"text\":\"Oi\"}"))
                            .andReturn().getResponse().getStatus();
                });
                var closeFuture = pool.submit(() -> {
                    gate.await();
                    return mvc.perform(post("/api/v1/runtime-sessions/" + raceId + "/close").with(auth).with(csrf())
                                    .header("If-Match", "\"1\"").header("Idempotency-Key", "race-close"))
                            .andReturn().getResponse().getStatus();
                });
                gate.countDown();
                assertThat(List.of(turnFuture.get(15, java.util.concurrent.TimeUnit.SECONDS),
                        closeFuture.get(15, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 412);
                assertThat(sql.queryForObject("SELECT revision FROM runtime_sessions WHERE id=?", Long.class, raceId)).isEqualTo(2L);
                assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_session_events WHERE session_id=?", Long.class, raceId)).isEqualTo(2L);
            } finally {
                gate.countDown();
                pool.shutdownNow();
            }
        } finally {
            // The portfolio is unique to this test; this also removes unpublished/orphan runtime documents.
            if (portfolio != null) mongo.getCollection("runtime_documents").deleteMany(eq("portfolioId", portfolio));
            if (project != null) {
                sql.update("DELETE FROM runtime_session_events WHERE session_id IN (SELECT id FROM runtime_sessions WHERE project_id=?)", project);
                sql.update("DELETE FROM runtime_sessions WHERE project_id=?", project);
            }
            if (document != null && portfolio != null) mongo.getCollection("diagrams").deleteOne(and(eq("_id", document), eq("portfolioId", portfolio)));
            if (version != null) sql.update("DELETE FROM diagram_versions WHERE id=?", version);
            if (flow != null) {
                sql.update("DELETE FROM diagram_flows WHERE flow_id=?", flow);
                sql.update("DELETE FROM flows WHERE id=?", flow);
            }
            if (project != null) sql.update("DELETE FROM projects WHERE id=?", project);
            if (portfolio != null) {
                sql.update("DELETE FROM portfolio_members WHERE portfolio_id=?", portfolio);
                sql.update("DELETE FROM portfolios WHERE id=?", portfolio);
            }
            if (outsider != null) users.deleteById(outsider.getId());
            if (owner != null) users.deleteById(owner.getId());
        }
    }

    private static RequestPostProcessor auth(AccountUser user) {
        var principal = new AccountPrincipal(user.getId(), user.getAuthVersion());
        return authentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }
}

/** These safety checks never open a connection and run even when the real test is disabled. */
class RuntimeRealDatabaseSafetyTests {
    @Test void refusesNonLocalAndNonDedicatedUrlsAndOptions() {
        String mysql = "jdbc:mysql://localhost:3306/tabula_runtime_test_sample";
        String mongo = "mongodb://localhost:27017/tabula_runtime_test_sample";
        String db = "tabula_runtime_test_sample";
        RuntimeRealDatabasesTests.Settings.validate(mysql, "test", "test", mongo, db);
        for (String invalid : List.of("jdbc:mysql://remote/tabula_runtime_test_sample", "jdbc:mysql://localhost/tabula",
                mysql + "?createDatabaseIfNotExist=true", "jdbc:mysql://localhost,remote/tabula_runtime_test_sample")) {
            assertThatThrownBy(() -> RuntimeRealDatabasesTests.Settings.validate(invalid, "test", "test", mongo, db))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String invalid : List.of("mongodb://remote/tabula_runtime_test_sample", "mongodb://localhost,remote/tabula_runtime_test_sample",
                "mongodb+srv://localhost/tabula_runtime_test_sample", mongo + "?directConnection=false",
                "mongodb://localhost/tabula", "mongodb://localhost/tabula_runtime_test_other")) {
            assertThatThrownBy(() -> RuntimeRealDatabasesTests.Settings.validate(mysql, "test", "test", invalid, db))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> RuntimeRealDatabasesTests.Settings.validate(mysql, "test", "test", mongo, "tabula"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
