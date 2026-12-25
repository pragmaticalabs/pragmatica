// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.lang;

import java.io.IOException;
import java.io.UncheckedIOException;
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
/// A Cause type that carries a Throwable (a component or field typed `Throwable`, an exception, or an `Option` of one) must
/// implement `Cause.HoldsThrowable` or declare a client text of its own (#4081, O-1219-4081): the default `clientMessage()` is
/// `message()`, which is where such a type formats the exception.
///
/// A type may stay off the failure list only through [#ALLOWED], and a call site or client writer only through [#SITE_ROWS];
/// each carries a reason that opens with its class (OPERATOR-LOCAL, FOLLOW-UP #4081, FROZEN, NOT_A_CAUSE). Each entry must still be
/// a real hit, so fixing a type obliges removing its entry.
class CauseClientTextGuardTest {
    private static final Path REPOSITORY_ROOT = Path.of("..");

    private static final String FROZEN_RABIA = "FROZEN: Rabia persistence type; its message() embeds a cause, and the consensus code is frozen until its redesign converges";
    private static final String CLI = "OPERATOR-LOCAL: aether CLI failure; the command that read the local file prints the text on the operator's own terminal, no server returns it";
    private static final String CODEGEN = "OPERATOR-LOCAL: pg-codegen build-time tool; the text reaches the build log of the developer who ran it, no server returns it";
    private static final String JBCT = "OPERATOR-LOCAL: jbct build tooling (CLI, Maven plugin); the text reaches the developer's console or build log, no server returns it";

    /// Qualified type name to the reason it may embed a cause's text without a client text of its own.
    private static final Map<String, String> ALLOWED = allowed();

    private static Map<String, String> allowed() {
        var allowed = new TreeMap<String, String>();

        List.of("PersistenceError.IoFailure", "PersistenceError.DeserializationFailed")
            .forEach(name -> allowed.put(name, FROZEN_RABIA));
        List.of("AetherCli.ArtifactCommand.PushArtifactCommand.ReadBlueprintFailed",
                "ClusterRegistry.RegistryError.WriteError",
                "ClusterTargetMixin.ClusterTargetError.ApiKeyReadFailed").forEach(name -> allowed.put(name, CLI));
        List.of("CodegenError.IoError", "JooqXmlExportError.IoError", "JooqXmlExportError.MarshalFailed")
            .forEach(name -> allowed.put(name, CODEGEN));
        List.of("PackageSlicesMojo.SliceJarUnreadable", "SecurityError.UrlRejected")
            .forEach(name -> allowed.put(name, JBCT));

        return allowed;
    }

    /// Every allowlist reason opens with the class it belongs to: a type that never reaches a client, a follow-up that owns
    /// the row, frozen code, or a hit that is not a Cause at all.
    private static final String REASON_PREFIX = "^(OPERATOR-LOCAL|FOLLOW-UP #4081|FROZEN|NOT_A_CAUSE)\\b.*";

    private static final String HEADER = "package demo;\nimport org.pragmatica.lang.Cause;\nimport org.pragmatica.lang.utils.Causes;\n";

    /// The repository is read and scanned once per JVM: it does not change while its tests run, and five tests judge it (#4507).
    private static final class Repository {
        private static final CauseClientTextScanner.Result SCAN = scanned();

