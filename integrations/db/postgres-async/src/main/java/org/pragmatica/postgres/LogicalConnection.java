package org.pragmatica.postgres;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.pragmatica.postgres.conversion.DataConverter;
import org.pragmatica.postgres.net.Connection;
import org.pragmatica.postgres.net.Listening;
import org.pragmatica.postgres.net.PreparedStatement;
import org.pragmatica.postgres.net.Transaction;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Promise.promise;
import static org.pragmatica.lang.Promise.resolved;
import static org.pragmatica.lang.Unit.unit;


/// Logical connection for transaction-mode pooling, restated from one invariant: a logical connection holds at most one
/// physical; while held, every operation runs on it; each borrow is returned exactly once.
///
/// The physical is held iff a step is running (including its pending borrow), a transaction level is open, or a
/// subscription is live. A step that starts with nothing held borrows (0 -> 1); [#startNext()] is the only place that
/// returns (1 -> 0), when the running step ends with no step waiting, no open level and no live subscription (after a
/// failed transaction-ending command it discards the physical there instead of pooling it). Every
/// field below changes only under `guard`; promise callbacks reach them only through [#borrowed] and [#finish].
///
/// Only the running step's connection is commanded: no code sends a command to a [PgConnection] except through the
/// connection passed to the running step ([Step#runOn]), and nothing keeps a handle bound to a physical (a [Listening],
/// a [PreparedStatement]) past the step that made it. A live subscription is kept as its channel and handler and is
/// ended through the ending step's connection, which, while the subscription is live, is the physical it pins. So a
/// physical given back to the pool is unreachable from here. A step with nothing to act on when it starts (refused, a
/// subscription no longer live, a close with no holder left) settles there: it borrows nothing and sends nothing.
///
/// Steps run one at a time, in admission order: a [PgConnection] takes commands from one caller at a time (its stream
/// appends to the response pipeline and writes in two unsynchronised steps, and its statement cache is an unguarded
/// access-ordered map), so a second operation waits for the first and then runs on the same physical.
///
/// Prepared statements are not bound to a physical: each execution prepares on the current physical, whose own
/// statement cache (sized by `maxStatements`) keeps the parse, so a statement re-prepares only when the logical
/// connection has moved to another physical.
public class LogicalConnection implements Connection {
    private static final Cause CLOSED = new SqlError.LogicalConnectionClosed("Logical connection is closed");
    private static final Cause ENDED = new SqlError.TransactionEnded("Transaction has already ended");
    private static final Runnable NO_OP = Unit::unit;

    private final PgTransactionPool pool;
    private final DataConverter dataConverter;
    private final Lock guard = new ReentrantLock();
    private final Deque<Step<?>> waiting = new ArrayDeque<>();
    private final Deque<LogicalTransaction> openLevels = new ArrayDeque<>();
    private final Set<LogicalListening> liveSubscriptions = new LinkedHashSet<>();
    private Option<PgConnection> physical = none();
    private boolean running;
    private boolean closed;
    private boolean discardOnReturn;

    /// One operation on the held physical. `settledAtStart` is checked under the guard when the step starts: an
    /// outcome there settles the step, which then borrows nothing and sends nothing; `effect` applies the step's holder
    /// transition under the guard once the outcome of a step that ran is known.
    private record Step<T>(Supplier<Option<Result<T>>> settledAtStart,
                           Fn1<Promise<T>, PgConnection> action,
                           Consumer<Result<T>> effect,
                           Promise<T> outcome) {
        static <T> Step<T> step(Supplier<Result<Unit>> admissible,
                                Fn1<Promise<T>, PgConnection> action,
                                Consumer<Result<T>> effect) {
            return new Step<>(() -> refusal(admissible.get()), action, effect, promise());
        }

        /// A step that acts on a holder (an open level, a live subscription) only while one exists: with none when
        /// the step starts, it settles with `otherwise`.
        static <T> Step<T> whileHeld(BooleanSupplier holderLive,
                                     Fn1<Promise<T>, PgConnection> action,
                                     Consumer<Result<T>> effect,
                                     Result<T> otherwise) {
            return new Step<>(() -> holderLive.getAsBoolean()
                                    ? none()
                                    : some(otherwise),
                              action,
                              effect,
                              promise());
        }

        static <T> Step<T> step(Fn1<Promise<T>, PgConnection> action) {
            return step(Result::unitResult, action, Step::noEffect);
        }

        private static <T> Option<Result<T>> refusal(Result<Unit> admitted) {
            return admitted.fold(cause -> some(cause.result()), _ -> none());
        }

        private static <T> Unit noEffect(Result<T> result) {
            return unit();
        }

        /// A supplied action that throws (a blank SQL text, for one) is a partial operation at the driver boundary:
        /// lifting it keeps the step's outcome, and so the release, on the single completion path.
        Promise<T> runOn(PgConnection connection) {
            return Result.lift(SqlError::fromThrowable,
                               () -> action.apply(connection))
                         .fold(Cause::promise, started -> started);
        }
    }

