package org.pragmatica.postgres;

import org.pragmatica.postgres.net.Connectible;
import org.pragmatica.postgres.net.Connection;
import org.pragmatica.postgres.net.QueryExecutor;
import org.pragmatica.postgres.net.ResultSet;
import org.pragmatica.postgres.net.SqlException;
import org.pragmatica.postgres.net.PoolMode;
import org.pragmatica.postgres.net.SslConfig;
import org.pragmatica.postgres.net.Transaction;
import org.pragmatica.postgres.net.netty.NettyConnectibleBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.pragmatica.postgres.DatabaseExtension.block;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("Slow")
public class TransactionModePoolingTest {

    private static final int CAPACITY = 3;
    private static final TimeSpan GUARD = TimeSpan.fromDuration(Duration.ofSeconds(10));
    private static final long SETTLE_NANOS = Duration.ofSeconds(3).toNanos();
    private static final long POLL_NANOS = Duration.ofMillis(5).toNanos();

    @RegisterExtension
    static final DatabaseExtension dbr = DatabaseExtension.transactionMode(5);

    private static final List<Connectible> FRESH_POOLS = Collections.synchronizedList(new ArrayList<>());

    @BeforeAll
    public static void create() {
        drop();
        dbr.script(
            "CREATE TABLE TXP_TEST (ID INT8 PRIMARY KEY);" +
            "CREATE TABLE TXP_MULTI (ID INT8 PRIMARY KEY, VALUE TEXT);" +
            "CREATE TABLE TXP_DEFERRED (K INT4 UNIQUE DEFERRABLE INITIALLY DEFERRED)"
        );
    }

    @AfterAll
    public static void drop() {
        dbr.script("DROP TABLE IF EXISTS TXP_TEST; DROP TABLE IF EXISTS TXP_MULTI; DROP TABLE IF EXISTS TXP_DEFERRED");
    }

    @AfterAll
    public static void closeFreshPools() {
        // Not awaited: a pool whose tripwire leaks a slot never reports closed; the container stop ends its sessions.
        FRESH_POOLS.forEach(Connectible::close);
    }

    @Test
    public void singleQuery_borrowsAndReturnsPhysical() {
        var rs = dbr.query("SELECT 42 AS answer");
        assertEquals(42L, rs.index(0).getLong(0).longValue());
    }

    @Test
    public void transaction_holdsPhysicalThroughCommit() {
        block(withinTransaction(tx ->
                              tx.completeQuery("INSERT INTO TXP_TEST(ID) VALUES(100)")
                                .flatMap(_ -> tx.completeQuery("INSERT INTO TXP_TEST(ID) VALUES(101)"))
                                .flatMap(_ -> tx.commit())));

        assertEquals(100L, dbr.query("SELECT ID FROM TXP_TEST WHERE ID = 100").index(0).getLong(0).longValue());
        assertEquals(101L, dbr.query("SELECT ID FROM TXP_TEST WHERE ID = 101").index(0).getLong(0).longValue());
    }

    @Test
    public void transaction_rollbackDiscardsChanges() {
        block(withinTransaction(tx ->
                              tx.completeQuery("INSERT INTO TXP_TEST(ID) VALUES(200)")
                                .flatMap(_ -> tx.rollback())));

        assertEquals(0L, dbr.query("SELECT ID FROM TXP_TEST WHERE ID = 200").size());
    }

    @Test
    public void nestedTransaction_savepointCommitAndRollback() {
        block(withinTransaction(tx ->
                              tx.completeQuery("INSERT INTO TXP_TEST(ID) VALUES(300)")
                                .flatMap(_ -> tx.begin()
                                                .flatMap(nested ->
                                                             nested.completeQuery("INSERT INTO TXP_TEST(ID) VALUES(301)")
                                                                   .flatMap(_ -> nested.commit()))
                                                .flatMap(_ -> tx.begin()
                                                                .flatMap(nested2 ->
                                                                             nested2.completeQuery("INSERT INTO TXP_TEST(ID) VALUES(302)")
                                                                                    .flatMap(_ -> nested2.rollback())))
                                                .flatMap(_ -> tx.commit()))));

        assertEquals(1L, dbr.query("SELECT ID FROM TXP_TEST WHERE ID = 300").size());
        assertEquals(1L, dbr.query("SELECT ID FROM TXP_TEST WHERE ID = 301").size());
        assertEquals(0L, dbr.query("SELECT ID FROM TXP_TEST WHERE ID = 302").size());
    }

