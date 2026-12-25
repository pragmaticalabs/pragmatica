// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.deadsurface.inputfixture.OptionFixture;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;


/// #4545: every CLI option and every management request field has a reader in main code, or is on the list below.
///
/// **What is examined.** [CliInputs] takes every picocli `@Option`/`@Parameters` declaration of the compiled modules;
/// [RequestBodyInputs] takes every field of every management request body. Both are selected by rule, so a new option
/// or request type is examined with no edit here. Configuration keys are covered elsewhere (#3922, #4032).
///
/// **"Is read" does not prove "has an effect".** A value that is read and only stored or logged passes this check.
///
/// A read counts only in a method that something can call. [CalledMethods] says which, and where that is a guess: a
/// constructor, an annotated method or an override of an outside type is taken as called whether or not it is.
///
/// Also not seen:
/// - reflective reads: a request serialized or stored whole gives its fields no reader, so they are reported as unread
///   and need a line below saying so;
/// - picocli options built programmatically (`OptionSpec`), and a value read by name through `ParseResult`: its field is
///   reported as unread and needs a line below saying so;
/// - raw text and binary request bodies, and the keys of a map-typed field: neither declares fields;
/// - the management API's sibling, the tooling server in `org.pragmatica.aether.forge`.
///
/// **The list only shrinks.** A listed member that now has a reader, or no longer exists, fails the build, and the list
/// cannot grow past [#LISTED_CEILING].
class InputReaderLivenessTest {
    private static final String MANAGEMENT_PACKAGE = "org/pragmatica/aether/api/";
    private static final String TOOLING_PACKAGE = "org/pragmatica/aether/forge/";

    /// One input with no reader today. `ticket` is `#<number>`, or `UNFILED` while no ticket exists.
    record Unread(String member, String ticket, String reason) {
        static Unread unread(String member, String ticket, String reason) {
            return new Unread(member, ticket, reason);
        }
    }

    /// Lower it with every entry removed.
    private static final int LISTED_CEILING = 5;

    private static final List<Unread> LISTED = List.of(Unread.unread("org.pragmatica.aether.api.routes.StreamApiRoutes$GroupCreateRequest#initialPosition",
                                                                     "#4576",
                                                                     "The consumer group create route never reads it"),
                                                       Unread.unread("org.pragmatica.aether.cli.AetherCli#configPath",
                                                                     "#4571",
                                                                     "The value is read by name from ParseResult; #4571 changes this field and removes this entry"),
                                                       Unread.unread("org.pragmatica.aether.cli.OutputOptions#noColor",
                                                                     "#4069",
                                                                     "Read only by a method nothing calls"),
                                                       Unread.unread("org.pragmatica.aether.cli.deploy.DeployCommand#waitForCompletion",
                                                                     "#4577",
                                                                     "deploy --wait is accepted and nothing waits"),
                                                       Unread.unread("org.pragmatica.aether.cli.deploy.DeployCommand#timeoutSeconds",
                                                                     "#4577",
                                                                     "deploy --timeout is accepted and never applied"));

    @Test
    void cliInputs_fixture_reportsExactlyTheUnreadDeclarations() throws URISyntaxException {
        var inputs = CliInputs.scan(fixture());
        var prefix = OptionFixture.class.getName();

        assertEquals(Set.of(prefix + "#read",
                            prefix + "#unread",
                            prefix + "#readOnlyByIdentity",
                            prefix + "#stored",
                            prefix + "#discarded",
                            prefix + "#answeredByPicocli",
                            prefix + "#helpSwitchedOff",
                            prefix + "#storing()",
                            prefix + "#readByUncalled",
                            prefix + "#readByDeadChain",
                            prefix + "#readThroughDispatch",
                            prefix + "#ignoring()",
                            prefix + "#run[0]",
                            prefix + "#run[1]",
                            prefix + "$Mixed#mixedRead",
                            prefix + "$Mixed#mixedUnread"),
                     members(inputs.stream()));
        assertEquals(Set.of(prefix + "#unread",
                            prefix + "#readOnlyByIdentity",
                            prefix + "#discarded",
                            prefix + "#helpSwitchedOff",
                            prefix + "#ignoring()",
                            prefix + "#readByUncalled",
                            prefix + "#readByDeadChain",
                            prefix + "#run[1]",
                            prefix + "$Mixed#mixedUnread"),
                     members(inputs.stream().filter(input -> !input.read())));
    }