    LogicalConnection(PgTransactionPool pool, DataConverter dataConverter) {
        this.pool = pool;
        this.dataConverter = dataConverter;
    }

    @Override
    public Promise<Unit> script(BiConsumer<Map<String, PgColumn>, PgColumn[]> onColumns,
                                Consumer<PgRow> onRow,
                                Consumer<Integer> onAffected,
                                String sql) {
        return submit(Step.step(connection -> connection.script(onColumns, onRow, onAffected, sql)));
    }

    @Override
    public Promise<Integer> query(BiConsumer<Map<String, PgColumn>, PgColumn[]> onColumns,
                                  Consumer<PgRow> onRow,
                                  String sql,
                                  Object... params) {
        return submit(Step.step(connection -> connection.query(onColumns, onRow, sql, params)));
    }

    /// Parses the statement on the current physical and leaves it in that physical's statement cache.
    @Override
    public Promise<? extends PreparedStatement> prepareStatement(String sql, Oid... parametersTypes) {
        return submit(Step.step(connection -> prepareIntoCache(connection, sql, parametersTypes))).map(LogicalPreparedStatement::new);
    }

    private static Promise<String> prepareIntoCache(PgConnection connection, String sql, Oid[] parametersTypes) {
        return connection.prepareStatement(sql, parametersTypes)
                         .flatMap(PreparedStatement::close)
                         .map(_ -> sql);
    }

    private class LogicalPreparedStatement implements PreparedStatement {
        private final String sql;

        LogicalPreparedStatement(String sql) {
            this.sql = sql;
        }

        @Override
        public Promise<PgResultSet> query(Object... params) {
            return submit(Step.step(connection -> queryOn(connection, params)));
        }

        private Promise<PgResultSet> queryOn(PgConnection connection, Object[] params) {
            return connection.prepareStatement(sql,
                                               dataConverter.assumeTypes(params))
                             .flatMap(statement -> queryAndClose(statement, params));
        }

        @Override
        public Promise<Integer> fetch(BiConsumer<Map<String, PgColumn>, PgColumn[]> onColumns,
                                      Consumer<PgRow> processor,
                                      Object... params) {
            return submit(Step.step(connection -> fetchOn(connection, onColumns, processor, params)));
        }

        private Promise<Integer> fetchOn(PgConnection connection,
                                         BiConsumer<Map<String, PgColumn>, PgColumn[]> onColumns,
                                         Consumer<PgRow> processor,
                                         Object[] params) {
            return connection.prepareStatement(sql,
                                               dataConverter.assumeTypes(params))
                             .flatMap(statement -> fetchAndClose(statement, onColumns, processor, params));
        }

        /// Holds nothing: the parsed statement belongs to whichever physical's cache parsed it, and every execution
        /// closes its physical statement (back into that cache) before its step ends. So no step runs here, in any
        /// state, including after the connection closed.
        @Override
        public Promise<Unit> close() {
            return Promise.unitPromise();
        }
    }

    /// Closing a physical statement returns it to its connection's cache (or closes it on the server when the cache is
    /// off); a close failure takes precedence over the execution's outcome, as in [PgConnection#query].
    private static Promise<PgResultSet> queryAndClose(PreparedStatement statement, Object[] params) {
        return statement.query(params)
                        .fold(result -> closeThen(statement, result));
    }