    @Test
    public void multiplexing_100logicalOn5physical_allComplete() throws Exception {
        dbr.script("DELETE FROM TXP_MULTI");

        final int count = 100;
        IntFunction<Callable<ResultSet>> insert = value -> () ->
            dbr.query("INSERT INTO TXP_MULTI(ID, VALUE) VALUES($1, $2)", List.of(value, "val-" + value));

        List<Callable<ResultSet>> tasks = IntStream.range(0, count).mapToObj(insert).toList();

        try (ExecutorService executor = Executors.newFixedThreadPool(20)) {
            executor.invokeAll(tasks).forEach(TransactionModePoolingTest::await);
        }

        assertEquals(count, dbr.query("SELECT COUNT(*) FROM TXP_MULTI")
                                .index(0)
                                .getLong(0)
                                .longValue());
    }

    @Test
    public void poolExhaustion_pendingResolvedOnReturn() {
        dbr.script("DELETE FROM TXP_MULTI");

        var results = IntStream.range(0, 20)
                               .mapToObj(i -> dbr.pool().completeQuery("INSERT INTO TXP_MULTI(ID, VALUE) VALUES($1, $2)", i, "pending-" + i))
                               .toList();

        for (var p : results) {
            block(p);
        }

        assertEquals(20L, dbr.query("SELECT COUNT(*) FROM TXP_MULTI").index(0).getLong(0).longValue());
    }

    @Test
    public void concurrentQueries_separateLogicalConnections() {
        var p1 = dbr.pool().completeQuery("SELECT 1");
        var p2 = dbr.pool().completeQuery("SELECT 2");

        assertEquals(1L, block(p1).index(0).getLong(0).longValue());
        assertEquals(2L, block(p2).index(0).getLong(0).longValue());
    }

    // ---- D1 (au3-d1a): LogicalConnection borrow accounting. Invariant: a logical connection holds at most one
    // physical; while held every operation runs on it; each borrow is returned exactly once. The pool's counters are
    // private, so slots are observed through the public API only: freeSlots() (below).

    // T1: connection-level query inside a transaction.
    @Test
    public void d1T1_queryInsideTransaction_runsOnTxBackendAndCommitReturnsIt() {
        var pool = freshPool();
        var conn = blockWithin(pool.getConnection());
        var tx = blockWithin(conn.begin());

        assertEquals(CAPACITY - 1, freeSlots(pool, CAPACITY - 1));
        assertEquals(backendPid(tx), backendPid(conn));
        assertEquals(CAPACITY - 1, freeSlots(pool, CAPACITY - 1));

        blockWithin(tx.commit());

        assertEquals(CAPACITY, freeSlots(pool, CAPACITY));
    }

    // T1 (au3-d1b): the other connection-level operations inside a transaction, same shape as the query twin.
    @Test
    public void d1T1_scriptInsideTransaction_runsOnTxBackendAndCommitReturnsIt() {
        assertOperationRunsOnTxBackendAndCommitReturnsIt(TransactionModePoolingTest::scriptBackendPid);
    }

    @Test
    public void d1T1_prepareStatementInsideTransaction_runsOnTxBackendAndCommitReturnsIt() {
        assertOperationRunsOnTxBackendAndCommitReturnsIt(TransactionModePoolingTest::preparedBackendPid);
    }

    @Test
    public void d1T1_beginInsideTransaction_runsOnTxBackendAndCommitReturnsIt() {
        assertOperationRunsOnTxBackendAndCommitReturnsIt(TransactionModePoolingTest::nestedBeginBackendPid);
    }

    /// A begin on the connection while a transaction is open opens a savepoint level: rolling it back discards only
    /// its own work, and the outer commit keeps the rest.
    @Test
    public void d1T1_beginInsideTransaction_opensSavepointLevel() {
        var pool = freshPool();
        var conn = blockWithin(pool.getConnection());
        var tx = blockWithin(conn.begin());

        blockWithin(tx.completeQuery("INSERT INTO TXP_TEST(ID) VALUES(400)"));

        var nested = blockWithin(conn.begin());

        blockWithin(nested.completeQuery("INSERT INTO TXP_TEST(ID) VALUES(401)"));
        blockWithin(nested.rollback());
        blockWithin(tx.commit());

        assertEquals(1L, dbr.query("SELECT ID FROM TXP_TEST WHERE ID = 400").size());
        assertEquals(0L, dbr.query("SELECT ID FROM TXP_TEST WHERE ID = 401").size());
        assertEquals(CAPACITY, freeSlots(pool, CAPACITY));
    }

