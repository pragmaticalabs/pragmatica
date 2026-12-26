package org.pragmatica.jbct.init;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;


/// Adds a new slice to an existing Aether slice project.
public final class SliceAdder {
    private static final Pattern JAVA_IDENTIFIER = Pattern.compile("[A-Z][a-zA-Z0-9]*");
    private static final Cause SLICE_NAME_MISSING = Causes.cause("Slice name must not be null or empty");

    private static final Fn1<Cause, String> INVALID_SLICE_NAME = Causes.forOneValue("Slice name must be a valid Java identifier starting with uppercase: %s");

    private static final Fn1<Cause, Path> FILE_EXISTS = Causes.forOneValue("File already exists: %s. Remove it or choose a different slice name or package.");

    private final Path projectDir;
    private final String groupId;
    private final String artifactId;
    private final String basePackage;
    private final String sliceName;
    private final String slicePackage;

    private SliceAdder(Path projectDir,
                       String groupId,
                       String artifactId,
                       String basePackage,
                       String sliceName,
                       String slicePackage) {
        this.projectDir = projectDir;
        this.groupId = groupId;
        this.artifactId = artifactId;
        this.basePackage = basePackage;
        this.sliceName = sliceName;
        this.slicePackage = slicePackage;
    }

    /// Create a SliceAdder by reading the existing project's pom.xml.
    public static Result<SliceAdder> sliceAdder(Path projectDir, String sliceName) {
        return sliceAdder(projectDir, sliceName, null);
    }

    /// Create a SliceAdder with an optional package override.
    public static Result<SliceAdder> sliceAdder(Path projectDir, String sliceName, String packageOverride) {
        return validateSliceName(sliceName).flatMap(_ -> ProjectConfig.projectConfig(projectDir))
                                .flatMap(config -> buildSliceAdder(projectDir, sliceName, packageOverride, config));
    }

    /// Add the slice files to the existing project.
    public Result<List<Path>> addSlice() {
        return TerraProject.terraProject(projectDir).fold(() -> createDirectories().flatMap(_ -> createAllFiles()),
                                                          this::addTerraSlice);
    }

    public String sliceName() {
        return sliceName;
    }

    public String slicePackage() {
        return slicePackage;
    }

    /// Render the standard `slices/<Name>.toml` configuration content for the given
    /// slice name. Exposed so add-only config fixers (e.g. `fix-slice`) reuse the
    /// exact template written by [#addSlice()].
    public static String sliceConfigContent(String sliceName) {
        return SLICE_CONFIG_TEMPLATE.replace("{{sliceName}}", sliceName);
    }

    /// A Terra project has no per-slice Aether files; the slice is entered in its blueprint instead (#2793). Every refusal comes
    /// before the first write, and the blueprint is written last: it never names a slice that could not be created.
    private Result<List<Path>> addTerraSlice(TerraProject terra) {
        var packagePath = slicePackage.replace(".", "/");
        var slice = projectDir.resolve("src/main/java").resolve(packagePath).resolve(sliceName + ".java");
        var test = projectDir.resolve("src/test/java").resolve(packagePath).resolve(sliceName + "Test.java");
        var routes = projectDir.resolve("src/main/resources").resolve(packagePath).resolve("routes.toml");

        return Result.allOf(absent(slice),
                            absent(test),
                            absent(routes))
                     .flatMap(_ -> terra.blueprintWith(groupId, artifactId, sliceName))
                     .flatMap(blueprint -> Result.allOf(createTerraFile(slice, SLICE_INTERFACE_TEMPLATE),
                                                        createTerraFile(test, SLICE_TEST_TEMPLATE),
                                                        createTerraFile(routes, TERRA_ROUTES_TOML_TEMPLATE)).flatMap(files -> terra.writeBlueprint(blueprint)
                                                                                                                                   .map(path -> withPath(files,
                                                                                                                                                         path))));
    }

    private static Result<Path> absent(Path file) {
        return Result.success(file).filter(FILE_EXISTS.apply(file), path -> !Files.exists(path));
    }

    private Result<Path> createTerraFile(Path file, String template) {
        return Result.lift(() -> Files.createDirectories(file.getParent())).flatMap(_ -> ProjectFiles.writeNewFile(file,
                                                                                                                   substituteVariables(template)));
    }

    private static List<Path> withPath(List<Path> files, Path added) {
        return Stream.concat(files.stream(),
                             Stream.of(added))
                     .toList();
    }

