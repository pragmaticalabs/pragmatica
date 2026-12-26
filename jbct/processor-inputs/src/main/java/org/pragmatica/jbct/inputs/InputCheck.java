// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.inputs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
/// Maven also keeps a copy that is newer than the project file, so the copy must have the contents of a project file of
/// that path. Filtering changes a file with a placeholder by design; there the copy alone is compared.
public final class InputCheck {
    /// Written by `jbct:collect-slice-deps`, so no resource directory has it.
    private static final String SLICE_DEPS = "slice-deps.properties";
    private static final String SLICE_MANIFESTS = "META-INF/slice/*.manifest";
    private static final String TERRA_SERVICES = "META-INF/services/org.pragmatica.terra.TerraFactory";
    private static final String TERRA_SUFFIX = "TerraFactory";
    /// The state of a copy that no project file has. Never recorded, so it always differs.
    private static final String OUTDATED = "?";

    private InputCheck() {}

    public record StaleGeneratedCode(List<String> findings, String message) implements Cause {
        static final Fn1<StaleGeneratedCode, List<String>> FACTORY = Causes.forOneValue("The generated code does not match the project files: %s. Run `mvn clean package`.",
                                                                                        StaleGeneratedCode::new);

        static StaleGeneratedCode staleGeneratedCode(List<String> findings) {
            return FACTORY.apply(findings);
        }
    }

    /// Check `project` and those of `modules` whose jars it packages. `modules` are all modules Maven has read, also the
    /// ones this build does not select (`-pl`, `-rf`): their jars then come from the local repository and can be as old.
    /// Any other dependency is not checked: its files are not there.
    public static Result<Unit> check(MavenProject project, List<MavenProject> modules) {
        var packaged = Stream.concat(Stream.of(project),
                                     modules.stream().filter(module -> isDependency(project, module)))
                             .map(Module::module)
                             .toList();

        return Result.allOf(packaged.stream().map(Module::findings).toList())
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

        // A service the project itself lists is written by hand and has no record.
        private Result<List<String>> terraSlices() {
            return Result.all(readLines(classOutput.resolve(TERRA_SERVICES)),
                              Result.allOf(sources(TERRA_SERVICES).stream().map(InputCheck::readLines).toList()))
                         .map((services, written) -> without(services,
                                                             flatten(written)))
                         .map(InputCheck::terraSliceNames);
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
            return readLines(classOutput.resolve(recordPath)).flatMap(lines -> Result.allOf(lines.stream()
                                                                                                 .map(line -> compare(line,
                                                                                                                      lines))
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
            var copy = InputRecord.state(classOutput.resolve(path));

            return path.equals(SLICE_DEPS)
                   ? copy
                   : hasPlaceholder(path).flatMap(filtered -> filtered
                                                              ? copy
                                                              : compared(copy, sources(path)));
        }

        private static Result<String> compared(Result<String> copy, List<Path> sources) {
            return sources.isEmpty()
                   ? Result.success(InputRecord.ABSENT)
                   : Result.all(copy,
                                Result.allOf(sources.stream().map(InputRecord::state).toList()))
                           .map(InputCheck::copyOf);
        }

        private boolean hasSource(String path) {
            return ! sources(path).isEmpty();
        }

        private Result<Boolean> hasPlaceholder(String path) {
            return Result.allOf(resources.stream()
                                         .filter(Resource::isFiltering)
                                         .flatMap(resource -> source(resource, path).stream())
                                         .map(InputCheck::hasPlaceholder)
                                         .toList()).map(found -> found.contains(true));
        }

        private List<Path> sources(String path) {
            return resources.stream()
                            .flatMap(resource -> source(resource, path).stream())
                            .toList();
        }
    }

    // The default delimiters of maven-resources-plugin. Latin-1 decodes any bytes and keeps ASCII.
    private static Result<Boolean> hasPlaceholder(Path file) {
        return Result.lift(Causes::fromThrowable,
                           () -> Files.readString(file, StandardCharsets.ISO_8859_1))
                     .map(content -> content.contains("${") || content.contains("@"));
    }

    // No copy at all is not an old copy: the resource may exclude the file.
    private static String copyOf(String copy, List<String> sources) {
        return copy.equals(InputRecord.ABSENT) || sources.contains(copy)
               ? copy
               : OUTDATED;
    }

    private static List<String> without(List<String> lines, List<String> excluded) {
        return lines.stream()
                    .filter(line -> !excluded.contains(line))
                    .toList();
    }

    private static Result<List<String>> readLines(Path file) {
        return Files.isRegularFile(file)
               ? Result.lift(Causes::fromThrowable, () -> Files.readAllLines(file))
               : Result.success(List.of());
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

    private static Option<Path> source(Resource resource, String path) {
        var target = Option.option(resource.getTargetPath()).map(Path::of).or(Path.of("")).normalize();

        return Option.some(Path.of(path))
                     .filter(file -> target.toString()
                                           .isEmpty() || file.startsWith(target))
                     .map(file -> Path.of(resource.getDirectory()).resolve(target.relativize(file)))
                     .filter(Files::isRegularFile);
    }

    private static Option<String> difference(String path, String recorded, String current) {
        if (recorded.equals(current)) {
            return Option.none();
        }

        if (recorded.equals(InputRecord.ABSENT)) {
            return Option.some(path + " was added");
        }

        if (current.equals(OUTDATED)) {
            return Option.some(path
                              + " was changed (if a plugin changes it in target/classes, use resource filtering or let the plugin write into a directory declared as a <resource>)");
        }

        return Option.some(current.equals(InputRecord.ABSENT)
                           ? path
                            + " was removed (if a plugin generates it into target/classes, declare its directory as a <resource>)"
                           : path + " was changed");
    }
}
