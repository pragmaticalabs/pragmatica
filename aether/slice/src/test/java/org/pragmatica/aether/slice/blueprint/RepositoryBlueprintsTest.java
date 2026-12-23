package org.pragmatica.aether.slice.blueprint;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// Every blueprint the repository carries goes through the parser of both publish routes, and none is refused.
///
/// Blueprints are found, not listed:
///
/// - a `*.toml` file with a `[[slices]]` table, and a plugin additions file;
/// - a `toml` fence in a markdown file with a `[[slices]]` table;
/// - a `toml` fence with a `[deployment]` or `[security.overrides]` table and no `[[slices]]`, outside design
///   documents (`specs`, `archive`), where `[deployment]` belongs to other files;
/// - a blueprint written inside a shell fence, or inside a shell script under a `docs` directory.
///
/// A snippet gets a slice added when it has none, and an `id` when it has none. A Terra blueprint is read by Terra,
/// which leaves `id` optional and free-form, does not require a dotted group id in an `artifact` and has no instance
/// floor, so those three are brought to what Aether requires before its names are checked. Nothing else is altered, apart from `${VERSION}` in shell text.
class RepositoryBlueprintsTest {
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of("target", "node_modules");

    private static final Set<String> FRAGMENT_TABLES = Set.of("deployment",
                                                              "deployment.canary",
                                                              "deployment.canary.stages",
                                                              "security.overrides");

    private static final Set<String> SHELL_LANGUAGES = Set.of("bash", "sh", "shell");
    private static final Pattern SLICES = Pattern.compile("(?m)^\\s*\\[\\[slices]]");
    private static final Pattern ID = Pattern.compile("(?m)^\\s*id\\s*=.*$");
    private static final Pattern BELOW_FLOOR = Pattern.compile("(?m)^(?<key>\\s*instances\\s*=\\s*)[12]\\b");

    private static final Pattern UNDOTTED_GROUP = Pattern.compile("(?m)^(?<key>\\s*artifact\\s*=\\s*\")(?=[^\".:]+:)");

    private static final Pattern TABLE = Pattern.compile("(?m)^\\s*\\[\\[?\\s*([^\\]]+?)\\s*]]?\\s*(#.*)?$");

    private static final Pattern FENCE = Pattern.compile("(?ms)^[ \\t]*```[ \\t]*([\\w-]*)[^\\n]*\\n(.*?)^[ \\t]*```");

    private static final Pattern HEREDOC = Pattern.compile("(?s)<<-?[ \\t]*['\"]?(\\w+)['\"]?[^\\n]*\\n(.*?)\\n[ \\t]*\\1\\b");

    private static final Pattern QUOTED = Pattern.compile("'([^']*\\[\\[slices]][^']*)'");
    private static final String PLACEHOLDER_ID = "id = \"org.example:snippet:1.0.0\"\n";
    private static final String PLACEHOLDER_SLICE = "\n[[slices]]\nartifact = \"org.example:snippet-slice:1.0.0\"\n";
    private static final Path ROOT = repositoryRoot(Path.of("").toAbsolutePath());

    private enum Kind {
        FILE,
        TOML_FENCE,
        SHELL
    }

    private record Found(Kind kind, String where, String toml) {
        static Found found(Kind kind, String where, String toml) {
            return new Found(kind, where, toml);
        }
    }

    @Test
    void everyRepositoryBlueprint_isAccepted_byBothPublishRoutes() {
        var refusals = blueprints().stream().flatMap(RepositoryBlueprintsTest::refusals).toList();

        assertThat(refusals).isEmpty();
    }

    /// Guards the test above against passing because the search found nothing. The bounds are the counts at the
    /// time of writing, rounded down.
    @Test
    void theSearch_findsBlueprintsOfEveryKind() {
        var found = blueprints();

        assertThat(found).filteredOn(blueprint -> blueprint.kind() == Kind.FILE).hasSizeGreaterThanOrEqualTo(12);
        assertThat(found).filteredOn(blueprint -> blueprint.kind() == Kind.TOML_FENCE).hasSizeGreaterThanOrEqualTo(15);
        assertThat(found).filteredOn(blueprint -> blueprint.kind() == Kind.SHELL).hasSizeGreaterThanOrEqualTo(4);
    }

    private static Stream<String> refusals(Found found) {
        var body = BlueprintParser.parse(found.toml()).fold(cause -> Stream.of(found.where()
                                                                              + " (body publish): " + cause.message()),
                                                            _ -> Stream.<String> empty());
        var artifact = BlueprintArtifactParser.parse(jar(found.toml())).fold(cause -> Stream.of(found.where()
                                                                                               + " (artifact publish): " + cause.message()),
                                                                             _ -> Stream.<String> empty());

        return Stream.concat(body, artifact);
    }

    private static byte[] jar(String toml) {
        var bytes = new ByteArrayOutputStream();

        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("META-INF/blueprint.toml"));
            zip.write(toml.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        return bytes.toByteArray();
    }

    private static List<Found> blueprints() {
        return files().stream()
                    .flatMap(RepositoryBlueprintsTest::blueprintsIn)
                    .toList();
    }

