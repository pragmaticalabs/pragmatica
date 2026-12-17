// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.lang;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #2108 guard: a Cause type whose `message()` embeds another cause's text must derive its client text from that cause's
/// `clientMessage()`, which is what `Cause.Wrapped` and a `clientMessage()` declaration both do (#3723). A type that does
/// neither hands its client the text its held cause hides: a stack trace, an origin chain. The scan reads every main
/// source file of the repository (the working directory is the `core` module, the repository root is its parent) and is
/// backed by scanner controls: a violating synthetic type is flagged, a compliant one is not, and the real scan must have
/// reached a minimum number of types, bodies and construction sites, or an empty result proves nothing.
///
/// A type may stay off the failure list only through [#ALLOWED], which carries a reason per entry. Each entry must still be
/// a real hit, so fixing a type obliges removing its entry.
class CauseClientTextGuardTest {
    private static final Path REPOSITORY_ROOT = Path.of("..");

    private static final String FROZEN_STREAMS = "FROZEN (#2108 plan): stream engine type; its message()/stored detail embeds a cause, fixed in the stream follow-up";
    private static final String FROZEN_RABIA = "FROZEN (#2108 plan): Rabia persistence type; its message() embeds a cause, fixed in the consensus follow-up";
    private static final String FROZEN_SWIM = "FROZEN (#2108 plan): SWIM membership type; its message() embeds a caught throwable, fixed in the membership follow-up";

    /// Qualified type name to the reason it may embed a cause's text without a client text of its own.
    private static final Map<String, String> ALLOWED = allowed();

    private static Map<String, String> allowed() {
        var allowed = new TreeMap<String, String>();

        List.of("ClusterReplication.ClusterEventsFactorsRefused",
                "ReplicationPreflight.ReplicationPreflightFailure",
                "StreamValidationFailures",
                "TopicSectionPreflight.TopicSectionRefused",
                "StreamError.ReplicationRefused",
                "StreamError.PartitionFailStopped",
                "FailoverRecoveryError.CatchupFailed",
                "TopicConfigError.ReplicationRefused",
                "EntityLogError.FoldFailed",
                "EntityLogError.ReplicationBarrierUnmet",
                "StreamPublisher.StreamPublisherError.PrecedingEventFailed",
                "StreamConfigParser.RefusedSection",
                "StreamDeclarationError.ReplicationRefused",
                "EntityProvisioningError.ReplicationRefused",
                "EntityProvisioningError.LogUnavailable").forEach(name -> allowed.put(name, FROZEN_STREAMS));
        List.of("PersistenceError.IoFailure", "PersistenceError.DeserializationFailed")
            .forEach(name -> allowed.put(name, FROZEN_RABIA));
        List.of("GossipEncryptionError.EncryptionFailed",
                "GossipEncryptionError.DecryptionFailed",
                "SwimError.TransportFailure",
                "SwimError.ShutdownFailed",
                "SwimError.SerializationFailure").forEach(name -> allowed.put(name, FROZEN_SWIM));
        List.of("DlqStreamSink.UndecodableDeadLetter",
                "StorageFactory.StreamDiskTierUnavailable",
                "StreamError.RepairPreserveFailed",
                "StreamValidationFailure").forEach(name -> allowed.put(name, FROZEN_STREAMS));

        return allowed;
    }

    private static final String HEADER = "package demo;\nimport org.pragmatica.lang.Cause;\nimport org.pragmatica.lang.utils.Causes;\n";

    private static Set<String> flagged(String... sources) {
        var files = new TreeMap<String, String>();

        for (var i = 0; i < sources.length; i++) {
            files.put("demo/src/main/java/demo/Source" + i + ".java", HEADER + sources[i]);
        }

        var names = new TreeSet<String>();

        CauseClientTextScanner.scan(files).hits().forEach(hit -> names.add(hit.qualifiedName()));

        return names;
    }

    // ---- scanner controls: A-form

