package com.tabula.tabula_backend.runtime;

import com.tabula.tabula_backend.flow.service.EditorVersionService;
import com.tabula.tabula_backend.flow.service.FlowJsonCodec;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import com.tabula.tabula_backend.runtime.repository.RuntimeDocumentStore;
import com.tabula.tabula_backend.runtime.service.*;
import java.util.*;
import java.util.concurrent.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RuntimeSessionServiceTests {
    private static final String CANVAS = """
      {"schemaVersion":1,"nodes":[{"id":"a","type":"question","position":{"x":0,"y":0},"data":{"isStart":true,"conditionType":"boolean","conditionValue":"true","text":"Oi"}},{"id":"b","type":"question","position":{"x":0,"y":10},"data":{"conditionType":"boolean","conditionValue":"true","text":"Próxima"}}],"edges":[{"id":"e","source":"a","target":"b"}],"variables":{"precise":123456789012345678901234567890.123456789},"viewport":{"x":0,"y":0,"zoom":1}}
      """;
    private final AccountPrincipal actor = new AccountPrincipal("owner", 1);
    private final AccountPrincipal other = new AccountPrincipal("other", 1);
    private RuntimeSessionService service;
    private JdbcTemplate sql;
    private PortfolioService portfolios;
    private EditorVersionService versions;
    private MemoryStore store;
    private FlowJsonCodec codec;
    private SavedCanvasPreparationService preparation;

    @BeforeEach void setup() {
        var ds = new JdbcDataSource(); ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V10__runtime_sessions.sql"),
                new ClassPathResource("db/migration/V11__runtime_session_close_and_listing.sql"),
                new ClassPathResource("db/migration/V12__runtime_session_opened_at.sql"),
                new ClassPathResource("db/migration/V13__runtime_session_closed_at.sql")).execute(ds);
        sql = new JdbcTemplate(ds);
        var json = new ObjectMapper(); codec = new FlowJsonCodec(json);
        portfolios = mock(PortfolioService.class); versions = mock(EditorVersionService.class);
        preparation = mock(SavedCanvasPreparationService.class); store = new MemoryStore();
        @SuppressWarnings("unchecked") Map<String, Object> canvas = json.readerFor(Map.class).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.USE_BIG_INTEGER_FOR_INTS).readValue(CANVAS);
        var graph = LocalRuntime.compile(canvas).graph();
        when(preparation.prepare(eq(actor), eq("project"), eq("flow"), eq("version"), eq(7L), anyString()))
                .thenReturn(new SavedCanvasPreparationService.Prepared("project", "portfolio", "flow", "version", 7, codec.validate(CANVAS, com.tabula.tabula_backend.flow.dto.FlowDtos.FlowType.LOCAL), CANVAS, graph, LocalRuntime.start(graph, Map.of())));
        service = new RuntimeSessionService(sql, new DataSourceTransactionManager(ds), portfolios, preparation, versions, store, codec, json);
    }
    private RuntimeSessionService.View open() { return service.open(actor, "project", "flow", "version", 7, CANVAS, "open-key"); }

    @Test void replayAndRevisionAndOwnerIsolation() {
        var start = open();
        assertThat(start.state()).isEqualTo(LocalRuntime.Mode.WAITING);
        assertThat(open()).isEqualTo(start);
        assertThatThrownBy(() -> service.get(other, start.id())).isInstanceOf(RuntimePreparationException.class).hasMessageContaining("runtime");
        var next = service.turn(actor, start.id(), "\"1\"", "turn-key", "olá");
        assertThat(next.revision()).isEqualTo(2);
        assertThat(service.turn(actor, start.id(), "\"1\"", "turn-key", "olá")).isEqualTo(next);
        assertCode(() -> service.turn(actor, start.id(), "\"1\"", "turn-key", "outra"), "IDEMPOTENCY_CONFLICT");
        assertCode(() -> service.turn(actor, start.id(), "\"1\"", "new-key", "olá"), "RUNTIME_REVISION_MISMATCH");
        var history = service.get(actor, start.id());
        assertThat(history.current()).isEqualTo(next);
        assertThat(history.history()).extracting(RuntimeSessionService.HistoryItem::text).containsExactly(null, "olá");
        String nextDocument = sql.queryForObject("SELECT document_id FROM runtime_session_events WHERE session_id=? AND revision=2", String.class, start.id());
        assertThat(store.docs.get(nextDocument).content()).contains("123456789012345678901234567890.123456789");
    }

    @Test void openingKeyCannotBeReusedWithADifferentCanvas() {
        open();
        assertCode(() -> service.open(actor, "project", "flow", "version", 7,
                CANVAS.replace("Próxima", "Outro conteúdo"), "open-key"), "IDEMPOTENCY_CONFLICT");
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_sessions", Integer.class)).isEqualTo(1);
    }

    @Test void corruptSnapshotBlocksReadsAndTurns() {
        var session = open();
        String id = sql.queryForObject("SELECT snapshot_id FROM runtime_sessions WHERE id=?", String.class, session.id());
        var document = store.docs.get(id);
        store.docs.put(id, new Stored(document.portfolio(), document.session(), CANVAS.replace("Próxima", "Alterado")));
        assertCode(() -> service.get(actor, session.id()), "RUNTIME_INTEGRITY_ERROR");
        assertCode(() -> service.turn(actor, session.id(), "\"1\"", "key", "oi"), "RUNTIME_INTEGRITY_ERROR");
        assertThat(sql.queryForObject("SELECT revision FROM runtime_sessions WHERE id=?", Long.class, session.id())).isEqualTo(1);
    }

    @Test void turnKeyCannotCollideWithInternalOpeningEventNamespace() {
        var session = open();
        String openingKeyHash = sql.queryForObject("SELECT open_key_hash FROM runtime_sessions WHERE id=?", String.class, session.id());
        String turnKey = "open:" + openingKeyHash;
        var turn = service.turn(actor, session.id(), "\"1\"", turnKey, "olá");
        assertThat(turn.revision()).isEqualTo(2);
        assertThat(service.turn(actor, session.id(), "\"1\"", turnKey, "olá")).isEqualTo(turn);
    }

    @Test void failureBeforePublicationLeavesNoSessionAndSameKeyRecovers() {
        doThrow(new RuntimePreparationException(HttpStatus.PRECONDITION_FAILED, "RUNTIME_VERSION_CHANGED", "changed", List.of()))
                .doNothing().when(versions).lockRuntimeVersion(anyString(), anyString(), anyString(), anyLong(), anyString());
        assertCode(this::open, "RUNTIME_VERSION_CHANGED");
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_sessions", Integer.class)).isZero();
        assertThat(store.docs).hasSize(2);
        assertThat(open().revision()).isEqualTo(1);
    }

    @Test void failedMongoTurnDoesNotAdvanceAndRetryWorks() {
        var s = open(); store.fail = true;
        assertCode(() -> service.turn(actor, s.id(), "\"1\"", "key", "oi"), "STORE_DOWN");
        assertThat(service.get(actor, s.id()).current().revision()).isEqualTo(1);
        store.fail = false;
        assertThat(service.turn(actor, s.id(), "\"1\"", "key", "oi").revision()).isEqualTo(2);
    }

    @Test void sqlFailureAfterMongoWriteRollsBackAndRetryPublishesOnce() {
        var s = open();
        sql.execute("ALTER TABLE runtime_session_events ADD CONSTRAINT event_rev_max CHECK (revision <= 1)");
        assertThatThrownBy(() -> service.turn(actor, s.id(), "\"1\"", "key", "oi")).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(store.docs).hasSize(3);
        assertThat(service.get(actor, s.id()).current().revision()).isEqualTo(1);
        sql.execute("ALTER TABLE runtime_session_events DROP CONSTRAINT event_rev_max");
        assertThat(service.turn(actor, s.id(), "\"1\"", "key", "oi").revision()).isEqualTo(2);
    }

    @Test void corruptionNeverReturnsConfirmedData() {
        var s = open();
        String event = sql.queryForObject("SELECT document_id FROM runtime_session_events WHERE session_id=?", String.class, s.id());
        Stored d = store.docs.get(event); store.docs.put(event, new Stored(d.portfolio(), d.session(), "{}"));
        assertCode(() -> service.get(actor, s.id()), "RUNTIME_INTEGRITY_ERROR");
    }

    @Test void simultaneousOpenWithSameKeyCommitsOnce() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var gate = new CountDownLatch(1);
            Callable<RuntimeSessionService.View> op = () -> { gate.await(); return open(); };
            var a = pool.submit(op); var b = pool.submit(op); gate.countDown();
            assertThat(a.get(10, TimeUnit.SECONDS)).isEqualTo(b.get(10, TimeUnit.SECONDS));
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_sessions", Integer.class)).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }

    @Test void simultaneousTurnsWithSameKeyCommitOnce() throws Exception {
        var s = open(); var pool = Executors.newFixedThreadPool(2);
        try {
            var gate = new CountDownLatch(1);
            Callable<RuntimeSessionService.View> op = () -> { gate.await(); return service.turn(actor, s.id(), "\"1\"", "same", "oi"); };
            var a = pool.submit(op); var b = pool.submit(op); gate.countDown();
            assertThat(a.get(10, TimeUnit.SECONDS)).isEqualTo(b.get(10, TimeUnit.SECONDS));
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_session_events WHERE session_id=?", Integer.class, s.id())).isEqualTo(2);
        } finally { pool.shutdownNow(); }
    }

    @Test void closeIsRevisionedAndReplaySurvivesLaterRequestsWithoutChangingEngineState() {
        var start = open();
        var closed = service.close(actor, start.id(), "\"1\"", "close");
        assertThat(closed.revision()).isEqualTo(2);
        assertThat(closed.state()).isEqualTo(LocalRuntime.Mode.WAITING);
        assertThat(closed.sessionStatus()).isEqualTo(RuntimeSessionService.SessionStatus.CLOSED);
        assertThat(closed.outputs()).isEmpty();
        assertThat(store.docs).hasSize(2); // close reuses the verified document
        assertThat(service.close(actor, start.id(), "\"1\"", "close")).isEqualTo(closed);
        assertThat(open()).isEqualTo(start);
        assertCode(() -> service.close(actor, start.id(), "\"2\"", "close"), "IDEMPOTENCY_CONFLICT");
        assertCode(() -> service.close(actor, start.id(), "\"1\"", "new"), "RUNTIME_REVISION_MISMATCH");
        assertCode(() -> service.close(actor, start.id(), "\"2\"", "new"), "RUNTIME_SESSION_CLOSED");
        assertCode(() -> service.turn(actor, start.id(), "\"2\"", "new-turn", "hi"), "RUNTIME_SESSION_CLOSED");
        assertCode(() -> service.turn(actor, start.id(), "\"1\"", "close", "hi"), "IDEMPOTENCY_CONFLICT");
        assertThat(service.get(actor, start.id()).current()).isEqualTo(closed);
        assertThat(service.events(actor, start.id(), 0, 10).items()).extracting(RuntimeSessionService.HistoryItem::sessionStatus)
                .containsExactly(RuntimeSessionService.SessionStatus.OPEN, RuntimeSessionService.SessionStatus.CLOSED);
    }

    @Test void closeAfterTurnKeepsTurnReplayAndRejectsCrossIntentKeys() {
        var start = open();
        var turn = service.turn(actor, start.id(), "\"1\"", "turn", "hi");
        assertCode(() -> service.close(actor, start.id(), "\"2\"", "turn"), "IDEMPOTENCY_CONFLICT");
        var closed = service.close(actor, start.id(), "\"2\"", "finish");
        assertThat(closed.state()).isEqualTo(turn.state());
        assertThat(service.turn(actor, start.id(), "\"1\"", "turn", "hi")).isEqualTo(turn);
        assertThat(service.close(actor, start.id(), "\"2\"", "finish")).isEqualTo(closed);
        assertThat(service.get(actor, start.id()).history()).extracting(RuntimeSessionService.HistoryItem::text).containsExactly(null, "hi", null);
    }

    @Test void closingTerminalEnginePreservesTerminalStateAndOpeningKeyIsIndependent() {
        var start = open();
        var turn = service.turn(actor, start.id(), "\"1\"", "first", "hi");
        var terminal = service.turn(actor, start.id(), "\"2\"", "second", "bye");
        assertThat(terminal.state()).isEqualTo(LocalRuntime.Mode.FINISHED);
        var closed = service.close(actor, start.id(), "\"3\"", "open-key");
        assertThat(closed.state()).isEqualTo(LocalRuntime.Mode.FINISHED);
        assertThat(closed.sessionStatus()).isEqualTo(RuntimeSessionService.SessionStatus.CLOSED);
        assertThat(open()).isEqualTo(start);
        assertThat(service.turn(actor, start.id(), "\"1\"", "first", "hi")).isEqualTo(turn);
    }

    @Test void listingAndHistoryAreOwnerScopedAndPaginated() {
        var first = open();
        var second = service.open(actor, "project", "flow", "version", 7, CANVAS, "other-open");
        service.turn(actor, first.id(), "\"1\"", "t", "hi");
        service.close(actor, first.id(), "\"2\"", "c");
        var list = service.list(actor, "project", 0, 1);
        assertThat(list.totalElements()).isEqualTo(2);
        assertThat(list.totalPages()).isEqualTo(2);
        assertThat(list.items().getFirst().id().compareTo(service.list(actor, "project", 1, 1).items().getFirst().id())).isNegative();
        assertThat(service.list(other, "project", 0, 20).items()).isEmpty();
        assertCode(() -> service.events(other, first.id(), 0, 2), "RUNTIME_SESSION_NOT_FOUND");
        assertCode(() -> service.close(other, first.id(), "\"3\"", "x"), "RUNTIME_SESSION_NOT_FOUND");
        var page = service.events(actor, first.id(), 1, 2);
        assertThat(page.totalElements()).isEqualTo(3);
        assertThat(page.items()).extracting(RuntimeSessionService.HistoryItem::revision).containsExactly(3L);
        assertThat(service.events(actor, second.id(), 1, 2).items()).isEmpty();
        assertCode(() -> service.events(actor, first.id(), -1, 10), "RUNTIME_INVALID_PAGE");
        assertCode(() -> service.list(actor, "project", 0, 101), "RUNTIME_INVALID_PAGE");
    }

    @Test void fullHistoryPagesRecoverEventsBeyondLegacyTenItemWindow() {
        String canvasText = CANVAS.replace("\"target\":\"b\"}]", "\"target\":\"b\"},{\"id\":\"back\",\"source\":\"b\",\"target\":\"a\"}]");
        var json = new ObjectMapper();
        @SuppressWarnings("unchecked") Map<String, Object> canvas = json.readerFor(Map.class).readValue(canvasText);
        var compilation = LocalRuntime.compile(canvas);
        assertThat(compilation.valid()).isTrue();
        var graph = compilation.graph();
        var checksum = codec.validate(canvasText, com.tabula.tabula_backend.flow.dto.FlowDtos.FlowType.LOCAL);
        when(preparation.prepare(eq(actor), eq("project"), eq("flow"), eq("version"), eq(7L), eq(canvasText)))
                .thenReturn(new SavedCanvasPreparationService.Prepared("project", "portfolio", "flow", "version", 7, checksum, canvasText, graph, LocalRuntime.start(graph, Map.of())));
        var opened = service.open(actor, "project", "flow", "version", 7, canvasText, "loop");
        for (int i = 1; i <= 12; i++) service.turn(actor, opened.id(), "\"" + i + "\"", "key" + i, "text" + i);
        var legacy = service.get(actor, opened.id());
        assertThat(legacy.historyTruncated()).isTrue();
        assertThat(legacy.history()).extracting(RuntimeSessionService.HistoryItem::revision).containsExactly(4L,5L,6L,7L,8L,9L,10L,11L,12L,13L);
        var revisions = new ArrayList<Long>();
        for (int i = 0; i < 4; i++) {
            var page = service.events(actor, opened.id(), i, 4);
            assertThat(page.totalElements()).isEqualTo(13);
            page.items().forEach(item -> revisions.add(item.revision()));
        }
        assertThat(revisions).containsExactly(1L,2L,3L,4L,5L,6L,7L,8L,9L,10L,11L,12L,13L);
    }

    @Test void closeRefusesMissingOrCorruptPreviousDocumentAndDoesNotAdvance() {
        var s = open();
        String id = sql.queryForObject("SELECT document_id FROM runtime_session_events WHERE session_id=?", String.class, s.id());
        var stored = store.docs.remove(id);
        assertCode(() -> service.close(actor, s.id(), "\"1\"", "key"), "RUNTIME_DOCUMENT_MISSING");
        assertThat(sql.queryForObject("SELECT revision FROM runtime_sessions WHERE id=?", Long.class, s.id())).isEqualTo(1);
        store.docs.put(id, stored);
        assertThat(service.close(actor, s.id(), "\"1\"", "key").revision()).isEqualTo(2);
    }

    @Test void sqlCloseFailureRollsBackAndRetryPublishesOnce() {
        var s = open();
        sql.execute("ALTER TABLE runtime_session_events ADD CONSTRAINT event_rev_max CHECK (revision <= 1)");
        assertThatThrownBy(() -> service.close(actor, s.id(), "\"1\"", "key")).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(service.get(actor, s.id()).current()).isEqualTo(s);
        sql.execute("ALTER TABLE runtime_session_events DROP CONSTRAINT event_rev_max");
        var closed = service.close(actor, s.id(), "\"1\"", "key");
        assertThat(service.close(actor, s.id(), "\"1\"", "key")).isEqualTo(closed);
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_session_events WHERE session_id=?", Integer.class, s.id())).isEqualTo(2);
    }

    @Test void failedSessionUpdateRollsBackInsertedCloseEvent() {
        var s = open();
        sql.execute("ALTER TABLE runtime_sessions ADD CONSTRAINT no_close CHECK (closed_revision IS NULL)");
        assertThatThrownBy(() -> service.close(actor, s.id(), "\"1\"", "key")).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_session_events WHERE session_id=?", Integer.class, s.id())).isEqualTo(1);
        assertThat(service.get(actor, s.id()).current()).isEqualTo(s);
        sql.execute("ALTER TABLE runtime_sessions DROP CONSTRAINT no_close");
        assertThat(service.close(actor, s.id(), "\"1\"", "key").revision()).isEqualTo(2);
    }

    @Test void responseLostAfterCommitIsRecoveredWithSameKey() {
        var s = open();
        var delegate = new DataSourceTransactionManager(Objects.requireNonNull(sql.getDataSource()));
        var failOnce = new java.util.concurrent.atomic.AtomicBoolean(true);
        var manager = new org.springframework.transaction.PlatformTransactionManager() {
            public org.springframework.transaction.TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition definition) { return delegate.getTransaction(definition); }
            public void commit(org.springframework.transaction.TransactionStatus status) {
                delegate.commit(status);
                if (failOnce.getAndSet(false)) throw new IllegalStateException("response lost after commit");
            }
            public void rollback(org.springframework.transaction.TransactionStatus status) { delegate.rollback(status); }
        };
        var retrying = new RuntimeSessionService(sql, manager, portfolios, preparation, versions, store, codec, new ObjectMapper());
        assertThatThrownBy(() -> retrying.close(actor, s.id(), "\"1\"", "key")).hasMessage("response lost after commit");
        var replay = retrying.close(actor, s.id(), "\"1\"", "key");
        assertThat(replay.revision()).isEqualTo(2);
        assertThat(replay.sessionStatus()).isEqualTo(RuntimeSessionService.SessionStatus.CLOSED);
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_session_events WHERE session_id=?", Integer.class, s.id())).isEqualTo(2);
    }

    @Test void concurrentIdenticalClosesReplayOnePublishedResult() throws Exception {
        var s = open(); var pool = Executors.newFixedThreadPool(2); var gate = new CountDownLatch(1);
        try {
            Callable<RuntimeSessionService.View> op = () -> { gate.await(); return service.close(actor, s.id(), "\"1\"", "same"); };
            var a = pool.submit(op); var b = pool.submit(op); gate.countDown();
            assertThat(a.get(10, TimeUnit.SECONDS)).isEqualTo(b.get(10, TimeUnit.SECONDS));
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_session_events WHERE session_id=?", Integer.class, s.id())).isEqualTo(2);
        } finally { pool.shutdownNow(); }
    }

    @Test void simultaneousCloseAndTurnSerializeWithoutLosingACommit() throws Exception {
        var s = open(); var pool = Executors.newFixedThreadPool(2); var gate = new CountDownLatch(1);
        try {
            var close = pool.submit(() -> { gate.await(); try { return service.close(actor, s.id(), "\"1\"", "close"); } catch (RuntimePreparationException e) { return e; } });
            var turn = pool.submit(() -> { gate.await(); try { return service.turn(actor, s.id(), "\"1\"", "turn", "hi"); } catch (RuntimePreparationException e) { return e; } });
            gate.countDown();
            Object a = close.get(10, TimeUnit.SECONDS), b = turn.get(10, TimeUnit.SECONDS);
            assertThat(List.of(a, b).stream().filter(RuntimeSessionService.View.class::isInstance).count()).isEqualTo(1);
            assertThat(List.of(a, b).stream().filter(RuntimePreparationException.class::isInstance).map(RuntimePreparationException.class::cast).map(RuntimePreparationException::code)).containsExactly("RUNTIME_REVISION_MISMATCH");
            assertThat(service.get(actor, s.id()).current().revision()).isEqualTo(2);
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM runtime_session_events WHERE session_id=?", Integer.class, s.id())).isEqualTo(2);
        } finally { pool.shutdownNow(); }
    }

    private static void assertCode(Runnable operation, String code) {
        assertThatThrownBy(operation::run).isInstanceOf(RuntimePreparationException.class).extracting(e -> ((RuntimePreparationException)e).code()).isEqualTo(code);
    }
    private record Stored(String portfolio, String session, String content) {}
    private static class MemoryStore implements RuntimeDocumentStore {
        final ConcurrentMap<String, Stored> docs = new ConcurrentHashMap<>(); volatile boolean fail;
        public void insert(String id, String portfolio, String session, String content) {
            if (fail) throw new RuntimePreparationException(HttpStatus.SERVICE_UNAVAILABLE, "STORE_DOWN", "down", List.of());
            if (docs.putIfAbsent(id, new Stored(portfolio, session, content)) != null) throw new IllegalStateException();
        }
        public Optional<String> find(String id, String portfolio, String session) {
            Stored d = docs.get(id);
            return d == null || !d.portfolio().equals(portfolio) || !d.session().equals(session) ? Optional.empty() : Optional.of(d.content());
        }
    }
}
