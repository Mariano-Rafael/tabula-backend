package com.tabula.tabula_backend.runtime;

import com.tabula.tabula_backend.flow.dto.EditorDtos;
import com.tabula.tabula_backend.flow.dto.FlowDtos.FlowType;
import com.tabula.tabula_backend.flow.model.Flow;
import com.tabula.tabula_backend.flow.repository.DiagramDocumentStore;
import com.tabula.tabula_backend.flow.repository.FlowRepository;
import com.tabula.tabula_backend.flow.repository.ProjectNluStore;
import com.tabula.tabula_backend.flow.service.FlowJsonCodec;
import com.tabula.tabula_backend.flow.service.EditorVersionService;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.identity.model.AccountUser;
import com.tabula.tabula_backend.identity.repository.UserRepository;
import com.tabula.tabula_backend.portfolio.dto.PortfolioDtos;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import com.tabula.tabula_backend.runtime.repository.RuntimeDocumentStore;
import com.tabula.tabula_backend.runtime.service.RuntimePreparationException;
import com.tabula.tabula_backend.runtime.service.RuntimeSessionService;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
class RuntimePublicationTests {
    private static final String CANVAS = """
      {"schemaVersion":1,"nodes":[{"id":"a","type":"question","position":{"x":0,"y":0},"data":{"isStart":true,"conditionType":"boolean","conditionValue":"true","text":"Oi"}}],"edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
      """;
    @Autowired UserRepository users;
    @Autowired FlowRepository flows;
    @Autowired PortfolioService portfolios;
    @Autowired FlowJsonCodec codec;
    @Autowired RuntimeSessionService service;
    @Autowired JdbcTemplate sql;
    @Autowired EditorVersionService versions;
    @Autowired org.springframework.web.context.WebApplicationContext context;
    @Autowired org.springframework.transaction.PlatformTransactionManager manager;
    @MockitoBean DiagramDocumentStore diagram;
    @MockitoBean RuntimeDocumentStore documents;
    @MockitoBean ProjectNluStore nluStore;
    AccountUser user, outsider;
    AccountPrincipal actor;
    String portfolio, project, flow, version, document;
    final Map<String, String> docs = new ConcurrentHashMap<>();
    final AtomicBoolean changeVersion = new AtomicBoolean();

