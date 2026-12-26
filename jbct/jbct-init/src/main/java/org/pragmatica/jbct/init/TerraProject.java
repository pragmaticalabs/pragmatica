package org.pragmatica.jbct.init;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// Where a Terra project keeps its application files, for the `jbct add-*` commands (#2793).
///
/// A project is a Terra project when it has the directory `src/main/terra`, which `terra:assemble` packages. Its blueprint is
/// written by hand (an Aether project's is generated from the slices at build time), so a new slice has to be entered there.
record TerraProject(Path directory) {
    static final String DIRECTORY = "src/main/terra";

    private static final Pattern BLUEPRINT_VERSION = Pattern.compile("(?m)^\\s*id\\s*=\\s*\"[^\":]+:[^\":]+:([^\":]+)\"");

    static Option<TerraProject> terraProject(Path projectDir) {
        return Option.some(projectDir.resolve(DIRECTORY))
                     .filter(Files::isDirectory)
                     .map(TerraProject::new);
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
        var kebabCase = sliceName.replaceAll("(?<!^)([A-Z])", "-$1").toLowerCase(Locale.ROOT);

        return groupId + ":" + artifactId + "-" + kebabCase + ":" + version;
    }

    /// Enter a slice in the blueprint, with the version the blueprint itself carries.
    Result<Path> addSlice(String groupId, String artifactId, String sliceName) {
        return Result.lift(Causes::fromThrowable,
                           () -> Files.readString(blueprint()))
                     .flatMap(content -> blueprintVersion(content).map(version -> content + sliceEntry(sliceArtifact(groupId,
                                                                                                                     artifactId,
                                                                                                                     sliceName,
                                                                                                                     version))))
                     .flatMap(content -> Result.lift(Causes::fromThrowable,
                                                     () -> Files.writeString(blueprint(),
                                                                             content)))
                     .mapError(this::blueprintNotUpdated);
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
