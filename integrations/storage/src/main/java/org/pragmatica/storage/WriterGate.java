package org.pragmatica.storage;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;


/// Decides when a storage volume may be given up: not before the last write to it has ended. A volume released while a log
/// on it is still open can be taken by a second process, and the two then overwrite each other's files.
///
/// Every writer holds a [Permit]. [#close] refuses new permits and closes the logs that still hold one; when the gate is closed
/// and no permit is out, `release` runs, once.
///
/// **What earns the guarantee.**
/// - A log holds its permit from before its file is opened until [AppendLog#close] has returned, on every path: the permit
///   belongs to the log, so whoever closes the log returns it.
/// - Permits are objects removed by identity, never a count: a log is often closed twice, and a second return must not
///   stand in for the permit of another log that is still open.
/// - Closing the gate and tying an opened log to its permit take the same monitor. Either the close sees the log and closes
///   it, or the opener sees the closed gate and closes the log itself.
///
/// **What it does not establish.** A writer that takes no permit is not waited for. A log whose close never returns keeps
/// the volume held until the process ends; that is the safe side, since such a log may still write.
public final class WriterGate {
    private final Object monitor = new Object();
    private final Supplier<Unit> release;
    /// Permits that are out, oldest first; guarded by `monitor`, as are the two flags.
    private final Set<Permit> permits = new LinkedHashSet<>();
    private boolean closed;
    private boolean settled;

    private WriterGate(Supplier<Unit> release) {
        this.release = release;
    }

    /// A gate that runs `release` once it is closed and no permit is out. It runs on the thread that closes the gate or
    /// returns the last permit.
    public static WriterGate writerGate(Supplier<Unit> release) {
        return new WriterGate(release);
    }

    /// A gate for storage whose volume nobody claims: it has nothing to release.
    static WriterGate unguarded() {
        return writerGate(Unit::unit);
    }

    /// The gate is closed, for good, so `writer` may not write.
    public record Closed(String writer) implements Cause.Terminal {
        static Closed closed(String writer) {
            return new Closed(writer);
        }

        @Override
        public String message() {
            return "Storage is closed to writers; refused: " + writer;
        }
    }

    /// The right of one writer to write to the volume until it gives the permit back.
    public static final class Permit {
        private final WriterGate gate;
        private final String writer;
        private Option<AppendLog> openLog = none();  // guarded by the gate's monitor

        private Permit(WriterGate gate, String writer) {
            this.gate = gate;
            this.writer = writer;
        }

        /// [WriterGate#whilePermitted] at the gate this permit is of.
        <T> Result<T> whilePermitted(String writer, Supplier<Result<T>> operation) {
            return gate.whilePermitted(writer, operation);
        }

        /// Ends the write. Giving a permit back again changes nothing.
        public Unit giveBack() {
            return gate.takeBack(this);
        }
    }

    /// What the gate knows of its writers at one moment, for a refusal message, never for a decision. `oldestWriter` is the writer whose
    /// permit has been out longest, a log by its file's path; empty when no permit is out.
    public record Status(boolean closed, Option<String> oldestWriter) {
        static Status status(boolean closed, Option<String> oldestWriter) {
            return new Status(closed, oldestWriter);
        }
    }

    /// The gate's [Status] now.
    public Status status() {
        synchronized (monitor) {
            return Status.status(closed,
                                 Option.from(permits.stream().map(permit -> permit.writer).findFirst()));
        }
    }

    /// A permit for `writer`, a name for messages; [Closed] once the gate is closed.
    public Result<Permit> permit(String writer) {
        synchronized (monitor) {
            return closed
                   ? Closed.closed(writer).result()
                   : Result.success(admit(writer));
        }
    }

    /// Runs `operation` under a permit that ends with it, however it ends; [Closed], and `operation` never runs, once the gate is
    /// closed. The permit covers what `operation` does before it returns: work it starts on another thread needs its own.
    public <T> Result<T> whilePermitted(String writer, Supplier<Result<T>> operation) {
        return permit(writer).flatMap(permit -> endingWith(permit, operation));
    }

    /// Refuses every later [#permit] and closes the logs that hold one, each on its own thread: a log whose close blocks delays
    /// neither the caller nor the other logs. Closing again changes nothing.
    public Unit close() {
        shut().forEach(WriterGate::closeOffThread);

        return settle();
    }

    private static <T> Result<T> endingWith(Permit permit, Supplier<Result<T>> operation) {
        try {
            return operation.get();
        } finally {
            permit.giveBack();
        }
    }

    /// Opens the log at `file` with `opener` under a permit that the log returns when it closes. The permit is taken first, so a
    /// closed gate leaves the volume untouched. An open that does not succeed returns it here, whatever it throws.
    Result<AppendLog> openLog(Path file, Supplier<Result<AppendLog>> opener) {
        return permit(file.toString()).flatMap(permit -> openUnder(permit, opener));
    }

    // `lift` rethrows a `VirtualMachineError`, so only `finally` sees every way an open ends without a log.
    private Result<AppendLog> openUnder(Permit permit, Supplier<Result<AppendLog>> opener) {
        var handedOut = false;

        try {
            var result = Result.lift(Causes::fromThrowable, opener::get)
                               .flatMap(opened -> opened)
                               .flatMap(opened -> handOut(permit,
                                                          opened.holding(permit)));

            handedOut = result.isSuccess();

            return result;
        } finally {
            if (!handedOut) {
                permit.giveBack();
            }
        }
    }

    private Result<AppendLog> handOut(Permit permit, AppendLog opened) {
        return recordUnlessClosed(permit, opened)
               ? Result.success(opened)
               : refuseOpened(permit, opened);
    }

    private static Result<AppendLog> refuseOpened(Permit permit, AppendLog opened) {
        opened.close();

        return Closed.closed(permit.writer).result();
    }

    private boolean recordUnlessClosed(Permit permit, AppendLog opened) {
        synchronized (monitor) {
            permit.openLog = some(opened);

            return ! closed;
        }
    }

    private Permit admit(String writer) {
        var permit = new Permit(this, writer);

        permits.add(permit);

        return permit;
    }

    private List<AppendLog> shut() {
        synchronized (monitor) {
            closed = true;

            return permits.stream()
                          .flatMap(permit -> permit.openLog.stream())
                          .toList();
        }
    }

    private static Unit closeOffThread(AppendLog open) {
        Thread.ofVirtual().name("writer-gate-close").start(open::close);

        return unit();
    }

    private Unit takeBack(Permit permit) {
        synchronized (monitor) {
            permits.remove(permit);
        }

        return settle();
    }

    /// Runs outside the monitor: `release` takes the claim's own lock.
    private Unit settle() {
        return settlesNow()
               ? release.get()
               : unit();
    }

    private boolean settlesNow() {
        synchronized (monitor) {
            var last = closed && permits.isEmpty() && !settled;

            settled = settled || last;

            return last;
        }
    }
}