    private Result<Unit> createDirectories() {
        try {
            var packagePath = slicePackage.replace(".", "/");
            var srcMainJava = projectDir.resolve("src/main/java");
            var srcTestJava = projectDir.resolve("src/test/java");
            var metaInfDeps = projectDir.resolve("src/main/resources/META-INF/dependencies");
            var slicesDir = projectDir.resolve("src/main/resources/slices");

            Files.createDirectories(srcMainJava.resolve(packagePath));
            Files.createDirectories(srcTestJava.resolve(packagePath));
            Files.createDirectories(metaInfDeps);
            Files.createDirectories(slicesDir);
            Files.createDirectories(projectDir.resolve("src/main/resources/" + packagePath));

            return Result.success(Unit.unit());
        } catch (Exception e) {
            return Causes.cause("Failed to create directories: " + e.getMessage()).result();
        }
    }

    private Result<List<Path>> createAllFiles() {
        var packagePath = slicePackage.replace(".", "/");
        var srcMainJava = projectDir.resolve("src/main/java");
        var srcTestJava = projectDir.resolve("src/test/java");

        return Result.allOf(ProjectFiles.writeNewFile(srcMainJava.resolve(packagePath).resolve(sliceName + ".java"),
                                                      substituteVariables(SLICE_INTERFACE_TEMPLATE)),
                            ProjectFiles.writeNewFile(projectDir.resolve("src/main/resources/" + packagePath
                                                                        + "/routes.toml"),
                                                      substituteVariables(ROUTES_TOML_TEMPLATE)),
                            ProjectFiles.writeNewFile(projectDir.resolve("src/main/resources/slices/" + sliceName
                                                                        + ".toml"),
                                                      substituteVariables(SLICE_CONFIG_TEMPLATE)),
                            ProjectFiles.writeNewFile(projectDir.resolve("src/main/resources/META-INF/dependencies/" + slicePackage
                                                                        + "." + sliceName),
                                                      "# Slice dependencies (one artifact per line)\n"),
                            ProjectFiles.writeNewFile(srcTestJava.resolve(packagePath).resolve(sliceName + "Test.java"),
                                                      substituteVariables(SLICE_TEST_TEMPLATE)));
    }

    private static Result<Unit> validateSliceName(String sliceName) {
        return Verify.ensure(sliceName, Verify.Is::present, SLICE_NAME_MISSING)
                     .flatMap(name -> Verify.ensure(name, Verify.Is::matches, JAVA_IDENTIFIER, INVALID_SLICE_NAME))
                     .mapToUnit();
    }

    private static Result<SliceAdder> buildSliceAdder(Path projectDir,
                                                      String sliceName,
                                                      String packageOverride,
                                                      ProjectConfig config) {
        var basePackage = config.basePackage();
        var slicePackage = resolveSlicePackage(config, sliceName, packageOverride);
        var slicePackagePath = projectDir.resolve("src/main/java/" + slicePackage.replace(".", "/"));

        if (Files.exists(slicePackagePath)) {
            return Causes.cause("Package already exists: " + slicePackage
                               + ". Choose a different slice name or package.").result();
        }

        return Result.success(new SliceAdder(projectDir,
                                             config.groupId(),
                                             config.artifactId(),
                                             basePackage,
                                             sliceName,
                                             slicePackage));
    }

    private static String resolveSlicePackage(ProjectConfig config, String sliceName, String packageOverride) {
        return Option.option(packageOverride)
                     .filter(Verify.Is::notBlank)
                     .map(config::resolvePackage)
                     .or(() -> config.basePackage() + "." + sliceName.toLowerCase(Locale.ROOT));
    }

    private String substituteVariables(String template) {
        var factoryMethodName = Character.toLowerCase(sliceName.charAt(0)) + sliceName.substring(1);
        var kebabCase = sliceName.replaceAll("([a-z])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);

        return template.replace("{{slicePackage}}", slicePackage)
                       .replace("{{sliceName}}", sliceName)
                       .replace("{{factoryMethodName}}", factoryMethodName)
                       .replace("{{kebabCase}}", kebabCase);
    }

    // Inline templates
    // The slice and its test are the project initializer's own templates (#1998): a second copy drifted from the linter
    // (`jbct add-slice` generated a cause record that `jbct lint` rejects).
    private static final String SLICE_INTERFACE_TEMPLATE = SliceProjectInitializer.SLICE_INTERFACE_TEMPLATE;
    private static final String SLICE_TEST_TEMPLATE = SliceProjectInitializer.SLICE_TEST_TEMPLATE;

    private static final String ROUTES_TOML_TEMPLATE = """
        prefix = "/api/{{kebabCase}}"

        [routes]
        greet = "GET /hello/{name}"

        [errors]
        default = 500
        HTTP_422 = ["*Invalid*"]
        """;

    private static final String TERRA_ROUTES_TOML_TEMPLATE = ROUTES_TOML_TEMPLATE.replace("[routes]",
                                                                                          "[security]\ndefault = \"public\"\n\n[routes]");

    private static final String SLICE_CONFIG_TEMPLATE = """
        # Slice configuration for {{sliceName}}
        # This file is read by the annotation processor and blueprint generator

        [blueprint]
        # Number of instances to deploy (default: 3)
        instances = 3
        """;
}
