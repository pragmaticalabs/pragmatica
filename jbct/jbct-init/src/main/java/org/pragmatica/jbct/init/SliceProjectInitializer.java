package org.pragmatica.jbct.init;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Initializes a new Aether slice project structure.
public final class SliceProjectInitializer {
    private static final Logger log = LoggerFactory.getLogger(SliceProjectInitializer.class);
    private static final String TEMPLATES_PATH = "/templates/slice/";
    // Default versions - used as fallback when offline
    private static final String DEFAULT_JBCT_VERSION = GitHubVersionResolver.defaultJbctVersion();
    private static final String DEFAULT_PRAGMATICA_VERSION = GitHubVersionResolver.defaultPragmaticaVersion();
    private static final String DEFAULT_AETHER_VERSION = GitHubVersionResolver.defaultAetherVersion();
    private static final Cause ARTIFACT_ID_MISSING = Causes.cause("artifactId must not be null or empty");
    private static final Cause GROUP_ID_MISSING = Causes.cause("groupId must not be null or empty");

    private final Path projectDir;
    private final String groupId;
    private final String artifactId;
    private final String basePackage;
    private final String sliceName;
    private final String jbctVersion;
    private final String pragmaticaVersion;
    private final String aetherVersion;

    private SliceProjectInitializer(Path projectDir,
                                    String groupId,
                                    String artifactId,
                                    String basePackage,
                                    String sliceName,
                                    String jbctVersion,
                                    String pragmaticaVersion,
                                    String aetherVersion) {
        this.projectDir = projectDir;
        this.groupId = groupId;
        this.artifactId = artifactId;
        this.basePackage = basePackage;
        this.sliceName = sliceName;
        this.jbctVersion = jbctVersion;
        this.pragmaticaVersion = pragmaticaVersion;
        this.aetherVersion = aetherVersion;
    }

    /// Create initializer with project parameters, fetching latest versions from GitHub.
    /// Slice name is derived from artifact ID.
    public static Result<SliceProjectInitializer> sliceProjectInitializer(Path projectDir,
                                                                          String groupId,
                                                                          String artifactId) {
        return sliceProjectInitializer(projectDir,
                                       groupId,
                                       artifactId,
                                       null,
                                       GitHubVersionResolver.gitHubVersionResolver());
    }

    /// Create initializer with project parameters and version resolver.
    /// Slice name is derived from artifact ID.
    public static Result<SliceProjectInitializer> sliceProjectInitializer(Path projectDir,
                                                                          String groupId,
                                                                          String artifactId,
                                                                          GitHubVersionResolver resolver) {
        return sliceProjectInitializer(projectDir, groupId, artifactId, null, resolver);
    }

    /// Create initializer with explicit slice name, fetching latest versions from GitHub.
    public static Result<SliceProjectInitializer> sliceProjectInitializer(Path projectDir,
                                                                          String groupId,
                                                                          String artifactId,
                                                                          String sliceName) {
        return sliceProjectInitializer(projectDir,
                                       groupId,
                                       artifactId,
                                       sliceName,
                                       GitHubVersionResolver.gitHubVersionResolver());
    }

    /// Create initializer with explicit slice name and version resolver.
    /// The resolver is consulted only once the coordinates are valid.
    public static Result<SliceProjectInitializer> sliceProjectInitializer(Path projectDir,
                                                                          String groupId,
                                                                          String artifactId,
                                                                          String sliceName,
                                                                          GitHubVersionResolver resolver) {
        return validateCoordinates(groupId, artifactId).flatMap(_ -> sliceProjectInitializer(projectDir,
                                                                                             groupId,
                                                                                             artifactId,
                                                                                             sliceName,
                                                                                             resolver.jbctVersion(),
                                                                                             resolver.pragmaticaLiteVersion(),
                                                                                             resolver.aetherVersion()));
    }

    /// Create initializer with explicit versions (no GitHub resolution).
    public static Result<SliceProjectInitializer> sliceProjectInitializer(Path projectDir,
                                                                          String groupId,
                                                                          String artifactId,
                                                                          String sliceName,
                                                                          String jbctVersion,
                                                                          String pragmaticaVersion,
                                                                          String aetherVersion) {
        return validateCoordinates(groupId, artifactId).map(_ -> new SliceProjectInitializer(projectDir,
                                                                                             groupId,
                                                                                             artifactId,
                                                                                             basePackage(groupId,
                                                                                                         artifactId),
                                                                                             effectiveSliceName(sliceName,
                                                                                                                artifactId),
                                                                                             jbctVersion,
                                                                                             pragmaticaVersion,
                                                                                             aetherVersion));
    }

    private static Result<Unit> validateCoordinates(String groupId, String artifactId) {
        return Verify.ensure(artifactId, Verify.Is::present, ARTIFACT_ID_MISSING)
                     .flatMap(_ -> Verify.ensure(groupId, Verify.Is::present, GROUP_ID_MISSING))
                     .mapToUnit();
    }

    private static String basePackage(String groupId, String artifactId) {
        return groupId + "." + artifactId.replace("-", "");
    }

    /// The explicit slice name when one is given, otherwise derived from the artifact ID.
    private static String effectiveSliceName(String sliceName, String artifactId) {
        return Option.option(sliceName)
                     .filter(Verify.Is::notBlank)
                     .or(() -> ProjectFiles.toCamelCase(artifactId));
    }

    /// Initialize the slice project structure.
    ///
    /// @return List of created files
    public Result<List<Path>> initialize() {
        return createDirectories().flatMap(_ -> createAllFiles());
    }

