package org.pragmatica.jbct.init;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// Where a Terra project keeps its application files, for the `jbct add-*` commands (#2793).
///
/// A project is a Terra project when it has the file `src/main/terra/blueprint.toml`, which `terra:assemble` packages. The blueprint
/// is written by hand (an Aether project's is generated from the slices at build time), so a new slice has to be entered there.
record TerraProject(Path directory) {
    static final String DIRECTORY = "src/main/terra";

    private static final Pattern BLUEPRINT_VERSION = Pattern.compile("(?m)^\\s*id\\s*=\\s*\"[^\":]+:[^\":]+:([^\":]+)\"");

    private static final Fn1<Cause, String> ALREADY_NAMED = Causes.forOneValue("it already names %s. Choose a different slice name");

    static Option<TerraProject> terraProject(Path projectDir) {
        return Option.some(new TerraProject(projectDir.resolve(DIRECTORY))).filter(terra -> Files.isRegularFile(terra.blueprint()));
    }

    Path blueprint() {
        return directory.resolve("blueprint.toml");
    }

    Path resources() {
        return directory.resolve("resources.toml");
    }

    Path schema() {
        return directory.resolve("schema");
    }

    /// The artifact of a slice: the project's artifact, a dash and the slice name in kebab case, as the slice processor names it.
    static String sliceArtifact(String groupId, String artifactId, String sliceName, String version) {
        return sliceCoordinates(groupId, artifactId, sliceName) + version;
    }

    private static String sliceCoordinates(String groupId, String artifactId, String sliceName) {
        var kebabCase = sliceName.replaceAll("(?<!^)([A-Z])", "-$1").toLowerCase(Locale.ROOT);

        return groupId + ":" + artifactId + "-" + kebabCase + ":";
    }

    /// The blueprint's text with a new slice entered, in the version the blueprint itself carries. Nothing is written.
    Result<String> blueprintWith(String groupId, String artifactId, String sliceName) {
        var coordinates = sliceCoordinates(groupId, artifactId, sliceName);

        return Result.lift(() -> Files.readString(blueprint()))
                     .filter(ALREADY_NAMED.apply(coordinates),
                             content -> !content.contains("\"" + coordinates))
                     .flatMap(content -> blueprintVersion(content).map(version -> content + sliceEntry(coordinates + version)))
                     .mapError(this::blueprintNotUpdated);
    }

    Result<Path> writeBlueprint(String content) {
        return Result.lift(() -> Files.writeString(blueprint(), content)).mapError(this::blueprintNotUpdated);
    }

    private static Result<String> blueprintVersion(String content) {
        var matcher = BLUEPRINT_VERSION.matcher(content);

        return matcher.find()
               ? Result.success(matcher.group(1))
               : Causes.cause("it has no id = \"group:artifact:version\"").result();
    }

    private static String sliceEntry(String artifact) {
        return "\n[[slices]]\nartifact = \"" + artifact + "\"\n";
    }

    private Cause blueprintNotUpdated(Cause cause) {
        return Causes.cause("Cannot add the slice to " + blueprint() + ": " + cause.message());
    }
}