    private static void assertOperationRunsOnTxBackendAndCommitReturnsIt(Function<Connection, Long> backendPidOf) {
        var pool = freshPool();
        var conn = blockWithin(pool.getConnection());
        var tx = blockWithin(conn.begin());

        assertEquals(CAPACITY - 1, freeSlots(pool, CAPACITY - 1));
        assertEquals(backendPid(tx), backendPidOf.apply(conn).longValue());
        assertEquals(CAPACITY - 1, freeSlots(pool, CAPACITY - 1));

        blockWithin(tx.commit());

        assertEquals(CAPACITY, freeSlots(pool, CAPACITY));
    }

    private static Long scriptBackendPid(Connection conn) {
        return blockWithin(conn.completeScript("SELECT pg_backend_pid()")).iterator()
                                                                          .next()
                                                                          .index(0)
                                                                          .getLong(0);
    }

    private static Long preparedBackendPid(Connection conn) {
        var statement = blockWithin(conn.prepareStatement("SELECT pg_backend_pid()"));
        var pid = blockWithin(statement.query()).index(0).getLong(0);

        blockWithin(statement.close());

        return pid;
    }

    private static Long nestedBeginBackendPid(Connection conn) {
        var nested = blockWithin(conn.begin());
        var pid = backendPid(nested);

        blockWithin(nested.commit());

        return pid;
    }

    // T2: an operation on a connection pinned by listen, then unlisten.
    @Test
    public void d1T2_scriptWhilePinned_returnsPinnedBackendExactlyOnce() {
        var pool = freshPool();

        listenOperateUnlisten(pool, TransactionModePoolingTest::scriptBackendPid);

        assertEquals(CAPACITY, freeSlots(pool, CAPACITY));
    }

    @Test
    public void d1T2_prepareWhilePinned_returnsPinnedBackendExactlyOnce() {
        var pool = freshPool();

        listenOperateUnlisten(pool, TransactionModePoolingTest::preparedBackendPid);

        assertEquals(CAPACITY, freeSlots(pool, CAPACITY));
    }

    @Test
    public void d1T2_beginWhilePinned_returnsPinnedBackendExactlyOnce() {
        var pool = freshPool();

        listenOperateUnlisten(pool, TransactionModePoolingTest::nestedBeginBackendPid);

        assertEquals(CAPACITY, freeSlots(pool, CAPACITY));
    }

    /// Listen pins a physical (au3-d1d: the pin is observed, not assumed). While it is pinned, CAPACITY transactions
    /// begin on other logical connections: exactly CAPACITY - 1 start, none on the pinned backend, and the operation
    /// completes within GUARD on the pinned backend. Unlisten ends the pin, and the last transaction then starts.
    private static void listenOperateUnlisten(Connectible pool, Function<Connection, Long> backendPidOf) {
        var conn = blockWithin(pool.getConnection());
        var listening = blockWithin(conn.subscribe("d1_t2", _ -> {}));
        var pinnedPid = backendPid(conn);
        var others = IntStream.range(0, CAPACITY)
                              .mapToObj(_ -> blockWithin(pool.getConnection()).begin())
                              .toList();

        awaitCondition(() -> startedCount(others) >= CAPACITY - 1);

        assertEquals(pinnedPid, backendPidOf.apply(conn).longValue());
        assertEquals(CAPACITY - 1, startedCount(others));
        assertTrue(others.stream()
                         .filter(Promise::isResolved)
                         .map(TransactionModePoolingTest::blockWithin)
                         .allMatch(tx -> backendPid(tx) != pinnedPid));

        blockWithin(listening.unlisten());
        others.forEach(begun -> blockWithin(blockWithin(begun).rollback()));
    }

    private static long startedCount(List<Promise<Transaction>> begun) {
        return begun.stream()
                    .filter(Promise::isResolved)
                    .count();
    }

    // U1 (au3-d1d): a stale unlisten (its subscription already ended) acts on nothing. Every slot is pinned by another
    // logical connection listening on the same channel, so a borrow would never complete, and an UNLISTEN sent on the
    // stale handle's old physical would end one of those LISTENs. Observed through the public API (the call settles
    // within GUARD with the pool exhausted) and through the LISTEN state of each pinned backend (pg_listening_channels).
    private static final String U1_CHANNEL = "d1_u1";
    private static final String U1_LISTENING = "SELECT count(*) FROM pg_listening_channels() AS c WHERE c = 'd1_u1'";