    private static Promise<Integer> fetchAndClose(PreparedStatement statement,
                                                  BiConsumer<Map<String, PgColumn>, PgColumn[]> onColumns,
                                                  Consumer<PgRow> processor,
                                                  Object[] params) {
        return statement.fetch(onColumns, processor, params)
                        .fold(result -> closeThen(statement, result));
    }

    private static <T> Promise<T> closeThen(PreparedStatement statement, Result<T> result) {
        return statement.close()
                        .flatMap(_ -> resolved(result));
    }

    /// Opens a transaction level: `BEGIN` when none is open, otherwise a savepoint one level deeper, so the number of
    /// open levels on the server and here stay equal.
    @Override
    public Promise<Transaction> begin() {
        return submit(beginStep(Result::unitResult)).map(Transaction.class::cast);
    }

    private Step<LogicalTransaction> beginStep(Supplier<Result<Unit>> admissible) {
        return Step.step(admissible, this::openLevel, this::pushLevel);
    }

    private Promise<LogicalTransaction> openLevel(PgConnection connection) {
        var level = new LogicalTransaction(locked(openLevels::size) + 1);

        return connection.completeScript(level.openSql())
                         .map(_ -> level);
    }

    private Result<LogicalTransaction> pushLevel(Result<LogicalTransaction> result) {
        return result.onSuccess(openLevels::push);
    }

    /// The handle the physical returns is dropped: the subscription is kept as its channel and handler, so ending it
    /// needs no handle bound to that physical.
    @Override
    public Promise<Listening> subscribe(String channel, Consumer<String> onNotification) {
        var subscription = new LogicalListening(channel, onNotification);

        return submit(Step.step(Result::unitResult,
                                connection -> connection.subscribe(channel, onNotification)
                                                        .map(_ -> subscription),
                                result -> result.onSuccess(liveSubscriptions::add))).map(Listening.class::cast);
    }

    /// One subscription, equal only to itself: two subscribes with the same channel and handler are two holders.
    private final class LogicalListening implements Listening {
        private final String channel;
        private final Consumer<String> onNotification;

        LogicalListening(String channel, Consumer<String> onNotification) {
            this.channel = channel;
            this.onNotification = onNotification;
        }

        /// No longer live when the step starts (already ended, or ended by a close), it settles with success: the
        /// LISTEN it named is gone, and the physical it pinned may be serving another logical connection by now.
        @Override
        public Promise<Unit> unlisten() {
            return submit(Step.whileHeld(this::isLive,
                                         this::unlistenOn,
                                         result -> result.onSuccess(_ -> liveSubscriptions.remove(this)),
                                         Result.unitResult()));
        }

        private boolean isLive() {
            return liveSubscriptions.contains(this);
        }

        private Promise<Unit> unlistenOn(PgConnection connection) {
            return connection.unlisten(channel, onNotification);
        }
    }

    /// Refuses every later operation. Steps admitted before the close still run; then an open transaction is rolled
    /// back and live subscriptions are ended on the held physical, and it is given up. The close reports a failure of
    /// that cleanup, and the physical is then discarded instead of pooled: its transaction and LISTEN state is unknown.
    /// With no open level and no live subscription when the cleanup's turn comes, the close succeeds without borrowing
    /// or sending anything.
    @Override
    public Promise<Unit> close() {
        var cleanup = Step.whileHeld(this::anyHolder, this::cleanUp, this::forgetHolders, Result.unitResult());

        locked(() -> admitClose(cleanup)).run();

        return cleanup.outcome();
    }

    private Runnable admitClose(Step<Unit> cleanup) {
        closed = true;

        return startIfIdle(cleanup);
    }

    private boolean anyHolder() {
        return !openLevels.isEmpty() || !liveSubscriptions.isEmpty();
    }

    private Promise<Unit> cleanUp(PgConnection connection) {
        var levelsOpen = locked(() -> !openLevels.isEmpty());
        var subscriptions = locked(() -> List.copyOf(liveSubscriptions));

        return rollbackIfOpen(connection, levelsOpen).flatMap(_ -> unlistenAll(connection, subscriptions));
    }