    @Test
    void scanner_flagsAnEmbeddedCauseMessage_control() {
        assertThat(flagged("""
            record Broken(Cause cause) implements Cause {
                public String message() { return "x: " + cause.message(); }
            }
            """)).containsExactly("Broken");
    }

    @Test
    void scanner_flagsAThrowableEmbed_control() {
        assertThat(flagged("""
            record Broken(Throwable cause) implements Cause {
                public String message() { return "x: " + Causes.fromThrowable(cause).message(); }
            }
            record Concatenated(Throwable cause) implements Cause {
                public String message() { return "x: " + Causes.fromThrowable(cause); }
            }
            """)).containsExactly("Broken", "Concatenated");
    }

    @Test
    void scanner_flagsAMethodReferenceEmbed_control() {
        assertThat(flagged("""
            record Broken(java.util.List<Cause> causes) implements Cause {
                public String message() { return causes.stream().map(Cause::message).toList().toString(); }
            }
            """)).containsExactly("Broken");
    }

    @Test
    void scanner_flagsANestedTypeInsideACompliantOuter_control() {
        assertThat(flagged("""
            sealed interface Outer extends Cause {
                record Inner(Cause cause) implements Outer {
                    public String message() { return "x: " + cause.message(); }
                }
                record Fine(String message) implements Outer {}
            }
            """)).containsExactly("Outer.Inner");
    }