    @Test
    public void d1U1_unlistenTwice_secondBorrowsNothingAndSendsNoUnlisten() {
        var pool = freshPool();
        var conn = blockWithin(pool.getConnection());
        var listening = blockWithin(conn.subscribe(U1_CHANNEL, _ -> {}));

        blockWithin(listening.unlisten());

        var pinned = IntStream.range(0, CAPACITY)
                              .mapToObj(_ -> blockWithin(pool.getConnection()))
                              .toList();
        var pins = pinned.stream()
                         .map(other -> blockWithin(other.subscribe(U1_CHANNEL, _ -> {})))
                         .toList();

        assertTrue(listening.unlisten().await(GUARD).isSuccess());
        pinned.forEach(other -> assertEquals(1L, blockWithin(other.completeQuery(U1_LISTENING)).index(0).getLong(0).longValue()));

        pins.forEach(pin -> blockWithin(pin.unlisten()));

        assertEquals(CAPACITY, freeSlots(pool, CAPACITY));
    }

    // T3: the statement registry is dead, so every execution of a logical prepared statement re-parses. Observed on
    // the server: pg_prepared_statements of the bound backend, counted from inside the executions themselves.
    private static final String T3_SQL = "SELECT count(*) FROM pg_prepared_statements WHERE statement LIKE '%d1_t3_marker%'";

    @Test
    public void d1T3_preparedStatementExecutedTwice_parsesOnce() {
        assertEquals(List.of(1L, 1L), namedStatementCountsDuringTwoExecutions(freshPool()));
    }

    private static List<Long> namedStatementCountsDuringTwoExecutions(Connectible pool) {
        var conn = blockWithin(pool.getConnection());
        var statement = blockWithin(conn.prepareStatement(T3_SQL));
        var first = blockWithin(statement.query()).index(0).getLong(0);
        var second = blockWithin(statement.query()).index(0).getLong(0);

        blockWithin(statement.close());

        return List.of(first, second);
    }

    // T4: two operations started on one logical connection without awaiting. The first is held on the server by an
    // advisory lock owned by another session, so the order is fixed by the lock, not by timing. Both report their
    // backend: one physical per logical connection means the same backend.
    private static final String T4_LOCKING = "SELECT 1 AS one WHERE pg_advisory_xact_lock(910004)::text IS NOT NULL";
    private static final String T4_BLOCKED = "SELECT pg_backend_pid() AS pid /* d1_t4_blocked */ "
                                             + "WHERE pg_advisory_xact_lock(910004)::text IS NOT NULL";
    private static final String T4_WAITING = "SELECT count(*) FROM pg_stat_activity WHERE wait_event = 'advisory' "
                                             + "AND query LIKE '%d1_t4_blocked%' AND pid <> pg_backend_pid()";

    @Test
    public void d1T4_twoOperationsWithoutAwaiting_keepAtMostOnePhysical() {
        var pool = freshPool();
        var conn = blockWithin(pool.getConnection());
        var holder = holdAdvisoryLock();
        var first = conn.completeQuery(T4_BLOCKED);

        awaitFirstBlockedOnServer();

        var second = conn.completeQuery("SELECT pg_backend_pid()");

        blockWithin(holder.commit());

        assertEquals(blockWithin(first).index(0).getLong(0), blockWithin(second).index(0).getLong(0));
        assertEquals(CAPACITY, freeSlots(pool, CAPACITY));
    }

    private static Transaction holdAdvisoryLock() {
        var holderConnection = blockWithin(dbr.pool().getConnection());
        var holder = blockWithin(holderConnection.begin());

        blockWithin(holder.completeQuery(T4_LOCKING));

        return holder;
    }

    private static void awaitFirstBlockedOnServer() {
        awaitCondition(() -> blockWithin(dbr.pool().completeQuery(T4_WAITING)).index(0).getLong(0) == 1L);

        assertEquals(1L, blockWithin(dbr.pool().completeQuery(T4_WAITING)).index(0).getLong(0).longValue());
    }

    // T5: one logical connection over a mixed sequence (query, listen/unlisten with a script, prepared, transaction
    // with a connection-level query, close): every borrow must be back in the pool at the end.
    @Test
    public void d1T5_mixedSequence_returnsEveryBorrowOnce() {
        var pool = freshPool();

        runMixedSequence(pool);

        assertEquals(CAPACITY, freeSlots(pool, CAPACITY));
    }

