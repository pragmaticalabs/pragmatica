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
    private static final String NOT_A_CAUSE = "NOT A CAUSE EMBED: the text comes from a remote error-response body (a value), not from a Cause; the scan cannot see the receiver's type";
    private static final String UNTRIAGED = "UNTRIAGED: the guard found it, the L79 facts did not list it; needs a ruling (fix with a held origin, fix with a design-out client text, or a fixed-text reason)";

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
        List.of("SqlError.ServerError", "AzureError.ApiError", "GcpError.ApiError", "HetznerError.ApiError")
            .forEach(name -> allowed.put(name, NOT_A_CAUSE));
        List.of("AnchorError.AnchorCorrupt",
                "AppendLog.WalError.EpochWriteFailed",
                "AppendLog.WalError.FailStopped",
                "BackupPreflight.GitUnavailable",
                "BuiltinRepository.RepositoryError.NotInStore",
                "ClusterBootstrapOrchestrator.BootstrapError.DeploymentFailed",
                "ClusterInitError.GeneratedConfigInvalid",
                "ClusterInitError.IoFailure",
                "ClusterInitError.OutputUnreadable",
                "ClusterRegistry.RegistryError.ReadError",
                "ClusterRotateKeyCommand.RotateKeyError.FilePersistFailed",
                "ClusterRotateKeyCommand.RotateKeyError.KeyListUnreadable",
                "ClusterTargetMixin.ClusterTargetError.RegistryUnavailable",
                "ConfigError.LayersInvalid",
                "DlqStreamSink.UndecodableDeadLetter",
                "EmberAppNotPackaged",
                "HttpClientError.DeserializationFailed",
                "HttpClientError.SerializationFailed",
                "JsonSettingsError.InvalidOption",
                "OwnRestoreWatchdog.Fence.OwnRestoreUnreadable",
                "OwnRestoreWatchdog.Fence.StatePersistFailed",
                "PortError.CleanupFailed",
                "PortError.StartFailed",
                "ReplacementConfigUnparseable",
                "SheetError.FileReadFailed",
                "SheetError.Malformed",
                "SheetError.MalformedRow",
                "StorageFactory.StreamDiskTierUnavailable",
                "StreamError.RepairPreserveFailed",
                "StreamValidationFailure",
                "TerraLaunchError").forEach(name -> allowed.put(name, UNTRIAGED));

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

    // ---- the real scan

    @Test
    void realScan_reachesTheRepository() throws IOException {
        var result = CauseClientTextScanner.scan(CauseClientTextScanner.readMainSources(REPOSITORY_ROOT));

        assertThat(result.typeCount()).as("types parsed: an empty scan proves nothing").isGreaterThan(5_000);
        assertThat(result.causeTypeCount()).as("Cause types among them").isGreaterThan(1_000);
        assertThat(result.messageBodyCount()).as("message() bodies of those").isGreaterThan(800);
        assertThat(result.constructionSiteCount()).as("construction sites of Cause types").isGreaterThan(1_500);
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
    void everyAllowlistEntry_statesItsReason() {
        ALLOWED.forEach((name, reason) -> assertThat(reason).as(name).isNotBlank().hasSizeGreaterThan(40));
    }
}