    private static Promise<Unit> rollbackIfOpen(PgConnection connection, boolean levelsOpen) {
        return levelsOpen
               ? connection.completeScript("ROLLBACK")
                           .mapToUnit()
               : Promise.unitPromise();
    }

    private static Promise<Unit> unlistenAll(PgConnection connection, List<LogicalListening> subscriptions) {
        return Promise.allOf(subscriptions.stream()
                                          .map(subscription -> subscription.unlistenOn(connection))
                                          .toList())
                      .flatMap(LogicalConnection::allUnlistened);
    }

    private static Promise<Unit> allUnlistened(List<Result<Unit>> results) {
        return Result.allOf(results)
                     .mapToUnit()
                     .async();
    }

    private Unit forgetHolders(Result<Unit> cleanup) {
        openLevels.clear();
        liveSubscriptions.clear();

        return discardIfFailed(cleanup);
    }

    /// One rule for the session state a failed command leaves unknown: a failed transaction-ending command (an outer
    /// `COMMIT`/`ROLLBACK`, or the close's cleanup) has the physical discarded, not pooled, when it is given up. The
    /// mark is cleared at that hand-back, so a physical borrowed later is pooled as usual.
    private Unit discardIfFailed(Result<Unit> ending) {
        discardOnReturn = discardOnReturn || ending.isFailure();

        return unit();
    }

    @Override
    public boolean isConnected() {
        return locked(() -> !closed);
    }

    private <T> Promise<T> submit(Step<T> step) {
        locked(() -> admit(step)).run();

        return step.outcome();
    }

    private <T> Runnable admit(Step<T> step) {
        return closed
               ? () -> step.outcome()
                           .resolve(CLOSED.result())
               : startIfIdle(step);
    }

    private Runnable startIfIdle(Step<?> step) {
        waiting.addLast(step);

        return running
               ? NO_OP
               : startNext();
    }

    /// The single transition point, called under `guard` whenever no step is running: start the next waiting step on
    /// the held physical (or borrow one for it), or, with nothing waiting, return the physical when no holder is left.
    /// A step that follows another starts on a fresh task, so a run of steps that complete at once (on a closed
    /// channel, for one) does not nest one call frame per step.
    private Runnable startNext() {
        running = !waiting.isEmpty();

        return running
               ? start(waiting.pollFirst())
               : returnIfUnheld();
    }

    private <T> Runnable start(Step<T> next) {
        return next.settledAtStart()
                   .get()
                   .fold(() -> runOrBorrow(next),
                         outcome -> settleUnstarted(next, outcome));
    }

    private <T> Runnable runOrBorrow(Step<T> next) {
        return physical.fold(() -> () -> borrowFor(next),
                             held -> () -> next.outcome()
                                               .async(_ -> runStep(next, held)));
    }

    /// Settles a step that never ran (refused, or nothing to act on): no holder changes, so its effect is not applied.
    private <T> Runnable settleUnstarted(Step<T> step, Result<T> outcome) {
        var continuation = startNext();

        return () -> settleAfter(step, outcome, continuation);
    }

    private Runnable returnIfUnheld() {
        if (!openLevels.isEmpty() || !liveSubscriptions.isEmpty()) {
            return NO_OP;
        }

        var held = physical;

        physical = none();

        return held.fold(() -> NO_OP, this::handBack);
    }

    private Runnable handBack(PgConnection connection) {
        var discard = discardOnReturn;

        discardOnReturn = false;

        return discard
               ? () -> pool.discardConnection(connection)
               : () -> pool.returnConnection(connection);
    }

    private <T> Promise<PgConnection> borrowFor(Step<T> step) {
        return pool.borrowConnection()
                   .onResult(result -> borrowed(step, result));
    }

    private <T> Result<PgConnection> borrowed(Step<T> step, Result<PgConnection> borrow) {
        return borrow.apply(cause -> settleAfter(step, cause.result(), locked(this::startNext)),
                            connection -> runStep(step, locked(() -> hold(connection))));
    }

    private PgConnection hold(PgConnection connection) {
        physical = some(connection);

        return connection;
    }

    private <T> Promise<T> runStep(Step<T> step, PgConnection connection) {
        return step.runOn(connection)
                   .onResult(result -> finish(step, result));
    }