    private static void runMixedSequence(Connectible pool) {
        var conn = blockWithin(pool.getConnection());

        blockWithin(conn.completeQuery("SELECT 1"));

        var listening = blockWithin(conn.subscribe("d1_t5", _ -> {}));

        blockWithin(conn.completeScript("SELECT 1"));
        blockWithin(listening.unlisten());

        var statement = blockWithin(conn.prepareStatement("SELECT 1"));

        blockWithin(statement.query());
        blockWithin(statement.close());
        blockWithin(conn.begin());
        blockWithin(conn.completeQuery("SELECT 1"));
        blockWithin(conn.close());
    }

    // ---- D1 pool findings (au3-d1c): a physical whose session is lost or unknown is never handed out again. A backend
    // pid is an int4, so it is bound as an Integer (a Long binds int8, and pg_terminate_backend(int8) does not exist).
    private static final String TERMINATED = "SELECT count(*) FROM pg_stat_activity WHERE pid = $1";

    // F1: a disconnected physical returned while a borrower is pending is dropped, and that borrower gets a live one.
    @Test
    public void d1F1_deadPhysicalReturnedWithBorrowerPending_borrowerGetsLiveBackend() {
        var pool = freshPool();
        var held = holdEverySlot(pool);
        var victim = held.getFirst();
        var victimPid = backendPid(victim);
        var pending = blockWithin(pool.getConnection()).begin();

        terminate(victimPid);
        awaitCondition(() -> blockWithin(dbr.pool().completeQuery(TERMINATED, (int) victimPid)).index(0).getLong(0) == 0L);
        victim.rollback().await(GUARD);

        assertBorrowerGetsLiveBackend(pool, held, pending, victimPid);
    }

    // F2: close right after the backend is terminated: its ROLLBACK fails, possibly while the channel still reads open,
    // so the physical is discarded on that failure rather than on a disconnect check, and the pending borrower gets a live one.
    @Test
    public void d1F2_failedRollbackOnClose_physicalDiscardedNotPooled() {
        var pool = freshPool();
        var held = holdEverySlot(pool);
        var victim = held.getFirst();
        var victimPid = backendPid(victim);
        var pending = blockWithin(pool.getConnection()).begin();

        terminate(victimPid);

        assertTrue(victim.getConnection().close().await(GUARD).isFailure());
        assertBorrowerGetsLiveBackend(pool, held, pending, victimPid);
    }

    // F4 (au3-d1d, au3-d1e): the rule that covers F2 covers a failed outer commit too: a failed transaction-ending command
    // leaves the session state unknown, so the physical is discarded, not pooled, and the pending borrower gets a live
    // one. The commit fails on a deferred unique violation, reported at COMMIT while the backend stays connected, so the
    // pool's own disconnect check cannot be what discards it: only the logical connection's mark can. The mark ends
    // with that hand-back: the next physical this logical connection borrows is pooled again, seen as its backend still
    // among the pool's backends once every slot is taken, while the victim's backend never is.
    @Test
    public void d1F4_failedCommit_physicalDiscardedNotPooled() {
        var pool = freshPool();
        var held = holdEverySlot(pool);
        var victim = held.getFirst();
        var victimPid = backendPid(victim);
        var pending = blockWithin(pool.getConnection()).begin();

        blockWithin(victim.completeQuery("INSERT INTO TXP_DEFERRED(K) VALUES (1), (1)"));

        assertTrue(failureMessage(victim.commit()).contains("duplicate key"));
        assertBorrowerGetsLiveBackend(pool, held, pending, victimPid);
        assertFalse(slotBackends(pool, CAPACITY).contains(victimPid));

        var nextPid = backendPid(victim.getConnection());

        assertTrue(slotBackends(pool, CAPACITY).contains(nextPid));
    }

    /// The message of a promise that fails, within the guard.
    private static String failureMessage(Promise<Unit> promise) {
        return promise.await(GUARD)
                      .fold(Cause::message, _ -> "");
    }

    // F3: close while the only step's borrow is pending, and that borrow then fails: nothing is held when the cleanup's
    // turn comes, so the close succeeds without borrowing again (which here would fail a second time).
    @Test
    public void d1F3_closeWhileBorrowPendingThenBorrowFails_closesWithoutBorrowing() {
        var conn = blockWithin(rejectingPool().getConnection());
        var query = conn.completeQuery("SELECT 1");
        var close = conn.close();

        assertTrue(query.await(GUARD).isFailure());
        assertTrue(close.await(GUARD).isSuccess());
    }