    @Test
    void requestBodyInputs_fixture_reportsExactlyTheUnreadFields() throws URISyntaxException {
        var fixturePackage = OptionFixture.class.getPackageName();
        var scan = RequestBodyInputs.scan(fixture(), fixturePackage.replace('.', '/') + "/", "none/");
        var prefix = fixturePackage + ".BodyFixture";

        assertEquals(List.of(), scan.problems());
        assertEquals(Set.of(prefix + "$ByClass#used",
                            prefix + "$ByClass#unused",
                            prefix + "$ByClass#nested",
                            prefix + "$Nested#inner",
                            prefix + "$ByConstant#byReference",
                            prefix + "$ByConstant#checkedOnlyByConstructor",
                            prefix + "$Listed#listedUnused"),
                     members(scan.fields().stream()));
        assertEquals(Set.of(prefix + "$ByClass#unused",
                            prefix + "$Nested#inner",
                            prefix + "$ByConstant#checkedOnlyByConstructor",
                            prefix + "$Listed#listedUnused"),
                     members(scan.fields().stream().filter(input -> !input.read())));
    }

    @Test
    void declaredInputs_everyOne_hasAReaderOrIsListed() {
        assertEquals(List.of(),
                     ReactorRoots.missingProductionOutput(),
                     "A module without compiled output would be silently outside this check");
        var corpus = InputCorpus.read(ReactorRoots.productionRoots());
        var options = CliInputs.scan(corpus);
        var bodies = RequestBodyInputs.scan(corpus, MANAGEMENT_PACKAGE, TOOLING_PACKAGE);
        var unreadOptions = options.stream().filter(input -> !input.read()).count();
        var unreadFields = bodies.fields().stream().filter(input -> !input.read()).count();

        System.out.printf("[#4545] outside types not on the test classpath: %s%n", corpus.unloadableTypes());
        System.out.printf("[#4545] CLI inputs examined: %d, unread: %d%n", options.size(), unreadOptions);
        System.out.printf("[#4545] request body types: %d, fields examined: %d, unread: %d%n",
                          bodies.bodyTypes().size(),
                          bodies.fields().size(),
                          unreadFields);
        assertTrue(options.size() > 0, "No CLI option was examined");
        assertTrue(bodies.fields().size() > 0,
                   "No request body field was examined");
        assertEquals(List.of(), bodies.problems(), "Inputs this check cannot examine");
        var unread = members(Stream.concat(options.stream(),
                                           bodies.fields().stream()).filter(input -> !input.read()));
        var listed = LISTED.stream().map(Unread::member).collect(Collectors.toSet());

        assertEquals("",
                     lines(unread.stream().filter(member -> !listed.contains(member))),
                     "Declared inputs with no reader in main code. Read the value, or remove the input");
        assertEquals("",
                     lines(listed.stream().filter(member -> !unread.contains(member))),
                     "Listed inputs that now have a reader or no longer exist. Delete their entries");
        assertEquals(LISTED.size(), listed.size(), "A member is listed twice");
        assertTrue(LISTED.size() <= LISTED_CEILING, "The list may only shrink");
        assertTrue(LISTED.stream().allMatch(InputReaderLivenessTest::isAccountedFor),
                   "Every entry names a ticket (or UNFILED) and a reason");
    }

    private static boolean isAccountedFor(Unread entry) {
        return entry.ticket()
                    .matches("#\\d+|UNFILED") && !entry.reason()
                                                       .isBlank();
    }

    private static InputCorpus fixture() throws URISyntaxException {
        var testClasses = Path.of(OptionFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());

        return InputCorpus.read(List.of(testClasses.resolve(OptionFixture.class.getPackageName().replace('.', '/'))));
    }

    private static Set<String> members(Stream<DeclaredInput> inputs) {
        return inputs.map(DeclaredInput::member)
                     .collect(Collectors.toSet());
    }

    private static String lines(Stream<String> members) {
        return members.sorted()
                      .collect(Collectors.joining("\n"));
    }
}
