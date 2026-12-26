package org.pragmatica.jbct.init;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// Creates a Terra project (#2793): one slice with an HTTP route and a test, and the application files `terra:assemble` packages.
///
/// The slice and its test are the Aether scaffold's own templates ([SliceProjectInitializer]): the same slice sources run on
/// both runtimes, and a second copy would drift. Existing files are kept, as in the other scaffolds.
public record TerraProjectInitializer(Path projectDir,
                                      String groupId,
                                      String artifactId,
                                      String basePackage,
                                      String sliceName,
                                      String jbctVersion,
                                      String pragmaticaVersion,
                                      String aetherVersion) {
    static final String PROJECT_VERSION = "1.0.0-SNAPSHOT";
    private static final String TERRA_PLUGIN = "terra-maven-plugin";

    private static final Fn1<Cause, Path> NO_TERRA_POM = Causes.forOneValue("%s exists and does not name " + TERRA_PLUGIN
                                                                           + ", so it builds no Terra application. Create the project in another directory.");

    /// Create an initializer with explicit platform versions.
    public static Result<TerraProjectInitializer> terraProjectInitializer(Path projectDir,
                                                                          String groupId,
                                                                          String artifactId,
                                                                          String sliceName,
                                                                          String jbctVersion,
                                                                          String pragmaticaVersion,
                                                                          String aetherVersion) {
        return SliceProjectInitializer.validateCoordinates(groupId, artifactId).map(_ -> new TerraProjectInitializer(projectDir,
                                                                                                                     groupId,
                                                                                                                     artifactId,
                                                                                                                     SliceProjectInitializer.basePackage(groupId,
                                                                                                                                                         artifactId),
                                                                                                                     SliceProjectInitializer.effectiveSliceName(sliceName,
                                                                                                                                                                artifactId),
                                                                                                                     jbctVersion,
                                                                                                                     pragmaticaVersion,
                                                                                                                     aetherVersion));
    }

    /// Create the project files.
    ///
    /// @return List of created files
    public Result<List<Path>> initialize() {
        return buildsTerraOrIsNew(projectDir.resolve("pom.xml")).flatMap(_ -> createFiles());
    }

    /// An existing pom is kept, and one without the plugin packages no Terra application: the project would look like one and
    /// never start.
    private static Result<Path> buildsTerraOrIsNew(Path pom) {
        return Files.exists(pom)
               ? Result.lift(() -> Files.readString(pom))
                       .filter(NO_TERRA_POM.apply(pom),
                               content -> content.contains(TERRA_PLUGIN))
                       .map(_ -> pom)
               : Result.success(pom);
    }

    private Result<List<Path>> createFiles() {
        var slicePath = slicePackage().replace('.', '/') + "/";

        return Result.allOf(createFile("pom.xml", POM_TEMPLATE),
                            createFile("jbct.toml", SliceProjectInitializer.JBCT_TOML_TEMPLATE),
                            createFile(".gitignore", GITIGNORE_TEMPLATE),
                            createFile("README.md", README_TEMPLATE),
                            createFile("src/main/java/" + slicePath + sliceName + ".java",
                                       SliceProjectInitializer.SLICE_INTERFACE_TEMPLATE),
                            createFile("src/test/java/" + slicePath + sliceName + "Test.java",
                                       SliceProjectInitializer.SLICE_TEST_TEMPLATE),
                            createFile("src/main/resources/" + slicePath + "routes.toml", ROUTES_TEMPLATE),
                            createFile(TerraProject.DIRECTORY + "/blueprint.toml", BLUEPRINT_TEMPLATE),
                            createFile(TerraProject.DIRECTORY + "/terra.toml", TERRA_TOML_TEMPLATE));
    }

    private String slicePackage() {
        return basePackage + "." + sliceName.toLowerCase(Locale.ROOT);
    }

    private Result<Path> createFile(String name, String template) {
        var target = projectDir.resolve(name);

        return Files.exists(target)
               ? Result.success(target)
               : Result.lift(() -> Files.createDirectories(target.getParent()))
                       .flatMap(_ -> Result.lift(() -> Files.writeString(target,
                                                                         substituteVariables(template))))
                       .mapError(cause -> Causes.cause("Failed to create " + target + ": " + cause.message()));
    }

    private String substituteVariables(String template) {
        return template.replace("{{groupId}}", groupId)
                       .replace("{{artifactId}}", artifactId)
                       .replace("{{sliceName}}", sliceName)
                       .replace("{{slicePackage}}",
                                slicePackage())
                       .replace("{{basePackage}}", basePackage)
                       .replace("{{factoryMethodName}}",
                                Character.toLowerCase(sliceName.charAt(0)) + sliceName.substring(1))
                       .replace("{{sliceArtifact}}",
                                TerraProject.sliceArtifact(groupId, artifactId, sliceName, PROJECT_VERSION))
                       .replace("{{projectVersion}}", PROJECT_VERSION)
                       .replace("{{jbctVersion}}", jbctVersion)
                       .replace("{{pragmaticaVersion}}", pragmaticaVersion)
                       .replace("{{aetherVersion}}", aetherVersion);
    }

    private static final String POM_TEMPLATE = """
        <?xml version="1.0" encoding="UTF-8"?>
        <project xmlns="http://maven.apache.org/POM/4.0.0"
                 xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                 xsi:schemaLocation="http://maven.apache.org/POM/4.0.0
                                     http://maven.apache.org/xsd/maven-4.0.0.xsd">
            <modelVersion>4.0.0</modelVersion>

            <groupId>{{groupId}}</groupId>
            <artifactId>{{artifactId}}</artifactId>
            <!-- src/main/terra/blueprint.toml names this version too: change both together. -->
            <version>{{projectVersion}}</version>
            <packaging>jar</packaging>

            <name>{{artifactId}}</name>
            <description>Terra application</description>

            <properties>
                <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                <maven.compiler.release>25</maven.compiler.release>
                <pragmatica-lite.version>{{pragmaticaVersion}}</pragmatica-lite.version>
                <aether.version>{{aetherVersion}}</aether.version>
                <jbct.version>{{jbctVersion}}</jbct.version>
            </properties>

            <dependencies>
                <!-- The Terra runtime: HTTP server, configuration, startup -->
                <dependency>
                    <groupId>org.pragmatica-lite</groupId>
                    <artifactId>terra-launcher</artifactId>
                    <version>${pragmatica-lite.version}</version>
                </dependency>
                <dependency>
                    <groupId>org.pragmatica-lite.aether</groupId>
                    <artifactId>slice-annotations</artifactId>
                    <version>${aether.version}</version>
                </dependency>

                <!-- JBCT-ASYNC-01 check: listed here and in the processor path below (the dependency orders the reactor;
                     a processor path makes javac ignore provided dependencies) -->
                <dependency>
                    <groupId>org.pragmatica-lite</groupId>
                    <artifactId>jbct-async-check</artifactId>
                    <version>${jbct.version}</version>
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
            </dependencies>

            <build>
                <plugins>
                    <!-- Turns each slice and its routes.toml into a Terra component -->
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
                                <arg>-Aslice.target=terra</arg>
                                <arg>-Aslice.groupId=${project.groupId}</arg>
                                <arg>-Aslice.artifactId=${project.artifactId}</arg>
                                <arg>-Aslice.version=${project.version}</arg>
                            </compilerArgs>
                        </configuration>
                    </plugin>
                    <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-surefire-plugin</artifactId>
                        <version>3.5.2</version>
                    </plugin>
                    <!-- mvn verify: format check and lint -->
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
                        </executions>
                    </plugin>
                    <!-- mvn package: builds and checks target/{{artifactId}}-terra -->
                    <plugin>
                        <groupId>org.pragmatica-lite</groupId>
                        <artifactId>terra-maven-plugin</artifactId>
                        <version>${pragmatica-lite.version}</version>
                        <executions>
                            <execution>
                                <goals>
                                    <goal>assemble</goal>
                                </goals>
                            </execution>
                        </executions>
                    </plugin>
                </plugins>
            </build>
        </project>
        """;

    private static final String GITIGNORE_TEMPLATE = """
        target/
        *.class
        *.jar
        *.log
        .idea/
        *.iml
        .DS_Store
        """;

    private static final String ROUTES_TEMPLATE = """
        prefix = "/api"

        # public: anyone may call; authenticated: the caller must be known (see security_mode in src/main/terra/terra.toml)
        [security]
        default = "public"

        [routes]
        greet = "GET /hello/{name}"

        [errors]
        default = 500
        HTTP_422 = ["*Invalid*"]
        """;

    private static final String BLUEPRINT_TEMPLATE = """
        # The slices this application runs. A slice's artifact is the project's artifact, a dash and the slice name.
        # The version is the project's version in pom.xml.
        id = "{{groupId}}:{{artifactId}}:{{projectVersion}}"

        [[slices]]
        artifact = "{{sliceArtifact}}"
        """;

    private static final String TERRA_TOML_TEMPLATE = """
        [http]
        port = 8080
        # Who may call: "api-key", "jwt", or "none" for no authentication
        security_mode = "none"
        """;

    private static final String README_TEMPLATE = """
        # {{artifactId}}

        A Terra application with one slice, `{{sliceName}}`.

        ## Prerequisites

        - Java 25+
        - Maven 3.9+
        - Pragmatica {{pragmaticaVersion}} installed from source: Terra is not on Maven Central yet

        ## Build and run

            mvn clean package
            sh target/{{artifactId}}-terra/bin/terra

            # in another terminal
            curl http://localhost:8080/api/hello/World

        Always build with `clean`: a change of `routes.toml` or a migration alone does not make Maven compile again, and the
        build then stops.

        ## Development

            mvn clean verify                                   # Build, test, format check and lint
            sh target/{{artifactId}}-terra/bin/terra --check   # Check slices, settings and migrations without starting
            jbct add-slice Orders                              # Add a slice
            jbct add-persistence                               # Add PostgreSQL

        ## Files

        - `src/main/resources/.../routes.toml`: the HTTP routes of a slice
        - `src/main/terra/blueprint.toml`: the slices this application runs
        - `src/main/terra/terra.toml`: the settings of the server
        """;
}
