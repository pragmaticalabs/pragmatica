// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.Locale;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;

import static org.pragmatica.lang.Result.success;

/// #2016 / #2731: ports for node tests that boot a real [AetherNode].
///
/// A node binds QUIC on its cluster port and SWIM on `port + SWIM_PORT_OFFSET`, both UDP, on the wildcard address.
/// The port is configuration, known to every peer before any node boots, so "bind port 0 and read it back" is not
/// available here; the port has to be chosen first and bound later. #2731: the old helper drew candidates from
/// `DatagramSocket(0)`, i.e. the kernel ephemeral range, and released them, so every outgoing socket on the host
/// competed for the port between the probe and the node's bind.
///
/// What an issued port carries, and the mechanism behind each part:
/// - **The kernel never autobinds it.** Candidates come from a WINDOW outside the host's ephemeral range, read at class
///   init (Linux `/proc/sys/net/ipv4/ip_local_port_range`, macOS `sysctl net.inet.ip.portrange.first/last`). Autobind
///   (`bind(0)`, an outgoing connect) draws only from that range. The window is the larger free span above the range's
///   top or below its bottom, clear of the fixed and probed test ports below [#FIXED_TEST_PORTS_TOP]. No window of at
///   least [#MIN_WINDOW_PORTS] ports, or an unreadable range: class init FAILS, naming the range. It never falls back.
/// - **No other cooperating allocator on the host issues it** while this JVM lives: every port the node binds is held
///   under an exclusive OS file lock, `/tmp/aether-test-ports/<port>.lock`, taken with `FileChannel.tryLock` and never
///   released. The OS drops the lock when the process dies (also on `kill -9`), so there is no stale-lock cleanup.
///   POSIX trap: closing ANY descriptor of a locked file drops this process's lock on it, so a file is opened at most
///   once per JVM (the `HELD` map, under the class monitor).
/// - **A lock file another user owns is still lockable.** Lock files are never deleted, so a host that two users test on keeps
///   files one of them cannot write. Whoever creates a file leaves it writable by every user; a file that is not writable all
///   the same (created before that, under the creator's umask) is taken with a SHARED lock on it, which excludes whoever can
///   write it, plus an exclusive lock on `<port>.foreign.lock`, which excludes the others who cannot. Reading such a file as
///   taken (the behaviour before this) left only the ports without one, and 200 draws could all be refused.
/// - **No socket held it at issue time:** cluster UDP, cluster TCP and SWIM UDP are probed on the wildcard address,
///   the address the node binds.
///
/// Residual, stated: a process that does not use the lock directory and binds an explicit port inside the window can
/// still take it (none now on the Linux default range, window 61000-65535; on macOS the window is 32768-49151, which contains `M1StreamLoadTest`'s 44000-46999. The #2731 grep of 61000-65535 found range-validation bounds and config-parse literals, and
/// `M1StreamLoadTest`'s default base 63000, which #2741 moved to 44000). The lock directory is a fixed path, not `java.io.tmpdir`, so forks with a
/// redirected tmpdir still meet.
public final class ClusterTestPorts {
    private static final int SWIM_OFFSET = CoreSwimHealthDetector.SWIM_PORT_OFFSET;
    private static final int MAX_PORT = 65_535;
    private static final int ATTEMPTS = 200;
    /// Everything up to the Linux ephemeral floor belongs to fixed and probed test ports: Ember's fixed span
    /// (~1030-32100, `TEST_PORT_ALLOCATION.md`), its probed pools and scans, the Forge preflight band, and
    /// `HierarchicalLoadedMovementTest`'s 32400-32600+.
    static final int FIXED_TEST_PORTS_TOP = 32_767;
    static final int MIN_WINDOW_PORTS = 1_000;
    static final Path LOCK_DIR = Path.of("/tmp/aether-test-ports");
    static final Window WINDOW = Window.choose(EphemeralRange.ofThisHost());
    private static final Map<Integer, List<FileChannel>> HELD = new ConcurrentHashMap<>();
    /// #2902: locks a TEST took ahead of an allocation attempt ([#reserve]); an attempt adopts them instead of racing for them.
    private static final Map<Integer, List<FileChannel>> RESERVED = new ConcurrentHashMap<>();