    private static Stream<Found> blueprintsIn(Path file) {
        var path = ROOT.relativize(file).toString().replace('\\', '/');

        if (path.endsWith(".toml")) {
            return fromToml(path, read(file));
        }

        if (path.endsWith(".md")) {
            return fromMarkdown(path, read(file));
        }

        return path.endsWith(".sh") && within(path, "docs")
               ? fromShell(path, read(file))
               : Stream.empty();
    }

    private static Stream<Found> fromToml(String path, String text) {
        if (path.endsWith("src/main/blueprint/additions.toml")) {
            return Stream.of(Found.found(Kind.FILE, path, PLACEHOLDER_ID + text + PLACEHOLDER_SLICE));
        }

        if (!SLICES.matcher(text).find()) {
            return Stream.empty();
        }

        return Stream.of(Found.found(Kind.FILE,
                                     path,
                                     within(path, "terra")
                                     ? asAetherRequires(text)
                                     : text));
    }

    private static Stream<Found> fromMarkdown(String path, String text) {
        return FENCE.matcher(text)
                    .results()
                    .flatMap(fence -> fromFence(path + ":" + line(text,
                                                                  fence.start()),
                                                fence.group(1),
                                                fence.group(2)));
    }

    private static Stream<Found> fromFence(String where, String language, String body) {
        if (SHELL_LANGUAGES.contains(language)) {
            return fromShell(where, body);
        }

        if (!language.equals("toml")) {
            return Stream.empty();
        }

        if (SLICES.matcher(body).find()) {
            return Stream.of(Found.found(Kind.TOML_FENCE, where, withId(body)));
        }

        return isFragment(where, body)
               ? Stream.of(Found.found(Kind.TOML_FENCE, where, withId(body) + PLACEHOLDER_SLICE))
               : Stream.empty();
    }

    private static boolean isFragment(String where, String body) {
        var tables = TABLE.matcher(body).results().map(match -> match.group(1)).toList();

        return ! within(where, "specs")
               && !within(where, "archive")
               && tables.stream()
                        .anyMatch(FRAGMENT_TABLES::contains)
               && tables.stream()
                        .noneMatch(RepositoryBlueprintsTest::isClusterTable);
    }

    private static boolean isClusterTable(String table) {
        return table.startsWith("cluster") || table.startsWith("cloud");
    }

    /// Shell text holds a blueprint as a heredoc or as a single-quoted argument. Text with a `[[slices]]` line that
    /// yields neither is reported as a blueprint that cannot be parsed, so a new form of writing one is noticed.
    private static Stream<Found> fromShell(String where, String text) {
        var heredocs = HEREDOC.matcher(text).results().map(match -> match.group(2));
        var quoted = QUOTED.matcher(HEREDOC.matcher(text).replaceAll("")).results().map(match -> match.group(1));
        var extracted = Stream.concat(heredocs, quoted)
                              .filter(body -> SLICES.matcher(body).find())
                              .map(body -> Found.found(Kind.SHELL,
                                                       where,
                                                       body.replace("${VERSION}", "1.0.0")))
                              .toList();

        return extracted.isEmpty() && SLICES.matcher(text).find()
               ? Stream.of(Found.found(Kind.SHELL, where + " (blueprint not extracted)", ""))
               : extracted.stream();
    }

    private static String withId(String toml) {
        return ID.matcher(toml).find()
               ? toml
               : PLACEHOLDER_ID + toml;
    }

    private static String asAetherRequires(String terra) {
        var aetherId = PLACEHOLDER_ID + ID.matcher(terra).replaceAll("");
        var aetherArtifacts = UNDOTTED_GROUP.matcher(aetherId).replaceAll("${key}org.example.");

        return BELOW_FLOOR.matcher(aetherArtifacts).replaceAll("${key}3");
    }

    private static boolean within(String path, String directory) {
        return path.startsWith(directory + "/") || path.contains("/" + directory + "/");
    }

    private static long line(String text, int offset) {
        return text.substring(0, offset)
                   .lines()
                   .count() + 1;
    }

    private static String read(Path file) {
        try {
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<Path> files() {
        var files = new ArrayList<Path>();

        try {
            Files.walkFileTree(ROOT, new Collector(files));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        return files;
    }

    private static final class Collector extends SimpleFileVisitor<Path> {
        private final List<Path> files;

        private Collector(List<Path> files) {
            this.files = files;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
            var name = directory.getFileName().toString();

            return ! directory.equals(ROOT) && (name.startsWith(".") || SKIPPED_DIRECTORIES.contains(name))
                   ? FileVisitResult.SKIP_SUBTREE
                   : FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            var name = file.getFileName().toString();

            if (name.endsWith(".toml") || name.endsWith(".md") || name.endsWith(".sh")) {
                files.add(file);
            }

            return FileVisitResult.CONTINUE;
        }
    }

    private static Path repositoryRoot(Path start) {
        return Stream.iterate(start, path -> path != null, Path::getParent)
                     .filter(path -> Files.isDirectory(path.resolve("changelog.d")))
                     .findFirst()
                     .orElseThrow(() -> new IllegalStateException("repository root not found above " + start));
    }
}