    private Result<Unit> createDirectories() {
        try {
            var srcMainJava = projectDir.resolve("src/main/java");
            var srcTestJava = projectDir.resolve("src/test/java");
            var srcTestResources = projectDir.resolve("src/test/resources");
            var metaInfDeps = projectDir.resolve("src/main/resources/META-INF/dependencies");
            var slicesDir = projectDir.resolve("src/main/resources/slices");
            var schemaDir = projectDir.resolve("schema");

            Files.createDirectories(srcMainJava);
            Files.createDirectories(srcTestJava);
            Files.createDirectories(srcTestResources);
            Files.createDirectories(metaInfDeps);
            Files.createDirectories(slicesDir);
            Files.createDirectories(schemaDir);
            var packagePath = basePackage.replace(".", "/");
            var sliceSubPackage = sliceName.toLowerCase(Locale.ROOT);

            Files.createDirectories(srcMainJava.resolve(packagePath + "/" + sliceSubPackage));
            Files.createDirectories(srcTestJava.resolve(packagePath + "/" + sliceSubPackage));
            Files.createDirectories(projectDir.resolve("src/main/resources/" + packagePath + "/" + sliceSubPackage));

            return Result.success(Unit.unit());
        } catch (Exception e) {
            return Causes.cause("Failed to create directories: " + e.getMessage()).result();
        }
    }

    private Result<List<Path>> createAllFiles() {
        return Result.allOf(createProjectFiles(),
                            createSourceFiles(),
                            createTestResources(),
                            createDeployScripts(),
                            createSliceConfigFiles(),
                            createInfraFiles(),
                            createRunScripts(),
                            createRoutes(),
                            createSchema()).flatMap(this::combineWithDependencyManifest);
    }

    private Result<List<Path>> combineWithDependencyManifest(List<List<Path>> fileLists) {
        return createDependencyManifest().map(manifest -> combineFileLists(fileLists, manifest));
    }