    static {
        prepareLockDir();
        System.err.println("ClusterTestPorts (#2731): ephemeral range " + WINDOW.ephemeral()
                           + "; issuing from " + WINDOW.first() + "-" + WINDOW.last()
                           + " (" + WINDOW.size() + " ports); locks under " + LOCK_DIR);
    }

    private ClusterTestPorts() {}

    /// The host's ephemeral range and where it was read from.
    record EphemeralRange(int first, int last, String source) {
        static EphemeralRange ofThisHost() {
            var linux = Path.of("/proc/sys/net/ipv4/ip_local_port_range");

            if (Files.isReadable(linux)) {
                return parse(read(linux), linux.toString());
            }
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
                return parse(sysctl("net.inet.ip.portrange.first", "net.inet.ip.portrange.last"),
                             "sysctl net.inet.ip.portrange.first/last");
            }
            throw new IllegalStateException("#2731: cannot read the ephemeral port range on " + System.getProperty("os.name")
                                            + " (no " + linux + ", not macOS); refusing to issue test ports");
        }

        static EphemeralRange parse(String text, String source) {
            var parts = text.trim().split("\\s+");

            if (parts.length != 2) {
                throw new IllegalStateException("#2731: unreadable ephemeral range '" + text + "' from " + source);
            }
            return new EphemeralRange(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), source);
        }

        @Override
        public String toString() {
            return first + "-" + last + " (" + source + ")";
        }

        /// Line-wise, never `Files.readString`: procfs reports size 0, and the size-driven read returned one byte ("3")
        /// on cloudbb-d1 (JDK 25).
        private static String read(Path path) {
            try {
                return String.join(" ", Files.readAllLines(path));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private static String sysctl(String... names) {
            var command = new java.util.ArrayList<>(java.util.List.of("sysctl", "-n"));

            command.addAll(java.util.List.of(names));
            try {
                var process = new ProcessBuilder(command).redirectErrorStream(true).start();
                var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

                if (process.waitFor() != 0) {
                    throw new IllegalStateException("#2731: " + command + " failed: " + out);
                }
                return out;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    /// The port window issued from: inclusive bounds, outside `ephemeral` and above [#FIXED_TEST_PORTS_TOP].
    record Window(int first, int last, EphemeralRange ephemeral) {
        static Window choose(EphemeralRange ephemeral) {
            var below = new Window(FIXED_TEST_PORTS_TOP + 1, ephemeral.first() - 1, ephemeral);
            var above = new Window(Math.max(ephemeral.last() + 1, FIXED_TEST_PORTS_TOP + 1), MAX_PORT, ephemeral);
            var larger = below.size() >= above.size() ? below : above;

            if (larger.size() < MIN_WINDOW_PORTS) {
                throw new IllegalStateException("#2731: no window of " + MIN_WINDOW_PORTS + " test ports outside the ephemeral range "
                                                + ephemeral + " and above the fixed test ports (<= " + FIXED_TEST_PORTS_TOP
                                                + "): below " + below.size() + ", above " + above.size());
            }
            return larger;
        }

        int size() {
            return Math.max(0, last - first + 1);
        }

        boolean contains(int port) {
            return port >= first && port <= last;
        }
    }

    enum Protocol {
        TCP,
        UDP
    }

    /// A probe that found `port` busy on `protocol`.
    record Busy(int port, Protocol protocol) {}

    /// #3471: why the allocator skipped a candidate: exactly one case per skip path, recorded at the site of the decision. A test
    /// control reads a skip as "a free port was refused" only through [ProbeBusy]; a skip for any other reason is a different
    /// mechanism and is never read as a refused free port.
    sealed interface SkipCause {
        /// The candidate (or its SWIM port) lies outside the [#WINDOW]; no lock was taken, no probe ran.
        record OutsideWindow() implements SkipCause {
            static OutsideWindow outsideWindow() {
                return new OutsideWindow();
            }
        }

        /// The lock step refused a port of the candidate: this JVM already holds it (issued, or reserved and not adopted), a lock file
        /// could not be opened, or another JVM holds the OS lock. No probe ran.
        record LockRefused() implements SkipCause {
            static LockRefused lockRefused() {
                return new LockRefused();
            }
        }

        /// At least one probe read a port of the candidate busy; `busy` holds EVERY such probe (the probes run on to completion, so a
        /// third party that also holds another port of the candidate only adds to the set). Never empty: [#probeBusy] refuses an empty
        /// set, so "no probe read it busy" cannot be recorded as this cause. A skip with this cause is correct whatever the port's state
        /// afterwards: a contender may take and release it inside the probe.
        record ProbeBusy(Set<Busy> busy) implements SkipCause {
            static final Cause NO_BUSY_PROBE = Causes.cause("no probe read the candidate busy");

            static Result<ProbeBusy> probeBusy(Set<Busy> busy) {
                return busy.isEmpty()
                       ? NO_BUSY_PROBE.result()
                       : success(new ProbeBusy(Set.copyOf(busy)));
            }
        }
    }

    /// #3471: the allocator turned `candidate` away, for `cause`.
    record Skip(int candidate, SkipCause cause) {
        static Skip skip(int candidate, SkipCause cause) {
            return new Skip(candidate, cause);
        }

        boolean probedBusy() {
            return cause instanceof SkipCause.ProbeBusy;
        }

        /// The probes that read a port busy; empty for every cause but [SkipCause.ProbeBusy].
        Set<Busy> busy() {
            return cause instanceof SkipCause.ProbeBusy(var busy)
                   ? busy
                   : Set.of();
        }
    }

    /// A cluster port whose cluster UDP, cluster TCP and SWIM UDP ports are locked for this JVM and were free at the call.
    public static int freeClusterPort() {
        return freeClusterPort(ClusterTestPorts::windowCandidate, false, new ArrayList<>());
    }

    /// Candidate source injected so a test can offer a taken or already-issued port and watch it be refused. Only this seam
    /// adopts a port a test [#reserve]d; the random draws of the public form never do.
    static int freeClusterPort(IntSupplier candidates) {
        return freeClusterPort(candidates, true, new ArrayList<>());
    }

    /// As [#freeClusterPort(IntSupplier)], appending a [Skip] to `skips` for every candidate it did not issue.
    static int freeClusterPort(IntSupplier candidates, List<Skip> skips) {
        return freeClusterPort(candidates, true, skips);
    }

    private static int freeClusterPort(IntSupplier candidates, boolean adoptReserved, List<Skip> skips) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            var candidate = candidates.getAsInt();

            if (!(WINDOW.contains(candidate) && WINDOW.contains(candidate + SWIM_OFFSET))) {
                skips.add(Skip.skip(candidate, SkipCause.OutsideWindow.outsideWindow()));
            } else if (claimAll(adoptReserved, skips, candidate, candidate + SWIM_OFFSET)) {
                return candidate;
            }
        }
        throw new IllegalStateException("no cluster port with free UDP, TCP and SWIM UDP in " + WINDOW.first() + "-"
                                        + WINDOW.last() + " after " + ATTEMPTS + " attempts (locks: " + LOCK_DIR + ")");
    }

    /// A port free on BOTH TCP and UDP, for a listener whose protocol (H1, H3, BOTH) the test does not fix. Not for a
    /// cluster port: that one also needs the SWIM port, see [#freeClusterPort].
    public static int freeTcpAndUdpPort() {
        return freeTcpAndUdpPort(ClusterTestPorts::windowCandidate, false, new ArrayList<>());
    }

    static int freeTcpAndUdpPort(IntSupplier candidates) {
        return freeTcpAndUdpPort(candidates, true, new ArrayList<>());
    }

    /// As [#freeTcpAndUdpPort(IntSupplier)], appending a [Skip] to `skips` for every candidate it did not issue.
    static int freeTcpAndUdpPort(IntSupplier candidates, List<Skip> skips) {
        return freeTcpAndUdpPort(candidates, true, skips);
    }

    private static int freeTcpAndUdpPort(IntSupplier candidates, boolean adoptReserved, List<Skip> skips) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            var candidate = candidates.getAsInt();

            if (!WINDOW.contains(candidate)) {
                skips.add(Skip.skip(candidate, SkipCause.OutsideWindow.outsideWindow()));
            } else if (claimAll(adoptReserved, skips, candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("no port free on both TCP and UDP in " + WINDOW.first() + "-" + WINDOW.last()
                                        + " after " + ATTEMPTS + " attempts (locks: " + LOCK_DIR + ")");
    }

    /// True when every port a node on `clusterPort` binds is free right now.
    public static boolean isFreeClusterPort(int clusterPort) {
        return udpFree(clusterPort) && tcpFree(clusterPort) && udpFree(clusterPort + SWIM_OFFSET);
    }

    static boolean udpFree(int port) {
        try (var socket = new DatagramSocket(null)) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(port));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    static boolean tcpFree(int port) {
        try (var socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(port));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /// A random port in the window; NOT claimed. Tests use it to find a port to occupy.
    static int windowCandidate() {
        return ThreadLocalRandom.current().nextInt(WINDOW.first(), WINDOW.last() + 1);
    }

    /// True when this JVM already holds the lock on `port` (issued, or part of an issued cluster port).
    static boolean heldHere(int port) {
        return HELD.containsKey(port) || RESERVED.containsKey(port);
    }

    /// #2902: takes the cross-JVM lock on every port and keeps it, so that no other allocator can issue them while a test occupies
    /// the sockets on them. Nothing is probed. A refusal (held here or by another JVM) takes nothing. An allocation attempt
    /// ([#freeClusterPort]) on a reserved port skips only the lock step: it probes the sockets, and on a refusal the reservation
    /// stays; on success the lock becomes the issued port's. Release what is left with [#unreserve].
    static synchronized boolean reserve(int... ports) {
        for (int i = 0; i < ports.length; i++) {
            if (heldHere(ports[i]) || !lock(ports[i], RESERVED)) {
                unreserve(java.util.Arrays.copyOf(ports, i));
                return false;
            }
        }
        return true;
    }

    /// Drops the reservation of every port in `ports` that is still reserved (an issued port is not touched).
    static synchronized void unreserve(int... ports) {
        for (int port : ports) {
            release(RESERVED.remove(port));
        }
    }

    /// Locks every port in `ports`, then probes them; on any refusal, releases what this call locked and records the [Skip] with its
    /// [SkipCause] (#3471): the lock step refused, or the probes that read a port busy.
    private static synchronized boolean claimAll(boolean adoptReserved, List<Skip> skips, int first, int... rest) {
        var ports = new int[rest.length + 1];

        ports[0] = first;
        System.arraycopy(rest, 0, ports, 1, rest.length);
        for (int i = 0; i < ports.length; i++) {
            if (!(adoptReserved && RESERVED.containsKey(ports[i])) && !lock(ports[i], HELD)) {
                releaseFirst(ports, i);
                skips.add(Skip.skip(first, SkipCause.LockRefused.lockRefused()));
                return false;
            }
        }
        return SkipCause.ProbeBusy.probeBusy(allBusy(ports))
                        .fold(_ -> issue(ports), busy -> refuse(ports, skips, first, busy));
    }

    /// No probe read a port busy: the locks become the issued port's.
    private static boolean issue(int[] ports) {
        adoptReserved(ports);
        return true;
    }

    /// A probe read a port busy: nothing stays locked, and the skip carries the probes.
    private static boolean refuse(int[] ports, List<Skip> skips, int first, SkipCause.ProbeBusy busy) {
        releaseFirst(ports, ports.length);
        skips.add(Skip.skip(first, busy));
        return false;
    }

    /// An issued port's lock lives in `HELD`, whether this call took it or a test reserved it first.
    private static void adoptReserved(int[] ports) {
        for (int port : ports) {
            var reserved = RESERVED.remove(port);

            if (reserved != null) {
                HELD.put(port, reserved);
            }
        }
    }

    /// Every probe that reads a port busy: cluster UDP and TCP of the first port, then each further port's UDP. Probes are not
    /// short-circuited, so the record cannot lose a busy protocol to an earlier one; the cost per skipped candidate is at most
    /// `ports.length + 1` socket binds (3 for a cluster port, 2 for a TCP+UDP port), against 1 to 3 before.
    private static Set<Busy> allBusy(int[] ports) {
        var busy = new LinkedHashSet<Busy>();

        if (!udpFree(ports[0])) {
            busy.add(new Busy(ports[0], Protocol.UDP));
        }
        if (!tcpFree(ports[0])) {
            busy.add(new Busy(ports[0], Protocol.TCP));
        }
        for (int i = 1; i < ports.length; i++) {
            if (!udpFree(ports[i])) {
                busy.add(new Busy(ports[i], Protocol.UDP));
            }
        }
        return busy;
    }

    private static void releaseFirst(int[] ports, int count) {
        for (int i = 0; i < count; i++) {
            release(HELD.remove(ports[i]));
        }
    }

    /// Caller holds the class monitor. Opens a lock file only when this JVM holds no descriptor for it (POSIX trap).
    private static boolean lock(int port, Map<Integer, List<FileChannel>> into) {
        if (heldHere(port)) {
            return false;
        }
        var file = LOCK_DIR.resolve(port + ".lock");
        var channels = Files.exists(file) && !Files.isWritable(file)
                       ? lockUnwritable(file, LOCK_DIR.resolve(port + ".foreign.lock"))
                       : lockExclusive(file).map(taken -> List.of(taken));

        channels.onPresent(taken -> into.put(port, taken));
        return channels.isPresent();
    }

    /// The exclusive companion first: it keeps out the others who cannot write `file` either, since shared locks on `file`
    /// do not exclude one another. The shared lock on `file` then keeps out whoever can write it.
    private static Option<List<FileChannel>> lockUnwritable(Path file, Path companion) {
        return lockExclusive(companion).flatMap(held -> lockShared(file).map(shared -> List.of(held, shared))
                                                                  .onEmpty(() -> closeQuietly(held)));
    }

    /// Creates `file` if absent and leaves it writable by every user. Empty when it cannot be opened or is locked.
    private static Option<FileChannel> lockExclusive(Path file) {
        try {
            var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);

            openToEveryUser(file);
            return lockOrClose(channel, false);
        } catch (IOException e) {
            return Option.empty();  // read as taken, which is the safe answer
        }
    }

    private static Option<FileChannel> lockShared(Path file) {
        try {
            return lockOrClose(FileChannel.open(file, StandardOpenOption.READ), true);
        } catch (IOException e) {
            return Option.empty();  // read as taken, which is the safe answer
        }
    }

    private static Option<FileChannel> lockOrClose(FileChannel channel, boolean shared) {
        FileLock lock;
        try {
            lock = channel.tryLock(0L, Long.MAX_VALUE, shared);
        } catch (IOException | OverlappingFileLockException e) {
            lock = null;
        }
        if (lock == null) {
            closeQuietly(channel);
            return Option.empty();
        }
        return Option.some(channel);
    }

    /// Only the owner may change the mode; for anyone else the file is already writable, or it would not have opened.
    private static void openToEveryUser(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-rw-"));
        } catch (IOException | UnsupportedOperationException e) {
            // not the owner, or no POSIX attributes
        }
    }

    private static void release(List<FileChannel> channels) {
        if (channels != null) {
            channels.forEach(ClusterTestPorts::closeQuietly);
        }
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException e) {
            // closing releases the lock; nothing else to do
        }
    }

    private static void prepareLockDir() {
        try {
            Files.createDirectories(LOCK_DIR);
        } catch (IOException e) {
            throw new UncheckedIOException("#2731: cannot create the test-port lock directory " + LOCK_DIR, e);
        }
        try {
            Files.setPosixFilePermissions(LOCK_DIR, PosixFilePermissions.fromString("rwxrwxrwx"));
        } catch (IOException | UnsupportedOperationException e) {
            // another user created it, or no POSIX attributes: locking still works for whoever can write there
        }
    }
}