        private static CauseClientTextScanner.Result scanned() {
            try {
                return CauseClientTextScanner.scan(CauseClientTextScanner.readMainSources(REPOSITORY_ROOT));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static CauseClientTextScanner.Result repositoryScan() {
        return Repository.SCAN;
    }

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
    void scanner_flagsADefaultingConstructorFedACauseMessage_control() {
        assertThat(flagged("""
            record Defaulting(String detail, String clientDetail) implements Cause {
                Defaulting(String detail) { this(detail, detail); }
                public String message() { return "x: " + detail; }
                public String clientMessage() { return "x: " + clientDetail; }
                static Defaulting from(Cause cause) { return new Defaulting(cause.message()); }
            }
            """)).containsExactly("Defaulting");
    }

    @Test
    void scanner_passesADefaultingConstructorGivenFixedTextOrTwoArguments_control() {
        assertThat(flagged("""
            record Defaulting(String detail, String clientDetail) implements Cause {
                Defaulting(String detail) { this(detail, detail); }
                public String message() { return "x: " + detail; }
                public String clientMessage() { return "x: " + clientDetail; }
                static Defaulting fixed() { return new Defaulting("fixed"); }
                static Defaulting split(Cause cause) { return new Defaulting(cause.message(), cause.clientMessage()); }
            }
            """)).isEmpty();
    }

    /// #4080: a static factory that passes one parameter into both the message and the client-text slot defaults the client text
    /// exactly as `this(detail, detail)` does, so its sites are judged whatever client text the type declares.
    @Test
    void scanner_flagsADefaultingFactoryFedACauseMessage_control() {
        assertThat(flagged("""
            record Failure(String field, String message, String clientMessage) implements Cause {
                static Failure failure(String field, String message) { return new Failure(field, message, message); }
                static Failure failure(String field, Cause cause) { return new Failure(field, cause.message(), cause.clientMessage()); }
            }
            final class Use {
                static Failure one(Cause cause) { return Failure.failure("f", cause.message()); }
            }
            """)).containsExactly("Failure");
    }

    @Test
    void scanner_passesADefaultingFactoryGivenFixedTextTheCauseOrTheOtherForms_control() {
        assertThat(flagged("""
            record Failure(String field, String message, String clientMessage) implements Cause {
                static Failure failure(String field, String message) { return new Failure(field, message, message); }
                static Failure failure(String field, Cause cause) { return new Failure(field, cause.message(), cause.clientMessage()); }
                static Failure fixed(String field, String message) { return new Failure(field, message, "fixed text"); }
            }
            final class Use {
                static Failure text() { return Failure.failure("f", "fixed text"); }
                static Failure held(Cause cause) { return Failure.failure("f", cause); }
                static Failure split(Cause cause) { return Failure.fixed("f", cause.message()); }
                static Failure canonical(Cause cause) { return new Failure("f", cause.message(), cause.clientMessage()); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_flagsThrowableTextHandedToADefaultingFactory_control() {
        assertThat(formsOf("""
            record Failure(String field, String message, String clientMessage) implements Cause {
                static Failure failure(String field, String message) { return new Failure(field, message, message); }
            }
            final class Use {
                static Cause one(Exception e) { return Failure.failure("f", "read: " + e.getMessage()); }
            }
            """)).containsExactly("C");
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

    // ---- scanner controls: Throwable text (throwable text)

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
            """)).containsExactly("H", "T");
    }

    @Test
    void scanner_flagsAWrappedTypeFormattingThrowableText_control() {
        assertThat(formsOf("""
            record Broken(Cause origin, Throwable cause) implements Cause.Wrapped {
                public String message() { return "x: " + cause.getLocalizedMessage(); }
            }
            """)).containsExactly("H", "T");
    }

    // ---- scanner controls: H-form (#4081), a type that carries a Throwable

    // The T-form controls below that declare a `Throwable` component without the marker are H-form hits as well: they expect ["H", "T"].

    @Test
    void scanner_flagsAThrowableComponentWithoutTheMarker_control() {
        assertThat(formsOf("""
            record Broken(String path, Throwable cause) implements Cause {
                public String message() { return "failed at " + path; }
            }
            """)).containsExactly("H");
    }

    @Test
    void scanner_flagsAnOptionOfAThrowableComponentWithoutTheMarker_control() {
        assertThat(formsOf("""
            record Broken(String path, Option<Throwable> cause) implements Cause {
                public String message() { return "failed at " + path; }
            }
            """)).containsExactly("H");
    }

    @Test
    void scanner_flagsAnExceptionFieldWithoutTheMarker_control() {
        assertThat(formsOf("""
            final class Broken implements Cause {
                private final java.io.IOException failure = null;
                public String message() { return "failed"; }
            }
            """)).containsExactly("H");
    }

    @Test
    void scanner_flagsAnArrayOfThrowablesWithoutTheMarker_control() {
        assertThat(formsOf("""
            record Broken(String path, Throwable[] cause) implements Cause {
                public String message() { return "failed at " + path; }
            }
            """)).containsExactly("H");
    }

    @Test
    void scanner_flagsAVarargsOfExceptionsWithoutTheMarker_control() {
        assertThat(formsOf("""
            record Broken(String path, Exception... cause) implements Cause {
                public String message() { return "failed at " + path; }
            }
            """)).containsExactly("H");
    }

    @Test
    void scanner_flagsAListOfThrowablesWithoutTheMarker_control() {
        assertThat(formsOf("""
            record Broken(String path, List<Throwable> cause) implements Cause {
                public String message() { return "failed at " + path; }
            }
            """)).containsExactly("H");
    }

    @Test
    void scanner_flagsAMapToAnExceptionWithoutTheMarker_control() {
        assertThat(formsOf("""
            record Broken(String path, Map<String, java.io.IOException> cause) implements Cause {
                public String message() { return "failed at " + path; }
            }
            """)).containsExactly("H");
    }

    @Test
    void scanner_flagsAQualifiedLibraryExceptionWithoutTheMarker_control() {
        assertThat(formsOf("""
            record Broken(String path, com.fasterxml.jackson.core.JsonProcessingException cause) implements Cause {
                public String message() { return "failed at " + path; }
            }
            """)).containsExactly("H");
    }

    @Test
    void scanner_passesAContainerOfARepositoryCauseAndAQualifiedRepositoryType_control() {
        assertThat(formsOf("""
            record Fine(List<ParseError> parses, org.example.ParseError one) implements Cause {
                public String message() { return "x"; }
            }
            record ParseError(String message) implements Cause {}
            """)).isEmpty();
    }

    @Test
    void scanner_passesAFunctionTypeConstantReturningAThrowable_control() {
        assertThat(formsOf("""
            sealed interface Fine extends Cause {
                Fn1<Fine, Throwable> FACTORY = Broken::new;
                record Broken(String message) implements Fine {}
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesAThrowableComponentWithTheMarker_control() {
        assertThat(formsOf("""
            record Fine(String path, Throwable cause) implements Cause.HoldsThrowable {
                public String message() { return "failed at " + path + ": " + cause.getMessage(); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesAThrowableComponentWithAClientTextOfItsOwn_control() {
        assertThat(formsOf("""
            record Fine(String path, Throwable cause) implements Cause {
                public String message() { return "failed at " + path; }
                public String clientMessage() { return "failed"; }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesAComponentTypedWithARepositoryErrorOrALocalVariable_control() {
        assertThat(formsOf("""
            sealed interface Outer extends Cause {
                record Exception(String message) implements Outer {}
                record Holder(Exception inner, ParseError parse) implements Outer {
                    public String message() { Throwable local = null; return "x"; }
                }
            }
            record ParseError(String message) implements Cause {}
            """)).isEmpty();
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
    void scanner_flagsThrowableTextHandedToADefaultingConstructor_control() {
        assertThat(formsOf("""
            record Defaulting(String detail, String clientDetail) implements Cause {
                Defaulting(String detail) { this(detail, detail); }
                public String message() { return "x: " + detail; }
                public String clientMessage() { return "x: " + clientDetail; }
            }
            final class Use {
                static Cause one(Exception e) { return new Defaulting("read: " + e.getMessage()); }
            }
            """)).containsExactly("C");
    }

    @Test
    void scanner_passesThrowableTextHandedToTheTwoArgumentFormOfADefaultingType_control() {
        assertThat(formsOf("""
            record Defaulting(String detail, String clientDetail) implements Cause {
                Defaulting(String detail) { this(detail, detail); }
                public String message() { return "x: " + detail; }
                public String clientMessage() { return "x: " + clientDetail; }
            }
            final class Use {
                static Cause one(Exception e) { return new Defaulting("read: " + e.getMessage(), "read failed"); }
            }
            """)).isEmpty();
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

    // ---- one hop (#4081): text passed through a Fn field, a helper parameter or a message() helper

    @Test
    void scanner_flagsACauseMessageHandedToACausesFnField_control() {
        assertThat(formsOf("""
            final class Use {
                private static final Fn2<Cause, String, String> MALFORMED = Causes.forTwoValues("%s for slice %s");
                static Result<String> one(Result<String> read, String id) {
                    return read.mapError(cause -> MALFORMED.apply(cause.message(), id));
                }
            }
            """)).containsExactly("S");
    }

    @Test
    void scanner_flagsThrowableTextHandedToACausesFnField_control() {
        assertThat(formsOf("""
            final class Use {
                Fn1<Cause, String> LOCATION = Causes.forOneValue("Failed for %s");
                static Cause one(Exception e, String artifact) { return LOCATION.apply(artifact + ": " + e.getMessage()); }
            }
            """)).containsExactly("S");
    }

    @Test
    void scanner_passesFixedAndClientTextHandedToACausesFnField_control() {
        assertThat(formsOf("""
            final class Use {
                private static final Fn2<Cause, String, String> MALFORMED = Causes.forTwoValues("%s for slice %s");
                static Cause one(Cause held, String id) { return MALFORMED.apply(held.clientMessage(), id); }
                static Cause two(String id) { return MALFORMED.apply("value", id); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesATypedFnFieldWhoseTypeDecidesTheClientText_control() {
        assertThat(formsOf("""
            record Fine(String message) implements Cause {
                public String clientMessage() { return "x failed"; }
            }
            final class Use {
                private static final Fn1<Fine, String> FINE = Causes.forOneValue("x: %s", Fine::new);
                static Cause one(Exception e) { return FINE.apply(e.getMessage()); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_flagsThrowableTextHandedToAHelperThatBuildsACause_control() {
        assertThat(formsOf("""
            final class Use {
                static Cause failed(String reason) { return Causes.cause("failed: " + reason); }
                static Cause one(Exception e) { return failed(e.getMessage()); }
            }
            """)).containsExactly("S");
    }

    @Test
    void scanner_flagsACauseMessageHandedToAHelperOfASecondParameter_control() {
        assertThat(formsOf("""
            final class Use {
                static Cause failed(String code, String reason) { return Causes.cause(code + ": " + reason); }
                static Cause one(Cause held) { return failed("x", held.message()); }
            }
            """)).containsExactly("S");
    }

    @Test
    void scanner_passesFixedAndClientTextHandedToAHelperThatBuildsACause_control() {
        assertThat(formsOf("""
            final class Use {
                static Cause failed(String reason) { return Causes.cause("failed: " + reason); }
                static Cause one(Cause held) { return failed(held.clientMessage()); }
                static Cause two() { return failed("fixed"); }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_judgesOnlyTheHelperParameterThatReachesACause_control() {
        var source = """
            final class Use {
                static Cause failed(String code, String reason) { LOG.info(reason); return Causes.cause(code); }
                static Cause one(Exception e) { return failed("x", e.getMessage()); }
                static Cause two(Exception e) { return failed(e.getMessage(), "y"); }
            }
            """;
        var twoLine = HEADER.lines().count() + 1 + source.lines().takeWhile(line -> !line.contains("Cause two(")).count();
        var hits = CauseClientTextScanner.scan(Map.of("demo/src/main/java/demo/Source.java", HEADER + source)).hits();

        // `one` hands Throwable text to the parameter that only reaches a log (no hit); `two` hands it to the one that reaches the cause (the hit)
        assertThat(hits).hasSize(1);
        assertThat(hits.getFirst().evidence()).startsWith(twoLine + ": failed");
    }

    @Test
    void scanner_flagsThrowableTextHandedToAFactoryThatDelegatesToATypeNamedFactory_control() {
        assertThat(formsOf("""
            record Inner(String reason) implements Cause {
                static Inner inner(String reason) { return new Inner(reason); }
                public String message() { return "inner: " + reason; }
            }
            interface Outer {
                static Cause inner(String reason) { return Inner.inner(reason); }
            }
            final class Use {
                static Cause one(Exception e) { return Outer.inner(e.getMessage()); }
            }
            """)).containsExactly("S");
    }

    @Test
    void scanner_flagsAMessageThatFormatsThrowableTextThroughAHelper_control() {
        assertThat(formsOf("""
            record Broken(String id, Option<Throwable> cause) implements Cause {
                public String message() { return "x: " + id + cause.fold(() -> "", Broken::format); }
                private static String format(Throwable c) { return " - " + c.getMessage(); }
            }
            """)).containsExactly("H", "T");
    }

    @Test
    void scanner_flagsAMessageThatCallsAHelperFormattingThrowableText_control() {
        assertThat(formsOf("""
            record Broken(Throwable cause) implements Cause {
                public String message() { return "x: " + detail(cause); }
                private static String detail(Throwable c) { return c.getLocalizedMessage(); }
            }
            """)).containsExactly("H", "T");
    }

    @Test
    void scanner_passesAMessageHelperThatFormatsNoThrowableText_control() {
        assertThat(formsOf("""
            record Fine(String id, Option<String> note) implements Cause {
                public String message() { return "x: " + id + note.fold(() -> "", Fine::format); }
                private static String format(String n) { return " - " + n; }
            }
            """)).isEmpty();
    }

    @Test
    void scanner_passesAMessageHelperFormattingThrowableTextInATypeWithAClientText_control() {
        assertThat(formsOf("""
            record Fine(String id, Option<Throwable> cause) implements Cause {
                public String message() { return "x: " + id + cause.fold(() -> "", Fine::format); }
                public String clientMessage() { return "x failed: " + id; }
                private static String format(Throwable c) { return " - " + c.getMessage(); }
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

    @Test
    void scanner_flagsACauseMessageHandedToAContextWarn_control() {
        assertThat(formsOf("""
            final class Relay {
                void on(Context ctx, Cause cause) { ctx.warn("code", "subject", "failed: " + cause.message()); }
            }
            """)).containsExactly("E");
    }

    // ---- the real scan

    @Test
    void realScan_reachesTheRepository() {
        var result = repositoryScan();

        assertThat(result.typeCount()).as("types parsed: an empty scan proves nothing").isGreaterThan(5_000);
        assertThat(result.causeTypeCount()).as("Cause types among them").isGreaterThan(1_000);
        assertThat(result.messageBodyCount()).as("message() bodies of those").isGreaterThan(800);
        assertThat(result.constructionSiteCount()).as("construction sites of Cause types").isGreaterThan(1_500);
        assertThat(result.causeCallCount()).as("Causes.cause(..) calls").isGreaterThan(400);
        assertThat(result.writerFileCount()).as("files in client-response packages").isGreaterThan(150);
        assertThat(result.oneHopSiteCount()).as("Fn field applications and helper calls judged one hop out").isGreaterThan(100);
        assertThat(result.sinkCallCount()).as("operator-warning sink calls").isGreaterThan(180);
    }

    @Test
    void everyCauseThatEmbedsAnotherCausesText_hasAClientText() {
        var result = repositoryScan();
        var offending = result.hits()
                              .stream()
                              .filter(hit -> !ALLOWED.containsKey(hit.qualifiedName()))
                              .filter(hit -> !isSiteForm(hit) || !isAllowedPath(hit))
                              .map(hit -> hit.qualifiedName() + " [" + hit.form() + "] " + hit.file())
                              .distinct()
                              .sorted()
                              .toList();

        assertThat(offending).as("Cause types embedding another cause's text without Cause.Wrapped or clientMessage() (#2108)")
                             .isEmpty();
    }

    @Test
    void everyAllowlistEntry_isStillAHit() {
        var result = repositoryScan();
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
                                                            .matches(REASON_PREFIX));
    }

    // ---- sink form: a failure's text passed into the operator-warning sink (#4109)

    private static String site(String body) {
        return "final class Site {\n    private static final Object log = null;\n" + body + "\n}\n";
    }

    @Test
    void scanner_flagsACauseMessagePassedIntoTheSink_control() {
        assertThat(flagged(site("""
            void warn(Cause cause) {
                OperatorWarnings.raise(log, sink, CODE, "part", "failed: {}", cause.message());
            }
            """))).containsExactly("demo/src/main/java/demo/Source0.java");
    }

    @Test
    void scanner_flagsEveryShapeOfFailureTextAtTheSink_control() {
        List.of("degrade.degraded(CODE, \"{}\", cause.message());",
                "degrade.degradedFor(CODE, \"p\", \"{}\", failure.getMessage());",
                "warnings.emit(BackupWarning.backupWarning(CODE, \"x: \" + cause.message()));",
                "OperatorWarnings.raise(log, sink, CODE, \"p\", \"{}\", thrown.toString());",
                "OperatorWarnings.raise(log, sink, CODE, \"p\", \"x: \" + cause);",
                "OperatorWarnings.raise(log, sink, CODE, \"p\", \"{}\", String.valueOf(cause));",
                "OperatorWarning.operatorWarning(CODE, \"p\", cause.message());",
                "var why = \"x: \" + cause.message(); OperatorWarnings.raise(log, sink, CODE, \"p\", \"{}\", why);",
                "OperatorWarnings.raise(log, sink, CODE, \"p\", \"{}\", SplitText.splitText(\"a\", cause.message()));",
                "new ClusterEffect.Warn(CODE, \"p\", \"x: \" + cause.message());",
                "events.emit(OperatorWarningCode.FAILED, \"p\", \"x: \" + cause);",
                "forward(cause.message()); } void forward(String why) { OperatorWarnings.raise(log, sink, CODE, \"p\", \"{}\", why);")
            .forEach(statement -> assertThat(flagged(site("void warn(Cause cause) { " + statement + " }"))).as(statement)
                                                                                                          .isNotEmpty());
    }

    @Test
    void scanner_passesTheFailureItselfAtTheSink_control() {
        List.of("events.emit(OperatorWarningCode.FAILED, \"p\", \"x: \" + Causes.fromThrowable(cause).clientMessage());",
                "OperatorWarnings.raise(log, sink, CODE, \"p\", \"failed: {}\", cause);",
                "degrade.degraded(CODE, \"{}\", cause);",
                "warnings.emit(BackupWarning.backupWarning(CODE, \"x: \", cause, \"\"));",
                "OperatorWarnings.raise(log, sink, CODE, \"p\", \"{}\", OperatorWarnings.recordedText(cause));",
                "OperatorWarnings.raise(log, sink, CODE, \"p\", \"{}\", SplitText.splitText(cause.message(), cause.clientMessage()));",
                "log.warn(\"failed: {}\", cause.message());")
            .forEach(statement -> assertThat(flagged(site("void warn(Cause cause) { " + statement + " }"))).as(statement)
                                                                                                          .isEmpty());
    }

    // ---- Throwable text and client writers (throwable text)

    /// Path prefix to the reason the sources under it never put Throwable text in front of a client, optionally narrowed to the
    /// hits whose evidence holds the text after `#`. Every row names what the text is for; a row for a site that reaches an
    /// HTTP response is a defect, and the fix is a client text.
    private static final Map<String, String> SITE_ROWS = siteRows();

    private static Map<String, String> siteRows() {
        var rows = new TreeMap<String, String>();
        var node = "aether/node/src/main/java/org/pragmatica/aether/";

        rows.put("jbct/jbct-init/src/main/java/",
                 "OPERATOR-LOCAL: jbct project initializer, updater and upgrader (CLI); failures print on the developer's console, the module has no server");
        rows.put("jbct/slice-processor/src/main/java/",
                 "OPERATOR-LOCAL: jbct annotation processor; the text becomes a compiler diagnostic in the developer's build log");
        rows.put("jbct/jbct-core/src/main/java/org/pragmatica/jbct/shared/GitHubContentFetcher.java",
                 "OPERATOR-LOCAL: jbct CLI download of a GitHub file; the failure prints on the developer's console, no server returns it");
        rows.put("aether/cli/src/main/java/org/pragmatica/aether/cli/cluster/DockerHostPorts.java",
                 "OPERATOR-LOCAL: aether CLI docker port probe; the failure prints on the operator's own terminal, no server returns it");
        rows.put("aether/pg-tools/pg-parser/src/main/java/org/pragmatica/aether/pg/parser/PostgresGrammar.java",
                 "OPERATOR-LOCAL: PostgreSQL grammar loaded by the build-time codegen tool; the failure reaches the build log, no server returns it");
        rows.put("aether/cli/src/main/java/org/pragmatica/aether/cli/cluster/BootstrapPhaseDeploy.java#classifyStartFailure: cause.message()",
                 "OPERATOR-LOCAL: aether CLI cluster bootstrap; the SSH start failure is classified and printed on the operator's own terminal, no server returns it");
        rows.put("jbct/jbct-maven-plugin/src/main/java/org/pragmatica/jbct/maven/PackageSlicesMojo.java#thrown.getMessage()",
                 "OPERATOR-LOCAL: jbct Maven plugin; an unreadable dependency jar is reported in the developer's build log, the module has no server");
        rows.put(node + "api/AlertForwarder.java",
                 "OPERATOR-LOCAL: outbound alert webhook transport failure; the text goes to the operator log and the forward promise, which no client response carries");
        rows.put(node + "api/AlertManager.java#injection.message()",
                 "NOT_A_CAUSE: `injection` is an AlertView (a value record) in a legacy path that returns no alerts; its message is alert text");
        rows.put(node + "api/routes/SliceRoutes.java#warning.message()",
                 "NOT_A_CAUSE: `warning` is a StreamValidationWarning (a value record), the deploy warning's own text, not another cause's");
        rows.put(node + "node/deployment/EffectTranslator.java#warn.message()",
                 "NOT_A_CAUSE: `warn` is an FSM Warn effect (a value record); its text is judged where the effect is constructed, which the sink form also scans");
        rows.put(node + "node/deployment/EffectTranslator.java#resolved.message()",
                 "NOT_A_CAUSE: `resolved` is an FSM WarnResolved effect (a value record); its text is judged where the effect is constructed");
        rows.put(node + "node/NodeReplacementWiring.java#a.message()",
                 "NOT_A_CAUSE: `a` is a replacement announcement (a value record) composed from the committed record, not a failure");
        rows.put(node + "node/UpgradeRunWiring.java#a.message()",
                 "NOT_A_CAUSE: `a` is an upgrade run announcement (a value record) composed from the committed run, not a failure");
        rows.put("aether/aether-deployment/src/main/java/org/pragmatica/aether/deployment/cluster/BlueprintService.java#warning.message()",
                 "NOT_A_CAUSE: `warning` is a StreamValidationWarning (a value record), the deploy warning's own text, not another cause's");
        rows.put("integrations/utility/src/main/java/org/pragmatica/utility/warning/OperatorWarnings.java#arrayFormat(template, rendered).getMessage()",
                 "NOT_A_CAUSE: SLF4J's FormattingTuple over arguments the sink has already rendered to client or log text, not a throwable");

        return rows;
    }

    /// The type allowlist is by type name, so it applies to the type forms; a call site or a writer has no type, so only a site row excuses it.
    private static boolean isUnexcused(CauseClientTextScanner.Hit hit) {
        return isSiteForm(hit) || !ALLOWED.containsKey(hit.qualifiedName());
    }

    private static boolean isSiteForm(CauseClientTextScanner.Hit hit) {
        return Set.of("S", "W", "E").contains(hit.form());
    }

    private static boolean isAllowedPath(CauseClientTextScanner.Hit hit) {
        return SITE_ROWS.keySet().stream().anyMatch(row -> matchesRow(row, hit));
    }

    private static boolean matchesRow(String row, CauseClientTextScanner.Hit hit) {
        var parts = row.split("#", 2);

        return hit.file().startsWith(parts[0]) && (parts.length == 1 || hit.evidence().contains(parts[1]));
    }

    @Test
    void noThrowableTextReachesAClient_withoutAClientTextOrAReason() {
        var result = repositoryScan();
        var offending = result.hits()
                              .stream()
                              .filter(hit -> Set.of("T", "C", "S", "W", "E").contains(hit.form()))
                              .filter(CauseClientTextGuardTest::isUnexcused)
                              .filter(hit -> !isAllowedPath(hit))
                              .map(hit -> "[" + hit.form() + "] " + hit.qualifiedName() + " " + hit.file() + " " + hit.evidence())
                              .distinct()
                              .sorted()
                              .toList();

        assertThat(offending).as("Throwable text in a Cause's client text, a Cause message() read by a client writer, or a failure's text passed into the operator-warning sink (pass the Cause or Throwable)")
                             .isEmpty();
    }

    @Test
    void everySiteRow_isStillAHitAndStatesAReason() {
        var result = repositoryScan();

        SITE_ROWS.forEach((row, reason) -> assertThat(reason).as(row).hasSizeGreaterThan(40).matches(REASON_PREFIX));

        var stale = SITE_ROWS.keySet()
                             .stream()
                             .filter(row -> result.hits().stream().noneMatch(hit -> matchesRow(row, hit)))
                             .toList();

        assertThat(stale).as("rows that no longer match a hit: remove them")
                         .isEmpty();
    }
}