    @Test
    void scanner_passesAWrappedType_control() {
        assertThat(flagged("""
            record Fine(Cause origin) implements Cause.Wrapped {
                public String message() { return "x: " + origin.message(); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesADeclaredClientMessage_control() {
        assertThat(flagged("""
            record Fine(Cause cause) implements Cause {
                public String message() { return "x: " + cause.message(); }
                public String clientMessage() { return "x: " + cause.clientMessage(); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesAClientMessageComponent_control() {
        assertThat(flagged("""
            record Fine(Cause origin, String message, String clientMessage) implements Cause {
                public String message() { return "x: " + origin.message(); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesAClientMessageInheritedFromASupertype_control() {
        assertThat(flagged("""
            interface Base extends Cause {
                default String clientMessage() { return "fixed"; }
            }
            record Fine(Cause cause) implements Base {
                public String message() { return "x: " + cause.message(); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesAnHttpErrorStyleSupertypeChain_control() {
        assertThat(flagged("""
            interface HttpLike extends Cause {
                default String clientMessage() { return "status"; }
            }
            sealed interface Domain extends HttpLike {
                record Fine(Cause cause) implements Domain {
                    public String message() { return "x: " + cause.message(); }
                }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_ignoresCommentsAndStrings_control() {
        assertThat(flagged("""
            record Fine(Cause cause) implements Cause {
                public String message() {
                    // cause.message() would leak
                    /* cause.message() */
                    return "cause.message() Causes.fromThrowable(" + "}";
                }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_ignoresSelfReferenceAndNonCauseTypes_control() {
        assertThat(flagged("""
            record Fine(String message) implements Cause {
                public String message() { return "prefix " + this.message(); }
            }
            record Plain(Object value) {
                public String message() { return value.toString() + other().message(); }
                Plain other() { return this; }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_resolvesASharedSimpleNameInTheSameFile_control() {
        assertThat(flagged("""
            interface AError extends Cause {
                record Failed(Cause cause) implements AError {
                    public String message() { return "a: " + cause.message(); }
                }
            }
            """,
                           """
            interface BError extends Cause {
                record Failed(Cause origin) implements BError, Cause.Wrapped {
                    public String message() { return "b: " + origin.message(); }
                }
            }
            """)).containsExactly("AError.Failed");
    }

    // ---- scanner controls: B-form

    @Test
    void scanner_flagsAStoredMessageBuiltFromACauseMessage_control() {
        assertThat(flagged("""
            record Detail(String message) implements Cause {
                static Detail detail(Cause cause) { return new Detail("x: " + cause.message()); }
            }
            """)).containsExactly("Detail");
    }

    @Test
    void scanner_flagsAStoredMessageBuiltThroughTheFactoryAndTheTypeNamedFactory_control() {
        assertThat(flagged("""
            record ViaFactory(String message) implements Cause {
                static final org.pragmatica.lang.Functions.Fn1<ViaFactory, String> FACTORY = m -> new ViaFactory(m);
            }
            record ViaNamed(String message) implements Cause {
                static ViaNamed viaNamed(String message) { return new ViaNamed(message); }
            }
            final class Use {
                static Cause one(Cause cause) { return ViaFactory.FACTORY.apply(cause.message()); }
                static Cause two(Cause cause) { return ViaNamed.viaNamed(cause.message()); }
            }
            """)).containsExactly("ViaFactory", "ViaNamed");
    }

    @Test
    void scanner_passesAStoredMessageWithAClientText_control() {
        assertThat(flagged("""
            record Fine(String message, String clientMessage) implements Cause {
                static Fine fine(Cause cause) { return new Fine("x: " + cause.message(), "x: " + cause.clientMessage()); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesAStoredMessageBuiltFromPlainText_control() {
        assertThat(flagged("""
            record Fine(String message) implements Cause {
                static Fine fine(String key) { return new Fine("missing " + key); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_doesNotMistakeAnotherTypeWithTheSameNameForTheViolator_control() {
        assertThat(flagged("""
            record Failed(String message) implements Cause {}
            """,
                           """
            record Failed(String message, String clientMessage) implements Cause {}
            final class Use {
                static Cause build(Cause cause) { return new Failed(cause.message(), "fixed"); }
            }
            """)).isEmpty();
    }

    // ---- scanner controls: a value is not another cause's text

    @Test
    void scanner_passesAReceiverDeclaredAsAValueTypeByAnAccessorMethod_control() {
        assertThat(flagged("""
            record ServerResponse(String code, String message) {}
            sealed interface ServerError extends Cause {
                ServerResponse response();
                default String message() { return "server said " + response().message(); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesAReceiverTakenFromAListOfAnImportedLibraryType_control() {
        assertThat(flagged("""
            import lib.diagnostic.Diagnostic;
            record ParseError(java.util.List<Diagnostic> diagnostics) implements Cause {
                public String message() {
                    var first = diagnostics.getFirst();
                    return "expected " + first.message();
                }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesATypeReferenceToAValueRecordInAStoredMessage_control() {
        assertThat(flagged("""
            record Body(String code, String message) {}
            record ApiError(String message) implements Cause {
                static ApiError apiError(java.util.Optional<Body> body) { return new ApiError(body.map(Body::message).orElse("none")); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_stillFlagsACauseTypedReceiverAndAnUnresolvedOne_control() {
        assertThat(flagged("""
            record Held(Cause inner) implements Cause {
                public String message() { return "x: " + inner.message(); }
            }
            record Inferred(java.util.List<Object> items) implements Cause {
                public String message() { var first = items.getFirst(); return "x: " + first.message(); }
            }
            record Generic<C>(C inner) implements Cause {
                public String message() { return "x: " + inner.message(); }
            }
            record ByReference(Cause inner) implements Cause {
                public String message() { return java.util.Optional.of(inner).map(Cause::message).orElse(""); }
            }
            """)).containsExactly("ByReference", "Generic", "Held", "Inferred");
    }

    // ---- scanner controls: Throwable text (C-2108-2)

    private static Set<String> formsAt(String path, String source) {
        var forms = new TreeSet<String>();

        CauseClientTextScanner.scan(Map.of(path, HEADER + source)).hits().forEach(hit -> forms.add(hit.form()));

        return forms;
    }

    private static Set<String> formsOf(String source) {
        return formsAt("demo/src/main/java/demo/Source.java", source);
    }

    @Test
    void scanner_flagsAMessageBuiltFromThrowableText_control() {
        assertThat(formsOf("""
            record Broken(Throwable cause) implements Cause {
                public String message() { return "x: " + cause.getMessage(); }
            }
            """)).containsExactly("T");
    }

    @Test
    void scanner_flagsAWrappedTypeFormattingThrowableText_control() {
        assertThat(formsOf("""
            record Broken(Cause origin, Throwable cause) implements Cause.Wrapped {
                public String message() { return "x: " + cause.getLocalizedMessage(); }
            }
            """)).containsExactly("T");
    }

    @Test
    void scanner_passesAThrowableMessageWithADeclaredClientText_control() {
        assertThat(formsOf("""
            record Fine(Throwable cause) implements Cause {
                public String message() { return "x: " + cause.getMessage(); }
                public String clientMessage() { return "x failed"; }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_flagsThrowableTextHandedToACauseConstructor_control() {
        assertThat(formsOf("""
            record Detail(String message) implements Cause {}
            final class Use {
                static Cause one(Exception e) { return new Detail("x: " + e.getMessage()); }
            }
            """)).containsExactly("C");
    }

    @Test
    void scanner_passesThrowableTextHandedToATypeWithAClientText_control() {
        assertThat(formsOf("""
            record Fine(String message) implements Cause {
                public String clientMessage() { return "x failed"; }
            }
            final class Use {
                static Cause one(Exception e) { return new Fine("x: " + e.getMessage()); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_flagsThrowableTextHandedToCausesCause_control() {
        assertThat(formsOf("""
            final class Use {
                static Cause one(Exception e) { return Causes.cause("x: " + e.getMessage()); }
            }
            """)).containsExactly("S");
    }

    @Test
    void scanner_passesCausesCauseWithFixedText_control() {
        assertThat(formsOf("""
            final class Use {
                static Cause one(Exception e) { return Causes.cause("x failed"); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_flagsACauseMessageWrittenByAnHttpClass_control() {
        assertThat(formsAt("demo/src/main/java/demo/routes/Route.java", """
            final class Route {
                static String body(Cause cause) { return "error: " + cause.message(); }
            }
            """)).containsExactly("W");
    }

    @Test
    void scanner_flagsACauseMessageReferenceWrittenByAnHttpClass_control() {
        assertThat(formsAt("demo/src/main/java/demo/http/Route.java", """
            final class Route {
                static String body(java.util.Optional<Cause> cause) { return cause.map(Cause::message).orElse(""); }
            }
            """)).containsExactly("W");
    }

    @Test
    void scanner_passesAClientMessageWrittenByAnHttpClass_control() {
        assertThat(formsAt("demo/src/main/java/demo/routes/Route.java", """
            final class Route {
                static String body(Cause cause) { return cause.clientMessage(); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesALogLineInAnHttpClass_control() {
        assertThat(formsAt("demo/src/main/java/demo/routes/Route.java", """
            final class Route {
                static void log(Cause cause, org.slf4j.Logger log) { log.warn("failed: {}", cause.message()); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_ignoresACauseMessageOutsideTheClientPackages_control() {
        assertThat(formsAt("demo/src/main/java/demo/engine/Engine.java", """
            final class Engine {
                static String text(Cause cause) { return cause.message(); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesAStatusReasonPhraseInAnHttpClass_control() {
        assertThat(formsAt("demo/src/main/java/demo/http/Route.java", """
            final class Route {
                static String text(HttpStatus status) { return status.message() + HttpStatus.NOT_FOUND.message(); }
            }
            """)).isEmpty();
    }

    // ---- the real scan

    @Test
    void realScan_reachesTheRepository() throws IOException {
        var result = CauseClientTextScanner.scan(CauseClientTextScanner.readMainSources(REPOSITORY_ROOT));

        assertThat(result.typeCount()).as("types parsed: an empty scan proves nothing").isGreaterThan(5_000);
        assertThat(result.causeTypeCount()).as("Cause types among them").isGreaterThan(1_000);
        assertThat(result.messageBodyCount()).as("message() bodies of those").isGreaterThan(800);
        assertThat(result.constructionSiteCount()).as("construction sites of Cause types").isGreaterThan(1_500);
        assertThat(result.causeCallCount()).as("Causes.cause(..) calls").isGreaterThan(400);
        assertThat(result.writerFileCount()).as("files in client-response packages").isGreaterThan(150);
    }

    @Test
    void everyCauseThatEmbedsAnotherCausesText_hasAClientText() throws IOException {
        var result = CauseClientTextScanner.scan(CauseClientTextScanner.readMainSources(REPOSITORY_ROOT));
        var offending = result.hits()
                              .stream()
                              .filter(hit -> !ALLOWED.containsKey(hit.qualifiedName()))
                              .map(hit -> hit.qualifiedName() + " [" + hit.form() + "] " + hit.file())
                              .distinct()
                              .sorted()
                              .toList();

        assertThat(offending).as("Cause types embedding another cause's text without Cause.Wrapped or clientMessage() (#2108)")
                             .isEmpty();
    }

    @Test
    void everyAllowlistEntry_isStillAHit() throws IOException {
        var result = CauseClientTextScanner.scan(CauseClientTextScanner.readMainSources(REPOSITORY_ROOT));
        var hitNames = new TreeSet<String>();

        result.hits().forEach(hit -> hitNames.add(hit.qualifiedName()));

        var stale = new TreeSet<>(ALLOWED.keySet());

        stale.removeAll(hitNames);

        assertThat(stale).as("allowlist entries that no longer hit: remove them").isEmpty();
    }

    @Test
    void everyAllowlistEntry_statesAReasonFromTheClosedSet() {
        ALLOWED.forEach((name, reason) -> assertThat(reason).as(name)
                                                            .hasSizeGreaterThan(40)
                                                            .matches("^(FROZEN|NOT_A_CAUSE)\\b.*"));
    }

    // ---- Throwable text and client writers (C-2108-2)

    /// Path prefix to the reason the sources under it never put Throwable text in front of a client. Every row names what
    /// the text is for; a row for a type that reaches an HTTP response is a defect, and the fix is a client text.
    private static final Map<String, String> NOT_REACHING_CLIENT = notReachingClient();

    private static Map<String, String> notReachingClient() {
        return new TreeMap<>();
    }

    /// The frozen allowlist is by type name, so it applies to the type forms; a call site or a writer has no type to freeze.
    private static boolean isUnexcused(CauseClientTextScanner.Hit hit) {
        return hit.form().equals("S") || hit.form().equals("W") || !ALLOWED.containsKey(hit.qualifiedName());
    }

    private static boolean isAllowedPath(CauseClientTextScanner.Hit hit) {
        return NOT_REACHING_CLIENT.keySet().stream().anyMatch(hit.file()::startsWith);
    }

    @Test
    void noThrowableTextReachesAClient_withoutAClientTextOrAReason() throws IOException {
        var result = CauseClientTextScanner.scan(CauseClientTextScanner.readMainSources(REPOSITORY_ROOT));
        var offending = result.hits()
                              .stream()
                              .filter(hit -> Set.of("T", "C", "S", "W").contains(hit.form()))
                              .filter(CauseClientTextGuardTest::isUnexcused)
                              .filter(hit -> !isAllowedPath(hit))
                              .map(hit -> "[" + hit.form() + "] " + hit.qualifiedName() + " " + hit.file() + " " + hit.evidence())
                              .distinct()
                              .sorted()
                              .toList();

        assertThat(offending).as("Throwable text in a Cause's client text, or a Cause message() read by a client writer (C-2108-2)")
                             .isEmpty();
    }

    @Test
    void everyNotReachingClientRow_isStillAHitAndStatesAReason() throws IOException {
        var result = CauseClientTextScanner.scan(CauseClientTextScanner.readMainSources(REPOSITORY_ROOT));

        NOT_REACHING_CLIENT.forEach((prefix, reason) -> {
            assertThat(reason).as(prefix).hasSizeGreaterThan(40).matches("^NOT_REACHING_CLIENT\\b.*");
            assertThat(result.hits()).as("row " + prefix + " no longer matches a hit: remove it")
                                     .anyMatch(hit -> hit.file().startsWith(prefix));
        });
    }
}