    private <T> Unit finish(Step<T> step, Result<T> result) {
        return settleAfter(step, result, locked(() -> settleAndStartNext(step, result)));
    }

    private <T> Runnable settleAndStartNext(Step<T> step, Result<T> result) {
        step.effect().accept(result);

        return startNext();
    }

    /// Runs the follow-up transition (the next step, or the return) before completing the caller, so a caller that
    /// observes its outcome also observes the physical already handed on.
    private static <T> Unit settleAfter(Step<T> step, Result<T> result, Runnable continuation) {
        continuation.run();
        step.outcome().resolve(result);

        return unit();
    }

    private <T> T locked(Supplier<T> action) {
        guard.lock();
        try {
            return action.get();
        } finally {
            guard.unlock();
        }
    }

    /// One open transaction level; `depth` 1 is the `BEGIN`, deeper levels are savepoints. A level is open while it is
    /// on `openLevels`; ending a level also ends every level opened inside it.
    class LogicalTransaction implements Transaction {
        private final int depth;

        LogicalTransaction(int depth) {
            this.depth = depth;
        }

        private String openSql() {
            return depth == 1
                   ? "BEGIN"
                   : "SAVEPOINT sp_" + depth;
        }

        private Result<Unit> open() {
            return locked(() -> openLevels.contains(this))
                   ? Result.unitResult()
                   : ENDED.result();
        }

        @Override
        public Promise<Transaction> begin() {
            return submit(beginStep(this::open)).map(Transaction.class::cast);
        }

        @Override
        public Promise<Unit> commit() {
            return end(depth == 1
                       ? "COMMIT"
                       : "RELEASE SAVEPOINT sp_" + depth);
        }

        @Override
        public Promise<Unit> rollback() {
            return end(depth == 1
                       ? "ROLLBACK"
                       : "ROLLBACK TO SAVEPOINT sp_" + depth);
        }

        private Promise<Unit> end(String sql) {
            return submit(Step.step(this::open,
                                    connection -> connection.completeScript(sql)
                                                            .mapToUnit(),
                                    this::closeLevel));
        }

        /// The outer level is over whatever `COMMIT`/`ROLLBACK` reports (PostgreSQL ends the transaction either way),
        /// and when it failed the session's transaction state is unknown, so the physical is discarded when given up
        /// ([#discardIfFailed]); a savepoint level ends only when its release or rollback succeeded, so a failed one
        /// can still be rolled back.
        private Unit closeLevel(Result<Unit> result) {
            return depth == 1 || result.isSuccess()
                   ? popThrough(result)
                   : unit();
        }

        /// Reached with a failed `ending` only for the outer level (see [#closeLevel]).
        private Unit popThrough(Result<Unit> ending) {
            openLevels.removeIf(this::isThisOrInside);

            return discardIfFailed(ending);
        }

        private boolean isThisOrInside(LogicalTransaction level) {
            return level.depth >= depth;
        }

        @Override
        public Promise<Unit> close() {
            return commit().fold(this::handleException);
        }

        @Override
        public Connection getConnection() {
            return LogicalConnection.this;
        }

        @Override
        public Promise<Unit> script(BiConsumer<Map<String, PgColumn>, PgColumn[]> onColumns,
                                    Consumer<PgRow> onRow,
                                    Consumer<Integer> onAffected,
                                    String sql) {
            return submit(inLevel(connection -> connection.script(onColumns, onRow, onAffected, sql))).fold(this::handleException);
        }

        @Override
        public Promise<Integer> query(BiConsumer<Map<String, PgColumn>, PgColumn[]> onColumns,
                                      Consumer<PgRow> onRow,
                                      String sql,
                                      Object... params) {
            return submit(inLevel(connection -> connection.query(onColumns, onRow, sql, params))).fold(this::handleException);
        }

        private <T> Step<T> inLevel(Fn1<Promise<T>, PgConnection> action) {
            return Step.step(this::open, action, Step::noEffect);
        }

        private <T> Promise<T> handleException(Result<T> result) {
            return result.fold(this::rollbackThenFail, Promise::success);
        }

        private <T> Promise<T> rollbackThenFail(Cause cause) {
            return rollback().fold(_ -> cause.promise());
        }
    }
}