    private List<Path> combineFileLists(List<List<Path>> fileLists, Path manifest) {
        var allFiles = fileLists.stream()
                                .flatMap(List::stream)
                                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));

        allFiles.add(manifest);

        return allFiles;
    }

    private Result<List<Path>> createSliceConfigFiles() {
        var slicesDir = projectDir.resolve("src/main/resources/slices");

        return createFile("slice.toml.template", slicesDir.resolve(sliceName + ".toml")).map(path -> List.of(path));
    }

    private Result<List<Path>> createProjectFiles() {
        return Result.allOf(createFile("pom.xml.template", projectDir.resolve("pom.xml")),
                            createFile("jbct.toml.template", projectDir.resolve("jbct.toml")),
                            createFile("gitignore.template", projectDir.resolve(".gitignore")));
    }

    private Result<List<Path>> createSourceFiles() {
        var sliceSubPackage = sliceName.toLowerCase(Locale.ROOT);
        var packagePath = basePackage.replace(".", "/") + "/" + sliceSubPackage;
        var srcMainJava = projectDir.resolve("src/main/java");
        var srcTestJava = projectDir.resolve("src/test/java");

        return Result.allOf(createFile("Slice.java.template",
                                       srcMainJava.resolve(packagePath).resolve(sliceName + ".java")),
                            createFile("SliceTest.java.template",
                                       srcTestJava.resolve(packagePath).resolve(sliceName + "Test.java")));
    }

    private Result<List<Path>> createTestResources() {
        var srcTestResources = projectDir.resolve("src/test/resources");

        return createFile("log4j2-test.xml.template", srcTestResources.resolve("log4j2-test.xml")).map(path -> List.of(path));
    }

    private Result<List<Path>> createDeployScripts() {
        return Result.allOf(createFile("deploy-forge.sh.template",
                                       projectDir.resolve("deploy-forge.sh")),
                            createFile("deploy-test.sh.template",
                                       projectDir.resolve("deploy-test.sh")),
                            createFile("deploy-prod.sh.template",
                                       projectDir.resolve("deploy-prod.sh")))
                     .onSuccess(scripts -> scripts.forEach(SliceProjectInitializer::makeExecutable));
    }

    private Result<List<Path>> createInfraFiles() {
        return Result.allOf(createFile("forge.toml.template", projectDir.resolve("forge.toml")),
                            createFile("aether.toml.template", projectDir.resolve("aether.toml")),
                            createFile("README.md.template", projectDir.resolve("README.md")));
    }

    private Result<List<Path>> createRunScripts() {
        return Result.allOf(createFile("run-forge.sh.template",
                                       projectDir.resolve("run-forge.sh")),
                            createFile("start-postgres.sh.template",
                                       projectDir.resolve("start-postgres.sh")),
                            createFile("stop-postgres.sh.template",
                                       projectDir.resolve("stop-postgres.sh")))
                     .onSuccess(scripts -> scripts.forEach(SliceProjectInitializer::makeExecutable));
    }

    private Result<List<Path>> createRoutes() {
        var sliceSubPackage = sliceName.toLowerCase(Locale.ROOT);
        var packagePath = basePackage.replace(".", "/") + "/" + sliceSubPackage;
        var routesDir = projectDir.resolve("src/main/resources/" + packagePath);

        return createFile("routes.toml.template", routesDir.resolve("routes.toml")).map(path -> List.of(path));
    }

    private Result<List<Path>> createSchema() {
        return createFile("init.sql.template", projectDir.resolve("schema/init.sql")).map(path -> List.of(path));
    }

    private Result<Path> createDependencyManifest() {
        try {
            var resources = projectDir.resolve("src/main/resources/META-INF/dependencies");
            var dependencyFile = resources.resolve(basePackage
                                                  + "." + sliceName.toLowerCase(Locale.ROOT)
                                                  + "." + sliceName);

            Files.writeString(dependencyFile, "# Slice dependencies (one artifact per line)\n");

            return Result.success(dependencyFile);
        } catch (Exception e) {
            return Causes.cause("Failed to create dependency manifest: " + e.getMessage()).result();
        }
    }

    private Result<Path> createFile(String templateName, Path targetPath) {
        if (Files.exists(targetPath)) {
            return Result.success(targetPath);
        }

        try (var in = getClass().getResourceAsStream(TEMPLATES_PATH + templateName)) {
            if (in == null) {
                return createFromInlineTemplate(templateName, targetPath);
            }

            var content = new String(in.readAllBytes(), StandardCharsets.UTF_8);

            content = substituteVariables(content);
            Files.writeString(targetPath, content);

            return Result.success(targetPath);
        } catch (IOException e) {
            return Causes.cause("Failed to create " + targetPath + ": " + e.getMessage()).result();
        }
    }

    private Result<Path> createFromInlineTemplate(String templateName, Path targetPath) {
        return getInlineTemplate(templateName).toResult(Causes.cause("Template not found: " + templateName))
                                .flatMap(template -> writeTemplate(template, targetPath));
    }

    private Result<Path> writeTemplate(String template, Path targetPath) {
        try {
            var content = substituteVariables(template);

            Files.writeString(targetPath, content);

            return Result.success(targetPath);
        } catch (IOException e) {
            return Causes.cause("Failed to create " + targetPath + ": " + e.getMessage()).result();
        }
    }

    private Option<String> getInlineTemplate(String templateName) {
        return switch (templateName) {
            case "pom.xml.template" -> Option.some(SLICE_POM_TEMPLATE);
            case "jbct.toml.template" -> Option.some(JBCT_TOML_TEMPLATE);
            case "gitignore.template" -> Option.some(GITIGNORE_TEMPLATE);
            case "Slice.java.template" -> Option.some(SLICE_INTERFACE_TEMPLATE);
            case "SliceTest.java.template" -> Option.some(SLICE_TEST_TEMPLATE);
            case "log4j2-test.xml.template" -> Option.some(LOG4J2_TEST_XML_TEMPLATE);
            case "deploy-forge.sh.template" -> Option.some(DEPLOY_FORGE_TEMPLATE);
            case "deploy-test.sh.template" -> Option.some(DEPLOY_TEST_TEMPLATE);
            case "deploy-prod.sh.template" -> Option.some(DEPLOY_PROD_TEMPLATE);
            case "slice.toml.template" -> Option.some(SLICE_CONFIG_TEMPLATE);
            case "forge.toml.template" -> Option.some(FORGE_TOML_TEMPLATE);
            case "aether.toml.template" -> Option.some(AETHER_TOML_TEMPLATE);
            case "run-forge.sh.template" -> Option.some(RUN_FORGE_SH_TEMPLATE);
            case "start-postgres.sh.template" -> Option.some(START_POSTGRES_SH_TEMPLATE);
            case "stop-postgres.sh.template" -> Option.some(STOP_POSTGRES_SH_TEMPLATE);
            case "init.sql.template" -> Option.some(SCHEMA_INIT_SQL_TEMPLATE);
            case "README.md.template" -> Option.some(README_MD_TEMPLATE);
            case "routes.toml.template" -> Option.some(ROUTES_TOML_TEMPLATE);
            default -> Option.none();
        };
    }

    private String substituteVariables(String content) {
        var slicePackage = basePackage + "." + sliceName.toLowerCase(Locale.ROOT);

        return content.replace("{{groupId}}", groupId)
                      .replace("{{artifactId}}", artifactId)
                      .replace("{{sliceName}}", sliceName)
                      .replace("{{slicePackage}}", slicePackage)
                      .replace("{{basePackage}}", basePackage)
                      .replace("{{factoryMethodName}}",
                               Character.toLowerCase(sliceName.charAt(0)) + sliceName.substring(1))
                      .replace("{{jbctVersion}}", jbctVersion)
                      .replace("{{pragmaticaVersion}}", pragmaticaVersion)
                      .replace("{{aetherVersion}}", aetherVersion);
    }

    private static void makeExecutable(Path path) {
        try {
            var perms = Files.getPosixFilePermissions(path);

            perms.add(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
            perms.add(java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE);
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException e) {
            log.debug("POSIX permissions not supported on this platform for {}", path);
        } catch (IOException e) {
            log.debug("Failed to set executable permission on {}: {}", path, e.getMessage());
        }
    }

    // Inline templates
    private static final String SLICE_POM_TEMPLATE = """
        <?xml version="1.0" encoding="UTF-8"?>
        <project xmlns="http://maven.apache.org/POM/4.0.0"
                 xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                 xsi:schemaLocation="http://maven.apache.org/POM/4.0.0
                                     http://maven.apache.org/xsd/maven-4.0.0.xsd">
            <modelVersion>4.0.0</modelVersion>

            <groupId>{{groupId}}</groupId>
            <artifactId>{{artifactId}}</artifactId>
            <version>1.0.0-SNAPSHOT</version>
            <packaging>jar</packaging>

            <name>{{sliceName}} Slice</name>
            <description>Aether slice: {{sliceName}}</description>

            <properties>
                <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                <!-- Reproducible builds: the same sources build byte-identical jars, so re-pushing one version to the
                     write-once cluster repository is the idempotent 200, not a 409. Bump it to change the jar bytes. -->
                <project.build.outputTimestamp>2025-01-01T00:00:00Z</project.build.outputTimestamp>
                <maven.compiler.release>25</maven.compiler.release>
                <pragmatica-lite.version>{{pragmaticaVersion}}</pragmatica-lite.version>
                <aether.version>{{aetherVersion}}</aether.version>
                <jbct.version>{{jbctVersion}}</jbct.version>
            </properties>

            <dependencies>
                <!-- Pragmatica Lite Core (provided by Aether runtime) -->
                <dependency>
                    <groupId>org.pragmatica-lite</groupId>
                    <artifactId>core</artifactId>
                    <version>${pragmatica-lite.version}</version>
                    <scope>provided</scope>
                </dependency>

                <!-- Aether Slice API (provided by Aether runtime) -->
                <dependency>
                    <groupId>org.pragmatica-lite.aether</groupId>
                    <artifactId>slice-annotations</artifactId>
                    <version>${aether.version}</version>
                    <scope>provided</scope>
                </dependency>
                <dependency>
                    <groupId>org.pragmatica-lite.aether</groupId>
                    <artifactId>slice-api</artifactId>
                    <version>${aether.version}</version>
                    <scope>provided</scope>
                </dependency>

                <!-- Slice Annotation Processor -->
                <dependency>
                    <groupId>org.pragmatica-lite</groupId>
                    <artifactId>slice-processor</artifactId>
                    <version>${jbct.version}</version>
                    <scope>provided</scope>
                </dependency>

                <!-- JBCT-ASYNC-01 check: listed here and in the processor path below (the dependency orders the reactor;
                     a processor path makes javac ignore provided dependencies) -->
                <dependency>
                    <groupId>org.pragmatica-lite</groupId>
                    <artifactId>jbct-async-check</artifactId>
                    <version>${jbct.version}</version>
                    <scope>provided</scope>
                </dependency>

                <!-- HTTP Routing Adapter (required for routes.toml) -->
                <dependency>
                    <groupId>org.pragmatica-lite.aether</groupId>
                    <artifactId>http-routing-adapter</artifactId>
                    <version>${aether.version}</version>
                    <scope>provided</scope>
                </dependency>

                <!-- Resource Provisioning API (provided by Aether runtime) -->
                <dependency>
                    <groupId>org.pragmatica-lite.aether</groupId>
                    <artifactId>resource-api</artifactId>
                    <version>${aether.version}</version>
                    <scope>provided</scope>
                </dependency>

                <!-- Testing -->
                <dependency>
                    <groupId>org.junit.jupiter</groupId>
                    <artifactId>junit-jupiter</artifactId>
                    <version>5.11.0</version>
                    <scope>test</scope>
                </dependency>
                <dependency>
                    <groupId>org.assertj</groupId>
                    <artifactId>assertj-core</artifactId>
                    <version>3.26.3</version>
                    <scope>test</scope>
                </dependency>
                <dependency>
                    <groupId>org.apache.logging.log4j</groupId>
                    <artifactId>log4j-slf4j2-impl</artifactId>
                    <version>2.24.3</version>
                    <scope>test</scope>
                </dependency>
                <dependency>
                    <groupId>org.apache.logging.log4j</groupId>
                    <artifactId>log4j-core</artifactId>
                    <version>2.24.3</version>
                    <scope>test</scope>
                </dependency>
            </dependencies>

            <build>
                <plugins>
                    <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-compiler-plugin</artifactId>
                        <version>3.14.0</version>
                        <configuration>
                            <annotationProcessorPaths>
                                <path>
                                    <groupId>org.pragmatica-lite</groupId>
                                    <artifactId>slice-processor</artifactId>
                                    <version>${jbct.version}</version>
                                </path>
                                <path>
                                    <groupId>org.pragmatica-lite</groupId>
                                    <artifactId>jbct-async-check</artifactId>
                                    <version>${jbct.version}</version>
                                </path>
                            </annotationProcessorPaths>
                            <compilerArgs>
                                <arg>-Aslice.groupId={{groupId}}</arg>
                                <arg>-Aslice.artifactId={{artifactId}}</arg>
                            </compilerArgs>
                        </configuration>
                    </plugin>
                    <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-surefire-plugin</artifactId>
                        <version>3.5.2</version>
                    </plugin>
                    <plugin>
                        <groupId>org.pragmatica-lite</groupId>
                        <artifactId>jbct-maven-plugin</artifactId>
                        <version>${jbct.version}</version>
                        <executions>
                            <execution>
                                <id>jbct-check</id>
                                <goals>
                                    <goal>format-check</goal>
                                    <goal>lint</goal>
                                </goals>
                            </execution>
                            <execution>
                                <id>slice-deps</id>
                                <goals>
                                    <goal>collect-slice-deps</goal>
                                </goals>
                            </execution>
                            <execution>
                                <id>slice-package</id>
                                <goals>
                                    <goal>package-slices</goal>
                                    <goal>generate-blueprint</goal>
                                </goals>
                            </execution>
                            <execution>
                                <id>slice-install</id>
                                <goals>
                                    <goal>install-slices</goal>
                                </goals>
                            </execution>
                            <execution>
                                <id>slice-verify</id>
                                <goals>
                                    <goal>verify-slice</goal>
                                </goals>
                            </execution>
                        </executions>
                    </plugin>
                </plugins>
            </build>
        </project>
        """;

    private static final String JBCT_TOML_TEMPLATE = """
        [project]
        basePackage = "{{basePackage}}"

        [format]
        maxLineLength = 120
        indentSize = 4

        [lint]
        mode = "business"
        failOnWarning = false
        # excludePackages = ["some.generated.**"]
        """;

    private static final String GITIGNORE_TEMPLATE = """
        target/
        *.class
        *.jar
        *.log
        .idea/
        *.iml
        .DS_Store
        # Forge writes this project's durable cluster state here (#718).
        .aether/
        """;

    /// Shared with [SliceAdder] (#1998): `jbct add-slice` generated its own copy, which drifted from the linter.
    /// The slice is a use case, so it carries `@UseCase` (the anchor of the package model) as well as `@Slice` (#2530).
    static final String SLICE_INTERFACE_TEMPLATE = """
        package {{slicePackage}};

        import org.pragmatica.aether.slice.annotation.Slice;
        import org.pragmatica.lang.Cause;
        import org.pragmatica.lang.Promise;
        import org.pragmatica.lang.Result;
        import org.pragmatica.lang.UseCase;
        import org.pragmatica.lang.Verify;


        /// {{sliceName}} slice.
        @UseCase
        @Slice
        public interface {{sliceName}} {
            record ValidGreetRequest(String name) {
                public static Result<ValidGreetRequest> validGreetRequest(String name) {
                    return Verify.ensure(name, Verify.Is::present, GreetError.General.INVALID_NAME).map(ValidGreetRequest::new);
                }
            }

            record GreetResponse(String greeting) {}

            sealed interface GreetError extends Cause {
                enum General implements GreetError {
                    INVALID_NAME("Name cannot be empty");
                    private final String message;
                    General(String message) {
                        this.message = message;
                    }
                    @Override
                    public String message() {
                        return message;
                    }
                }
            }

            Promise<GreetResponse> greet(String name);

            static {{sliceName}} {{factoryMethodName}}() {
                return {{sliceName}}::doGreet;
            }

            private static Promise<GreetResponse> doGreet(String name) {
                return ValidGreetRequest.validGreetRequest(name)
                                        .map({{sliceName}}::toGreeting)
                                        .async();
            }

            private static GreetResponse toGreeting(ValidGreetRequest request) {
                return new GreetResponse("Hello, " + request.name() + "!");
            }
        }
        """;

    /// Shared with [SliceAdder] (#1998): `jbct add-slice` generated its own copy, which drifted from the linter.
    static final String SLICE_TEST_TEMPLATE = """
        package {{slicePackage}};

        import org.junit.jupiter.api.Test;

        import static org.assertj.core.api.Assertions.assertThat;
        import static org.junit.jupiter.api.Assertions.fail;


        class {{sliceName}}Test {
            private final {{sliceName}} slice = {{sliceName}}.{{factoryMethodName}}();

            @Test
            void greet_validName_returnsGreeting() {
                slice.greet("World")
                     .await()
                     .onFailure(cause -> fail(cause.message()))
                     .onSuccess(r -> assertThat(r.greeting()).isEqualTo("Hello, World!"));
            }

            @Test
            void greet_emptyName_returnsError() {
                slice.greet("")
                     .await()
                     .onSuccess(r -> fail("Expected failure for empty name"))
                     .onFailure(cause -> assertThat(cause.message()).isEqualTo("Name cannot be empty"));
            }
        }
        """;

    private static final String DEPLOY_FORGE_TEMPLATE = """
        #!/bin/bash
        # Deploy slice to local Aether Forge (development)
        # Uses local Maven repository - Forge reads from ~/.m2/repository
        set -e

        echo "Building and installing to local repository..."
        mvn clean install -DskipTests

        echo ""
        echo "Slice installed to local Maven repository."
        echo "Forge (with repositories=[\"local\"]) will automatically pick up changes."
        echo ""
        echo "If Forge is running, the slice is now available."
        """;

    /// The cluster's artifact repository is write-once and takes no SNAPSHOT (#1778), so a test deploy stamps a
    /// unique RELEASE version per push: `<base>-<short git sha>` from a clean git checkout (the version then names
    /// the commit), else `<base>-<UTC timestamp>`. `DEPLOY_STAMP` overrides the stamp. The pom is stamped for the
    /// build and restored on exit. The generated pom pins `project.build.outputTimestamp` (and the slice tooling writes no
    /// wall-clock stamps), so one commit builds byte-identical jars and a re-run is the idempotent re-push.
    private static final String DEPLOY_TEST_TEMPLATE = """
        #!/bin/bash
        # Deploy this slice to a test Aether cluster.
        #
        # Requires the `aether` CLI on PATH, pointed at your test cluster with either
        #   -c <host:port>            (per invocation), or
        #   AETHER_ENDPOINT=<host:port>  (environment).
        #
        # The cluster's artifact repository is write-once and takes no SNAPSHOT, so every push is stamped with a
        # unique release version: <base>-<short git sha> from a clean git checkout, otherwise <base>-<UTC timestamp>
        # (override with DEPLOY_STAMP). The pom is restored afterwards. The generated pom pins
        # project.build.outputTimestamp, so the same commit builds byte-identical jars and re-running this script on it
        # is an idempotent re-push. If the repository still refuses a version (409, different jar bytes), the sources
        # changed: commit them, or set DEPLOY_STAMP.
        set -e

        BASE_VERSION=$(mvn -q -N help:evaluate -Dexpression=project.version -DforceStdout)
        BASE_VERSION="${BASE_VERSION%-SNAPSHOT}"

        if [ -n "${DEPLOY_STAMP:-}" ]; then
            STAMP="$DEPLOY_STAMP"
        elif git rev-parse --is-inside-work-tree >/dev/null 2>&1 && [ -z "$(git status --porcelain)" ]; then
            STAMP=$(git rev-parse --short=8 HEAD)
        else
            STAMP=$(date -u +%Y%m%d%H%M%S)
        fi

        VERSION="${BASE_VERSION}-${STAMP}"
        COORDS="{{groupId}}:{{artifactId}}:${VERSION}"

        POM_BACKUP=$(mktemp)
        cp pom.xml "$POM_BACKUP"
        trap 'cp "$POM_BACKUP" pom.xml; rm -f "$POM_BACKUP"' EXIT

        echo "Stamping release version $VERSION..."
        mvn -q versions:set -DnewVersion="$VERSION" -DgenerateBackupPoms=false

        echo "Building and installing to local Maven repository..."
        mvn clean install -DskipTests

        echo ""
        echo "Pushing blueprint + slice artifacts to the cluster repository..."
        aether artifacts push "$COORDS"

        echo ""
        echo "Deploying blueprint $COORDS..."
        aether blueprints deploy "$COORDS" --wait

        echo ""
        echo "Deployed $COORDS to test cluster."
        """;

    /// A production deploy needs a real release version, chosen by a person: it refuses a SNAPSHOT before the
    /// confirmation prompt and before any build (#1778).
    private static final String DEPLOY_PROD_TEMPLATE = """
        #!/bin/bash
        # Deploy this slice to a PRODUCTION Aether cluster.
        #
        # Prerequisites:
        #   1. A provisioned cluster. To create one, use `aether cluster bootstrap`
        #      with a bootstrap TOML — see `aether cluster bootstrap --help` and the
        #      bootstrap configuration reference in the Aether docs (docs/reference/).
        #   2. The `aether` CLI on PATH, pointed at your cluster with either
        #        -c <host:port>              (per invocation), or
        #        AETHER_ENDPOINT=<host:port>    (environment).
        #   3. A release version in the pom (not a SNAPSHOT).
        set -e

        VERSION=$(mvn -q -N help:evaluate -Dexpression=project.version -DforceStdout)

        case "$VERSION" in
            *-SNAPSHOT)
                echo "ERROR: the project version is $VERSION, a SNAPSHOT." >&2
                echo "A production deploy needs a release version: the cluster's artifact repository is" >&2
                echo "write-once and takes no SNAPSHOT. Set one, commit it, and run this script again:" >&2
                echo "    mvn versions:set -DnewVersion=1.0.0" >&2
                exit 1
                ;;
        esac

        COORDS="{{groupId}}:{{artifactId}}:${VERSION}"

        echo "WARNING: Deploying $COORDS to PRODUCTION"
        echo ""
        read -p "Are you sure? (yes/no): " confirm

        if [ "$confirm" != "yes" ]; then
            echo "Deployment cancelled."
            exit 1
        fi

        echo ""
        echo "Building and verifying..."
        mvn clean verify

        echo ""
        echo "Pushing blueprint + slice artifacts to the cluster repository..."
        aether artifacts push "$COORDS"

        echo ""
        echo "Deploying blueprint $COORDS..."
        aether blueprints deploy "$COORDS" --wait

        echo ""
        echo "Deployed to production."
        """;

    private static final String SLICE_CONFIG_TEMPLATE = """
        # Slice configuration for {{sliceName}}
        # This file is read by the annotation processor and blueprint generator

        [blueprint]
        # Number of instances to deploy (default: 3)
        instances = 3
        """;

    private static final String LOG4J2_TEST_XML_TEMPLATE = """
        <?xml version="1.0" encoding="UTF-8"?>
        <Configuration status="WARN">
            <Appenders>
                <Console name="Console" target="SYSTEM_OUT">
                    <PatternLayout pattern="%d{HH:mm:ss.SSS} [%t] %-5level %c{1.}.%M() - %msg%n"/>
                </Console>
            </Appenders>
            <Loggers>
                <Root level="info"><AppenderRef ref="Console"/></Root>
                <Logger name="io.netty" level="error"/>

                <Logger name="org.h2" level="error"/>
            </Loggers>
        </Configuration>
        """;

    private static final String FORGE_TOML_TEMPLATE = """
        # Forge local development cluster
        [cluster]
        nodes = 5
        management_port = 5150
        forge_port = 8888
        app_http_port = 8070

        [observability]
        depth_threshold = -1

        [database]
        enabled = false
        """;

    private static final String AETHER_TOML_TEMPLATE = """
        # Aether runtime configuration
        #
        # --- Cloud provisioning (production) ---
        # `./run-forge.sh` runs a local, in-JVM simulator and needs nothing here. To provision a
        # real cluster, use `aether cluster bootstrap` with a bootstrap TOML — see
        # `aether cluster bootstrap --help` and the bootstrap configuration reference in the Aether
        # docs (docs/reference/) for a minimal, provider-specific example. `./deploy-prod.sh`
        # then pushes and deploys this slice to that cluster.
        #
        # --- Database (optional) ---
        # Uncomment to enable database access (requires running PostgreSQL):
        # [database]
        # async_url = "postgresql://postgres:postgres@localhost:5432/forge"
        #
        # [database.pool_config]
        # min_connections = 4
        # max_connections = 20
        # connection_timeout = "30s"
        # idle_timeout = "10m"
        # max_lifetime = "30m"
        # validation_query = ""
        # leak_detection_timeout = "0s"
        # io_threads = 0
        """;

    private static final String RUN_FORGE_SH_TEMPLATE = """
        #!/bin/bash
        # Start local Aether Forge cluster
        set -e
        SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

        echo "Building {{artifactId}} slice..."
        mvn clean install -DskipTests -q

        # Find aether-forge
        if command -v aether-forge >/dev/null 2>&1; then
            FORGE_CMD="aether-forge"
        elif [ -f "$HOME/.aether/bin/aether-forge" ]; then
            FORGE_CMD="$HOME/.aether/bin/aether-forge"
        else
            echo "ERROR: aether-forge not found."
            echo "Install: curl -fsSL https://raw.githubusercontent.com/pragmaticalabs/pragmatica/main/install.sh | sh"
            exit 1
        fi

        echo ""
        echo "Starting Aether Forge..."
        echo "  Forge API:  http://localhost:8888"
        echo "  App HTTP:   http://localhost:8070"
        echo "  Management: http://localhost:5150"
        echo ""
        echo "Test: curl http://localhost:8070/api/hello/World"
        echo ""

        # Forge resolves the blueprint (and its slices) by artifact coordinates from the local
        # Maven repository the build above installed to. The coordinates are
        # groupId:artifactId:version:blueprint — NOT a file path.
        exec $FORGE_CMD --config "$SCRIPT_DIR/forge.toml" --blueprint "{{groupId}}:{{artifactId}}:1.0.0-SNAPSHOT:blueprint"
        """;

    private static final String START_POSTGRES_SH_TEMPLATE = """
        #!/bin/bash
        # Start PostgreSQL for local development.
        #
        # #952: this script's readiness loop used to have no failure branch. It counted to 30 and fell
        # through, so it reported success for a container that had already died, and the real failure
        # surfaced later attributed to something healthy. It can now fail: it checks the container is
        # RUNNING rather than that a counter elapsed, bounds itself in time, names the database, and exits
        # non-zero. The data path is derived from the image for the same reason - a path that does not match
        # the image starts a container that looks healthy and keeps nothing.
        set -e

        CONTAINER_NAME="{{artifactId}}-postgres"
        VOLUME_NAME="{{artifactId}}-pgdata"
        PG_PORT="${PG_PORT:-5432}"
        PG_PASSWORD="${PG_PASSWORD:-postgres}"
        PG_IMAGE="postgres:17"
        PG_DB="forge"
        PG_READY_TIMEOUT="${PG_READY_TIMEOUT:-60}"

        # Auto-detect container runtime
        if command -v docker >/dev/null 2>&1; then
            RUNTIME="docker"
        elif command -v podman >/dev/null 2>&1; then
            RUNTIME="podman"
        else
            echo "ERROR: Neither docker nor podman found."
            exit 1
        fi

        # Postgres 18 moved PGDATA to /var/lib/postgresql/<major>/docker and declares /var/lib/postgresql as
        # its volume; earlier images use /var/lib/postgresql/data for both. Reading the path from the image
        # is what stops a future image bump from silently reintroducing the mismatch.
        resolve_data_mount() {
            local pgdata volumes candidate

            pgdata=$($RUNTIME image inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$PG_IMAGE" 2>/dev/null | sed -n 's/^PGDATA=//p' | head -1)
            volumes=$($RUNTIME image inspect --format '{{range $path, $_ := .Config.Volumes}}{{println $path}}{{end}}' "$PG_IMAGE" 2>/dev/null)

            if [ -n "$pgdata" ]; then
                while IFS= read -r candidate; do
                    [ -n "$candidate" ] || continue
                    case "$pgdata" in
                        "$candidate"|"$candidate"/*) echo "$candidate"; return 0 ;;
                    esac
                done <<< "$volumes"

                echo "$pgdata"
                return 0
            fi

            echo "$volumes" | head -1
        }

        # Three ways this can end and only one of them is success. The elapsed time and probe COUNT are
        # reported either way: "ready" with no number attached is what the old loop printed for a container
        # that had been dead for ten seconds.
        wait_until_ready() {
            local started=$SECONDS attempts=0 elapsed state exit_code

            while true; do
                state=$($RUNTIME inspect --format '{{.State.Running}}' "$CONTAINER_NAME" 2>/dev/null || echo "absent")

                if [ "$state" != "true" ]; then
                    exit_code=$($RUNTIME inspect --format '{{.State.ExitCode}}' "$CONTAINER_NAME" 2>/dev/null || echo "unknown")
                    elapsed=$((SECONDS - started))
                    echo ""
                    echo "ERROR: PostgreSQL database '$PG_DB' is NOT available."
                    echo "       Container '$CONTAINER_NAME' ($PG_IMAGE) is not running: state=$state, exit code $exit_code,"
                    echo "       after ${elapsed}s and $attempts readiness probe(s)."
                    echo "       Nothing that needs $PG_DB on port $PG_PORT will work."
                    echo "       Last lines from the container:"
                    $RUNTIME logs --tail 20 "$CONTAINER_NAME" 2>&1 | sed 's/^/         /' || true
                    exit 1
                fi

                attempts=$((attempts + 1))

                if $RUNTIME exec "$CONTAINER_NAME" pg_isready -U postgres -d "$PG_DB" >/dev/null 2>&1; then
                    elapsed=$((SECONDS - started))
                    echo "PostgreSQL ready after ${elapsed}s and $attempts probe(s)."
                    return 0
                fi

                elapsed=$((SECONDS - started))

                if [ "$elapsed" -ge "$PG_READY_TIMEOUT" ]; then
                    echo ""
                    echo "ERROR: PostgreSQL database '$PG_DB' did not become ready within ${PG_READY_TIMEOUT}s."
                    echo "       Container '$CONTAINER_NAME' ($PG_IMAGE) is running, but pg_isready failed on"
                    echo "       all $attempts probe(s)."
                    echo "       Nothing that needs $PG_DB on port $PG_PORT will work."
                    echo "       Last lines from the container:"
                    $RUNTIME logs --tail 20 "$CONTAINER_NAME" 2>&1 | sed 's/^/         /' || true
                    exit 1
                fi

                sleep 1
            done
        }

        if ! $RUNTIME image inspect "$PG_IMAGE" >/dev/null 2>&1; then
            echo "Pulling $PG_IMAGE..."
            $RUNTIME pull "$PG_IMAGE"
        fi

        PG_DATA_MOUNT="$(resolve_data_mount)"

        if [ -z "$PG_DATA_MOUNT" ]; then
            echo "ERROR: could not read the data directory from $PG_IMAGE."
            echo "       The image declares neither a VOLUME nor a PGDATA environment entry."
            echo "       Refusing to guess: a wrong path starts a container that looks healthy and keeps nothing."
            exit 1
        fi

        # Check if already running
        if $RUNTIME ps --format '{{.Names}}' 2>/dev/null | grep -q "^${CONTAINER_NAME}$"; then
            echo "PostgreSQL is already running (container: $CONTAINER_NAME)"
        # Check if stopped container exists
        elif $RUNTIME ps -a --format '{{.Names}}' 2>/dev/null | grep -q "^${CONTAINER_NAME}$"; then
            echo "Starting existing container..."
            $RUNTIME start "$CONTAINER_NAME"
        else
            echo "Creating PostgreSQL container (volume $VOLUME_NAME at $PG_DATA_MOUNT)..."
            $RUNTIME run -d \\
                --name "$CONTAINER_NAME" \\
                -v "$VOLUME_NAME:$PG_DATA_MOUNT" \\
                -e POSTGRES_PASSWORD="$PG_PASSWORD" \\
                -e POSTGRES_DB="$PG_DB" \\
                -p "$PG_PORT:5432" \\
                "$PG_IMAGE"
        fi

        # Wait unconditionally, on every branch. A container that is up is not a database that answers, and
        # skipping the check when one is already running is a second blind path to the same false "ready".
        echo "Waiting for PostgreSQL (timeout ${PG_READY_TIMEOUT}s)..."
        wait_until_ready

        # Always apply schema (idempotent - uses CREATE IF NOT EXISTS)
        SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
        if [ -f "$SCRIPT_DIR/schema/init.sql" ]; then
            echo "Applying schema/init.sql..."
            $RUNTIME exec -i "$CONTAINER_NAME" psql -U postgres -d "$PG_DB" < "$SCRIPT_DIR/schema/init.sql"
        fi

        echo ""
        echo "PostgreSQL running on port $PG_PORT - verified by pg_isready, not by a loop counter"
        echo "  Connection: postgresql://postgres:$PG_PASSWORD@localhost:$PG_PORT/$PG_DB"
        echo "  Data volume: $VOLUME_NAME mounted at $PG_DATA_MOUNT"
        """;

    private static final String STOP_POSTGRES_SH_TEMPLATE = """
        #!/bin/bash
        # Stop PostgreSQL development container
        set -e

        CONTAINER_NAME="{{artifactId}}-postgres"
        VOLUME_NAME="{{artifactId}}-pgdata"

        # Auto-detect container runtime
        if command -v docker >/dev/null 2>&1; then
            RUNTIME="docker"
        elif command -v podman >/dev/null 2>&1; then
            RUNTIME="podman"
        else
            echo "ERROR: Neither docker nor podman found."
            exit 1
        fi

        $RUNTIME stop "$CONTAINER_NAME" 2>/dev/null && echo "Stopped $CONTAINER_NAME" || echo "Container not running"
        $RUNTIME rm "$CONTAINER_NAME" 2>/dev/null && echo "Removed $CONTAINER_NAME" || true

        if [ "$1" = "--purge" ]; then
            $RUNTIME volume rm "$VOLUME_NAME" 2>/dev/null && echo "Removed volume $VOLUME_NAME" || true
        fi
        """;

    private static final String SCHEMA_INIT_SQL_TEMPLATE = """
        -- Database schema for {{sliceName}}
        -- Run: ./start-postgres.sh
        """;

    private static final String README_MD_TEMPLATE = """
        # {{sliceName}}

        An Aether slice project.

        ## Prerequisites

        - Java 25+
        - Maven 3.9+
        - Aether tools: `curl -fsSL https://raw.githubusercontent.com/pragmaticalabs/pragmatica/main/install.sh | sh`

        ## Quick Start

            # Build and start local cluster
            ./run-forge.sh

            # Test the API
            curl http://localhost:8070/api/hello/World

            # Forge API (load and chaos control)
            curl http://localhost:8888/api/forge/status

        ## Development

            mvn clean install    # Build
            mvn test             # Run tests
            jbct check           # Format and lint

        ## Deploy

            ./deploy-forge.sh    # Local development
            ./deploy-test.sh     # Test environment
            ./deploy-prod.sh     # Production
        """;

    private static final String ROUTES_TOML_TEMPLATE = """
        prefix = "/api"

        [routes]
        greet = "GET /hello/{name}"

        [errors]
        default = 500
        HTTP_422 = ["*Invalid*"]
        """;

    public Path projectDir() {
        return projectDir;
    }

    public String groupId() {
        return groupId;
    }

    public String artifactId() {
        return artifactId;
    }

    public String basePackage() {
        return basePackage;
    }

    public String sliceName() {
        return sliceName;
    }
}
