// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.inputs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.apache.maven.model.Resource;
import org.apache.maven.project.MavenProject;


/// The packaging check: generated code is packaged only if the files it was generated from still have the recorded
/// contents ([InputRecord]). Maven compiles again when a Java file changes, not when `routes.toml` or a migration does,
/// so without this check the old code, with its old security policy, is packaged silently.
///
/// The compared content is the copy in the class output, which is what the processor reads and what resource filtering
/// produces. Maven never deletes that copy, so a file counts as present only while a resource directory still has it.
public final class InputCheck {
    /// Written by `jbct:collect-slice-deps`, so no resource directory has it.
    private static final String SLICE_DEPS = "slice-deps.properties";
    private static final String SLICE_MANIFESTS = "META-INF/slice/*.manifest";
    private static final String TERRA_SERVICES = "META-INF/services/org.pragmatica.terra.TerraFactory";
    private static final String TERRA_SUFFIX = "TerraFactory";

    private InputCheck() {}

    public record StaleGeneratedCode(List<String> findings, String message) implements Cause {
        static final Fn1<StaleGeneratedCode, List<String>> FACTORY = Causes.forOneValue("The generated code does not match the project files: %s. Run `mvn clean package`.",
                                                                                        StaleGeneratedCode::new);

        static StaleGeneratedCode staleGeneratedCode(List<String> findings) {
            return FACTORY.apply(findings);
        }
    }

    /// Check `project` and the modules of the same build whose jars it packages. A dependency from a repository is
    /// not checked: its files are not part of this build.
    public static Result<Unit> check(MavenProject project, List<MavenProject> reactor) {
        var modules = Stream.concat(Stream.of(project),
                                    reactor.stream().filter(module -> isDependency(project, module)))
                            .map(Module::module)
                            .toList();

        return Result.allOf(modules.stream().map(Module::findings).toList())
                     .map(InputCheck::flatten)
                     .flatMap(InputCheck::verdict);
    }

    private static boolean isDependency(MavenProject project, MavenProject module) {
        return project.getArtifacts()
                      .stream()
                      .anyMatch(artifact -> artifact.getGroupId()
                                                    .equals(module.getGroupId())
                                            && artifact.getArtifactId()
                                                       .equals(module.getArtifactId())
                                            && artifact.getBaseVersion()
                                                       .equals(module.getVersion()));
    }

    private static Result<Unit> verdict(List<String> findings) {
        return findings.isEmpty()
               ? Result.unitResult()
               : StaleGeneratedCode.staleGeneratedCode(findings).result();
    }

    private static List<String> flatten(List<List<String>> lists) {
        return lists.stream()
                    .flatMap(List::stream)
                    .toList();
    }

    private record Module(String name, Path classOutput, List<Resource> resources) {
        static Module module(MavenProject project) {
            return new Module(project.getArtifactId(),
                              Path.of(project.getBuild().getOutputDirectory()),
                              project.getResources());
        }

        Result<List<String>> findings() {
            return Result.all(unrecordedSlices(), staleFiles()).map((unrecorded, stale) -> Stream.concat(unrecorded.stream(),
                                                                                                         stale.stream())
                                                                                                 .map(finding -> name
                                                                                                                + ": " + finding)
                                                                                                 .toList());
        }

        // Code generated by a processor that kept no record cannot be compared, so it is refused.
        private Result<List<String>> unrecordedSlices() {
            return Result.all(manifestSlices(), terraSlices()).map((aether, terra) -> Stream.concat(aether.stream(),
                                                                                                    terra.stream())
                                                                                            .filter(slice -> !Files.isRegularFile(classOutput.resolve(InputRecord.DIRECTORY + slice)))
                                                                                            .map(slice -> "no record of the files " + slice
                                                                                                         + " was generated from")
                                                                                            .toList());
        }

        private Result<List<String>> manifestSlices() {
            return InputRecord.matches(classOutput, SLICE_MANIFESTS).flatMap(paths -> Result.allOf(paths.stream()
                                                                                                        .filter(path -> !hasSource(path))
                                                                                                        .map(this::manifestSlice)
                                                                                                        .toList()));
        }