    /// A pool whose every connect fails on authentication, after a server round trip, so a borrow stays pending a while.
    private static Connectible rejectingPool() {
        dbr.pool();

        var pool = new NettyConnectibleBuilder().ssl(SslConfig.disabled())
                                                .encoding("utf-8")
                                                .poolMode(PoolMode.TRANSACTION)
                                                .maxConnections(1)
                                                .hostname(DatabaseExtension.postgres.getHost())
                                                .port(DatabaseExtension.postgres.getMappedPort(5432))
                                                .database(DatabaseExtension.postgres.getDatabaseName())
                                                .username(DatabaseExtension.postgres.getUsername())
                                                .password("not-" + DatabaseExtension.postgres.getPassword())
                                                .pool();

        FRESH_POOLS.add(pool);

        return pool;
    }

    private static List<Transaction> holdEverySlot(Connectible pool) {
        return IntStream.range(0, CAPACITY)
                        .mapToObj(_ -> blockWithin(blockWithin(pool.getConnection()).begin()))
                        .toList();
    }

    /// Waits (up to 5 s) for the backend to exit, not only for the signal to be sent (PostgreSQL >= 14; the container is
    /// postgres:15), so a command sent next cannot reach the backend before it acts on SIGTERM; `true` means it exited.
    private static void terminate(long pid) {
        assertTrue(blockWithin(dbr.pool().completeQuery("SELECT pg_terminate_backend($1, 5000)", (int) pid)).index(0)
                                                                                                         .getBoolean(0));
    }

    /// The pending begin starts on a backend other than the terminated one; once every transaction ends, every slot is
    /// free again (the dropped physical's slot was refilled, not lost).
    private static void assertBorrowerGetsLiveBackend(Connectible pool,
                                                      List<Transaction> held,
                                                      Promise<Transaction> pending,
                                                      long deadPid) {
        var borrower = blockWithin(pending);

        assertTrue(backendPid(borrower) != deadPid);

        blockWithin(borrower.rollback());
        held.subList(1, held.size()).forEach(tx -> blockWithin(tx.rollback()));

        assertEquals(CAPACITY, freeSlots(pool, CAPACITY));
    }

    private static Connectible freshPool() {
        dbr.pool();

        var pool = dbr.builder.maxConnections(CAPACITY).pool();

        FRESH_POOLS.add(pool);

        return pool;
    }

    private static <T> T blockWithin(Promise<T> promise) {
        return promise.await(GUARD)
                      .fold(cause -> {
                                throw new SqlException(cause);
                            },
                            value -> value);
    }

    private static long backendPid(QueryExecutor executor) {
        return blockWithin(executor.completeQuery("SELECT pg_backend_pid()")).index(0).getLong(0).longValue();
    }

    /// Slots the pool can still hand out, up to `request`: begin a transaction on that many fresh logical connections at
    /// once, count the distinct backends among those that start within the settle window, then roll them back. A leaked
    /// slot leaves its begin pending (never counted, and it would take the next slot returned, so ask for more than
    /// the pool holds only where a slot is known lost); a slot returned twice shows as two begins on one backend.
    private static int freeSlots(Connectible pool, int request) {
        return slotBackends(pool, request).size();
    }

    /// The distinct backends behind the slots [#freeSlots] counts.
    private static Set<Long> slotBackends(Connectible pool, int request) {
        var begun = IntStream.range(0, request)
                             .mapToObj(_ -> blockWithin(pool.getConnection()).begin())
                             .toList();

        awaitCondition(() -> begun.stream().allMatch(Promise::isResolved));

        var started = begun.stream().filter(Promise::isResolved).map(TransactionModePoolingTest::blockWithin).toList();
        var backends = started.stream().map(TransactionModePoolingTest::backendPid).collect(Collectors.toSet());

        started.forEach(tx -> blockWithin(tx.rollback()));

        return backends;
    }

    /// Returns happen on promise callbacks, so a condition is polled until it holds or the settle window ends.
    private static void awaitCondition(BooleanSupplier condition) {
        var deadline = System.nanoTime() + SETTLE_NANOS;

        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(POLL_NANOS);
        }
    }

    private static <T> Promise<T> withinTransaction(Fn1<Promise<T>, Transaction> fn) {
        return dbr.pool()
                  .getConnection()
                  .flatMap(connection ->
                               connection.begin()
                                         .flatMap(fn)
                                         .fold(result -> connection.close()
                                                                   .fold(_ -> Promise.resolved(result))));
    }

    private static <T> void await(Future<T> future) {
        try {
            future.get();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