    @BeforeEach void setup() {
        user = users.saveAndFlush(new AccountUser("Runtime", UUID.randomUUID()+"@example.invalid", "unused", false));
        outsider = users.saveAndFlush(new AccountUser("Other", UUID.randomUUID()+"@example.invalid", "unused", false));
        actor = new AccountPrincipal(user.getId(), user.getAuthVersion());
        portfolio = portfolios.create(actor, new PortfolioDtos.Create("Portfolio", null)).id();
        project = portfolios.createProject(actor, portfolio, new PortfolioDtos.Create("Project", null)).id();
        flow = flows.saveAndFlush(new Flow(project, "Flow", "LOCAL")).getId();
        version = UUID.randomUUID().toString(); document = UUID.randomUUID().toString();
        String checksum = codec.validate(CANVAS, FlowType.LOCAL);
        sql.update("INSERT INTO diagram_flows(flow_id,target_id) VALUES (?,NULL)", flow);
        sql.update("INSERT INTO diagram_versions(id,flow_id,project_id,version_number,name,revision,document_id,checksum,author_id,created_at,request_key,request_hash) VALUES (?,?,?,1,'Test',1,?,?,?,?,?,?)", version, flow, project, document, checksum, user.getId(), Instant.now().toString(), "key", checksum);
        when(diagram.find(portfolio, document)).thenReturn(Optional.of(new EditorDtos.Document(document, version, flow, project, portfolio, checksum, CANVAS)));
        doAnswer(inv -> {
            docs.put(inv.getArgument(0), inv.getArgument(3));
            if (changeVersion.compareAndSet(true, false)) sql.update("UPDATE diagram_versions SET revision=revision+1 WHERE id=?", version);
            return null;
        }).when(documents).insert(anyString(), anyString(), anyString(), anyString());
        when(documents.find(anyString(), eq(portfolio), anyString())).thenAnswer(inv -> Optional.ofNullable(docs.get(inv.getArgument(0))));
    }
    @AfterEach void cleanup() {
        sql.update("DELETE FROM runtime_session_events WHERE session_id IN (SELECT id FROM runtime_sessions WHERE project_id=?)", project);
        sql.update("DELETE FROM runtime_sessions WHERE project_id=?", project);
        sql.update("DELETE FROM diagram_versions WHERE id=?", version);
        sql.update("DELETE FROM diagram_flows WHERE flow_id=?", flow);
        sql.update("DELETE FROM flows WHERE id=?", flow);
        sql.update("DELETE FROM projects WHERE id=?", project);
        sql.update("DELETE FROM portfolio_members WHERE portfolio_id=?", portfolio);
        sql.update("DELETE FROM portfolios WHERE id=?", portfolio);
        users.deleteById(user.getId()); users.deleteById(outsider.getId());
    }
    @Test void actualPreparationAndPublicationRejectUnauthorizedAndUnsaved() {
        assertThatThrownBy(() -> service.open(new AccountPrincipal(outsider.getId(), outsider.getAuthVersion()), project, flow, version, 1, CANVAS, "x")).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> service.open(actor, project, flow, version, 1, CANVAS.replace("Oi", "Não salvo"), "x"))
                .isInstanceOf(RuntimePreparationException.class).extracting(e -> ((RuntimePreparationException)e).code()).isEqualTo("RUNTIME_CANVAS_NOT_SAVED");
        var opened = service.open(actor, project, flow, version, 1, CANVAS, "x");
        assertThat(opened.state()).isEqualTo(LocalRuntime.Mode.WAITING);
        assertThat(service.turn(actor, opened.id(), "\"1\"", "t", "hello").state()).isEqualTo(LocalRuntime.Mode.FINISHED);
    }
    @Test void httpOpeningTurnReplayAndHistoryUseTheSamePersistedSession() throws Exception {
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity()).build();
        var authentication = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER")));
        var principal = authentication(authentication);
        String body = "{\"flowId\":\"" + flow + "\",\"versionId\":\"" + version + "\",\"revision\":1,\"canvas\":" + CANVAS + "}";
        String openUrl = "/api/v1/projects/" + project + "/runtime-sessions";
        var opened = mvc.perform(post(openUrl)
                        .with(principal).with(csrf())
                        .header("Idempotency-Key", "open-intent").contentType("application/json").content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.outputs[0].text").value("Oi"))
                .andReturn();
        String id = com.jayway.jsonpath.JsonPath.read(opened.getResponse().getContentAsString(), "$.id");
        String turnUrl = "/api/v1/runtime-sessions/" + id + "/turns";
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post(turnUrl)
                            .with(principal).with(csrf())
                            .header("Idempotency-Key", "same-turn").header("If-Match", "\"1\"")
                            .contentType("application/json").content("{\"text\":\"Olá\"}"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("ETag", "\"2\""))
                    .andExpect(jsonPath("$.state").value("FINISHED"));
        }
        mvc.perform(post(openUrl).with(principal).with(csrf()).header("Idempotency-Key", "open-intent")
                        .contentType("application/json").content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.id").value(id));
        mvc.perform(post(turnUrl).with(principal).with(csrf()).header("Idempotency-Key", "different-turn")
                        .header("If-Match", "\"1\"").contentType("application/json").content("{\"text\":\"Outra\"}"))
                .andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.code").value("RUNTIME_REVISION_MISMATCH"));
        mvc.perform(get("/api/v1/runtime-sessions/" + id).with(principal))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.history.length()").value(2))
                .andExpect(jsonPath("$.history[1].text").value("Olá"));
    }

    @Test void lifecycleHttpRoutesEnforceCsrfAndCreatorIsolationForProjectMembers() throws Exception {
        portfolios.addMember(actor, portfolio, new PortfolioDtos.AddMember(UUID.fromString(outsider.getId()), com.tabula.tabula_backend.portfolio.model.PortfolioRole.OPERATOR));
        var opened = service.open(actor, project, flow, version, 1, CANVAS, "open");
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        var auth = authentication(org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"))));
        var other = authentication(org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
                new AccountPrincipal(outsider.getId(), outsider.getAuthVersion()), null,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"))));
        String base = "/api/v1/runtime-sessions/" + opened.id();
        String list = "/api/v1/projects/" + project + "/runtime-sessions";
        mvc.perform(get(list)).andExpect(status().isUnauthorized());
        mvc.perform(get(list).with(other)).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get(list).with(auth).param("size", "1")).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(opened.id()));
        mvc.perform(get(base + "/events").with(other)).andExpect(status().isNotFound());
        mvc.perform(post(base + "/close").with(other).with(csrf()).header("If-Match", "\"1\"").header("Idempotency-Key", "x")).andExpect(status().isNotFound());
        mvc.perform(post(base + "/close").with(auth).header("If-Match", "\"1\"").header("Idempotency-Key", "x")).andExpect(status().isForbidden());
        mvc.perform(post(base + "/close").with(auth).with(csrf()).header("Idempotency-Key", "x")).andExpect(status().isPreconditionRequired());
        for (int i = 0; i < 2; i++) mvc.perform(post(base + "/close").with(auth).with(csrf()).header("If-Match", "\"1\"").header("Idempotency-Key", "x"))
                .andExpect(status().isOk()).andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.state").value("WAITING")).andExpect(jsonPath("$.sessionStatus").value("CLOSED"));
        mvc.perform(get(list).with(auth).param("size", "1")).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].closedAt").isNotEmpty());
        mvc.perform(get(base + "/events").with(auth).param("page", "1").param("size", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.items[0].revision").value(2)).andExpect(jsonPath("$.items[0].sessionStatus").value("CLOSED"))
                .andExpect(jsonPath("$.items[0].context").doesNotExist());
        mvc.perform(get(base).with(auth)).andExpect(status().isOk()).andExpect(jsonPath("$.history.length()").value(2))
                .andExpect(jsonPath("$.sessionStatus").value("CLOSED"));
    }

    @Test void versionEditAfterMongoAndBeforeSqlPreventsPublication() {
        changeVersion.set(true);
        assertThatThrownBy(() -> service.open(actor, project, flow, version, 1, CANVAS, "x")).isInstanceOf(com.tabula.tabula_backend.flow.service.FlowException.class)
                .extracting(e -> ((com.tabula.tabula_backend.flow.service.FlowException)e).code()).isEqualTo("RUNTIME_VERSION_CHANGED");
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_sessions WHERE project_id=?", Integer.class, project)).isZero();
        assertThat(docs).hasSize(2);
    }
    @Test void versionLockRequiresAnExistingTransaction() {
        assertThatThrownBy(() -> versions.lockRuntimeVersion(project, flow, version, 1, codec.validate(CANVAS, FlowType.LOCAL)))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
    }
    @Test void versionLockBlocksConcurrentEditUntilPublicationTransactionEnds() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var locked = new CountDownLatch(1); var release = new CountDownLatch(1); var editing = new CountDownLatch(1);
        try {
            var publisher = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(status -> {
                versions.lockRuntimeVersion(project, flow, version, 1, codec.validate(CANVAS, FlowType.LOCAL));
                locked.countDown();
                try { if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IllegalStateException(ex); }
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var edit = executor.submit(() -> { editing.countDown(); return sql.update("UPDATE diagram_versions SET revision=revision+1 WHERE id=?", version); });
            assertThat(editing.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> edit.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            publisher.get(5, TimeUnit.SECONDS);
            assertThat(edit.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        } finally { release.countDown(); executor.shutdownNow(); }
    }
    @Test void nonLocalFlowIsRejected() {
        sql.update("UPDATE flows SET flow_type='DIALOG' WHERE id=?", flow);
        assertThatThrownBy(() -> service.open(actor, project, flow, version, 1, CANVAS, "x")).isInstanceOf(RuntimePreparationException.class)
                .extracting(e -> ((RuntimePreparationException)e).code()).isEqualTo("RUNTIME_LOCAL_FLOW_REQUIRED");
    }
}