        private Result<String> manifestSlice(String path) {
            return Result.lift(Causes::fromThrowable,
                               () -> properties(classOutput.resolve(path)))
                         .map(manifest -> manifest.getProperty("slice.interface", path));
        }

        private Result<List<String>> terraSlices() {
            return hasSource(TERRA_SERVICES)
                   ? Result.success(List.of())
                   : readLines(TERRA_SERVICES).map(InputCheck::terraSliceNames);
        }

        private Result<List<String>> staleFiles() {
            return InputRecord.matches(classOutput, InputRecord.DIRECTORY + "*")
                              .flatMap(records -> Result.allOf(records.stream().map(this::staleFiles).toList()))
                              .map(InputCheck::flatten)
                              .map(findings -> findings.stream()
                                                       .distinct()
                                                       .toList());
        }

        private Result<List<String>> staleFiles(String recordPath) {
            return readLines(recordPath).flatMap(lines -> Result.allOf(lines.stream()
                                                                            .map(line -> compare(line, lines))
                                                                            .toList()))
                            .map(InputCheck::flatten);
        }

        private Result<List<String>> compare(String line, List<String> lines) {
            var separator = line.indexOf(' ');
            var recorded = line.substring(0, Math.max(separator, 0));
            var path = line.substring(separator + 1);

            return recorded.equals(InputRecord.PATTERN)
                   ? InputRecord.matches(classOutput, path).map(found -> added(found, lines))
                   : current(path).map(state -> difference(path, recorded, state).stream()
                                                          .toList());
        }

        private List<String> added(List<String> found, List<String> lines) {
            return found.stream()
                        .filter(this::hasSource)
                        .filter(path -> lines.stream()
                                             .noneMatch(line -> line.endsWith(" " + path)))
                        .map(path -> path + " was added")
                        .toList();
        }

        private Result<String> current(String path) {
            return path.equals(SLICE_DEPS) || hasSource(path)
                   ? InputRecord.state(classOutput.resolve(path))
                   : Result.success(InputRecord.ABSENT);
        }

        private boolean hasSource(String path) {
            return resources.stream()
                            .anyMatch(resource -> holdsSource(resource, path));
        }

        private Result<List<String>> readLines(String path) {
            var file = classOutput.resolve(path);

            return Files.isRegularFile(file)
                   ? Result.lift(Causes::fromThrowable, () -> Files.readAllLines(file))
                   : Result.success(List.of());
        }
    }

    // Throwing JDK I/O; the only caller lifts it into Result.
    @Contract
    private static Properties properties(Path file) throws IOException {
        var properties = new Properties();

        try (var reader = Files.newBufferedReader(file)) {
            properties.load(reader);
        }

        return properties;
    }

    private static List<String> terraSliceNames(List<String> services) {
        return services.stream()
                       .filter(service -> service.endsWith(TERRA_SUFFIX))
                       .map(service -> service.substring(0,
                                                         service.length() - TERRA_SUFFIX.length()))
                       .toList();
    }

    private static boolean holdsSource(Resource resource, String path) {
        var target = Option.option(resource.getTargetPath()).map(Path::of).or(Path.of("")).normalize();
        var file = Path.of(path);

        return target.toString()
                     .isEmpty()
               ? Files.isRegularFile(Path.of(resource.getDirectory()).resolve(file))
               : file.startsWith(target) && Files.isRegularFile(Path.of(resource.getDirectory()).resolve(target.relativize(file)));
    }

    private static Option<String> difference(String path, String recorded, String current) {
        if (recorded.equals(current)) {
            return Option.none();
        }

        if (recorded.equals(InputRecord.ABSENT)) {
            return Option.some(path + " was added");
        }

        return Option.some(current.equals(InputRecord.ABSENT)
                           ? path
                            + " was removed (if a plugin generates it into target/classes, declare its directory as a <resource>)"
                           : path + " was changed");
    }
}
