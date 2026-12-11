package com.tabula.tabula_backend.runtime;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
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
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import static com.mongodb.client.model.Filters.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Opt-in: H2 plus local Mongo, isolated test database, no IBM or application data. */
@EnabledIfSystemProperty(named = "tabula.runtime.mongo-http.verify", matches = "true")
@SpringBootTest(properties = "spring.mongodb.database=tabula_local_test_verification")
@Import(RuntimeMongoHttpTests.MongoConfiguration.class)
class RuntimeMongoHttpTests {
    private static final String DB = "tabula_local_test_verification";
    private static final String CANVAS = """
      {"schemaVersion":1,"nodes":[
        {"id":"a","type":"question","position":{"x":0,"y":0},"data":{"isStart":true,"conditionType":"boolean","conditionValue":"true","text":"Olá"}},
        {"id":"b","type":"text","position":{"x":0,"y":10},"data":{"conditionType":"boolean","conditionValue":"true","text":"Obrigado"}}
      ],"edges":[{"id":"e","source":"a","target":"b"}],"viewport":{"x":0,"y":0,"zoom":1}}
      """;
    @TestConfiguration
    static class MongoConfiguration {
        @Bean(destroyMethod = "close") MongoClient runtimeMongoTestClient() { return MongoClients.create("mongodb://localhost:27017"); }
    }
    @Autowired MongoClient mongo;
    @Autowired UserRepository users;
    @Autowired PortfolioService portfolios;
    @Autowired FlowRepository flows;
    @Autowired DiagramDocumentStore diagrams;
    @Autowired FlowJsonCodec codec;
    @Autowired JdbcTemplate sql;
    @Autowired WebApplicationContext context;
    AccountUser user;
    String portfolio, project, flow, version, document;

    @BeforeEach void setup() {
        user = users.saveAndFlush(new AccountUser("Runtime test", UUID.randomUUID() + "@example.invalid", "unused", false));
        var actor = new AccountPrincipal(user.getId(), user.getAuthVersion());
        portfolio = portfolios.create(actor, new PortfolioDtos.Create("Test", null)).id();
        project = portfolios.createProject(actor, portfolio, new PortfolioDtos.Create("Test", null)).id();
        flow = flows.saveAndFlush(new Flow(project, "Test", "LOCAL")).getId();
        version = UUID.randomUUID().toString();
        document = UUID.randomUUID().toString();
        String checksum = codec.validate(CANVAS, FlowType.LOCAL);
        diagrams.put(new EditorDtos.Document(document, version, flow, project, portfolio, checksum, CANVAS));
        sql.update("INSERT INTO diagram_flows(flow_id,target_id) VALUES (?,NULL)", flow);
        sql.update("INSERT INTO diagram_versions(id,flow_id,project_id,version_number,name,revision,document_id,checksum,author_id,created_at,request_key,request_hash) VALUES (?,?,?,1,'Test',1,?,?,?,?,?,?)",
                version, flow, project, document, checksum, user.getId(), Instant.now().toString(), "key", checksum);
    }

    @AfterEach void cleanup() {
        if (project != null) {
            var ids = sql.queryForList("SELECT id FROM runtime_sessions WHERE project_id=?", String.class, project);
            for (String id : ids) mongo.getDatabase(DB).getCollection("runtime_documents").deleteMany(and(eq("portfolioId", portfolio), eq("sessionId", id)));
            sql.update("DELETE FROM runtime_session_events WHERE session_id IN (SELECT id FROM runtime_sessions WHERE project_id=?)", project);
            sql.update("DELETE FROM runtime_sessions WHERE project_id=?", project);
        }
        if (document != null) mongo.getDatabase(DB).getCollection("diagrams").deleteOne(and(eq("_id", document), eq("portfolioId", portfolio)));
        if (version != null) sql.update("DELETE FROM diagram_versions WHERE id=?", version);
        if (flow != null) { sql.update("DELETE FROM diagram_flows WHERE flow_id=?", flow); sql.update("DELETE FROM flows WHERE id=?", flow); }
        if (project != null) sql.update("DELETE FROM projects WHERE id=?", project);
        if (portfolio != null) { sql.update("DELETE FROM portfolio_members WHERE portfolio_id=?", portfolio); sql.update("DELETE FROM portfolios WHERE id=?", portfolio); }
        if (user != null) users.deleteById(user.getId());
    }

    @Test void savesSnapshotAndTurnAndReadsConfirmedHistory() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        var actor = new AccountPrincipal(user.getId(), user.getAuthVersion());
        var auth = authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        String body = "{\"flowId\":\"" + flow + "\",\"versionId\":\"" + version + "\",\"revision\":1,\"canvas\":" + CANVAS + "}";
        var response = mvc.perform(post("/api/v1/projects/" + project + "/runtime-sessions").with(auth).with(csrf())
                        .header("Idempotency-Key", "open").contentType("application/json").content(body))
                .andExpect(status().isCreated()).andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.outputs[0].text").value("Olá")).andReturn();
        String id = com.jayway.jsonpath.JsonPath.read(response.getResponse().getContentAsString(), "$.id");
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post("/api/v1/runtime-sessions/" + id + "/turns").with(auth).with(csrf()).header("If-Match", "\"1\"")
                            .header("Idempotency-Key", "turn").contentType("application/json").content("{\"text\":\"Tudo bem\"}"))
                    .andExpect(status().isOk()).andExpect(header().string("ETag", "\"2\""))
                    .andExpect(jsonPath("$.outputs[0].text").value("Obrigado"));
        }
        mvc.perform(get("/api/v1/runtime-sessions/" + id).with(auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.history.length()").value(2)).andExpect(jsonPath("$.history[1].text").value("Tudo bem"));
        assertThat(mongo.getDatabase(DB).getCollection("runtime_documents").countDocuments(and(eq("portfolioId", portfolio), eq("sessionId", id)))).isEqualTo(3);
    }
}
