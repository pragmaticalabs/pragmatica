package org.pragmatica.jbct.init;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;


/// Adds PostgreSQL persistence support to an existing Aether slice project.
/// Creates schema directory, migration template, persistence interface (I/O code, so in an `io` package: the slice's own when
/// the project has one slice, the lowest common ancestor's when it has several, the base package's when it has none),
/// and updates POM with the pg-codegen annotation-processor path and the pg-codegen `provided` dependency.
public final class PersistenceAdder {
    /// The two places `pg-codegen` goes are different elements and are checked separately (#1998): the annotation-processor `<path>`
    /// runs the generator, the `<dependency>` puts the annotations the generated code imports (`@Query`) on the compile classpath.
    private static final Pattern PG_CODEGEN_PATH_PRESENT = Pattern.compile("<path>\\s*<groupId>[^<]*</groupId>\\s*<artifactId>pg-codegen</artifactId>");

    private static final Pattern PG_CODEGEN_DEPENDENCY_PRESENT = Pattern.compile("<dependency>\\s*<groupId>[^<]*</groupId>\\s*<artifactId>pg-codegen</artifactId>");

    private static final Pattern DATABASE_DEPENDENCY_PRESENT = Pattern.compile("<artifactId>resource-db-async</artifactId>");

    private static final Pattern TERRA_SCHEMA_RESOURCE_PRESENT = Pattern.compile("<directory>" + TerraProject.DIRECTORY
                                                                                + "</directory>");

    private static final Fn2<Cause, String, String> NO_PLACE = Causes.forTwoValues("it has no place for an entry the project needs. Add this to %s and run the command again:\n%s");

    private static final Pattern DATABASE_SECTION_PRESENT = Pattern.compile("(?m)^\\s*\\[database(\\]|\\.)");

    private final Path projectDir;
    private final String basePackage;
    private final String groupId;
    private final String artifactId;
    private final String persistencePackage;
    private final Option<TerraProject> terra;

    private PersistenceAdder(Path projectDir,
                             String basePackage,
                             String groupId,
                             String artifactId,
                             String persistencePackage) {
        this.projectDir = projectDir;
        this.basePackage = basePackage;
        this.groupId = groupId;
        this.artifactId = artifactId;
        this.persistencePackage = persistencePackage;
        this.terra = TerraProject.terraProject(projectDir);
    }

    /// Create a PersistenceAdder by reading the existing project configuration.
    public static Result<PersistenceAdder> persistenceAdder(Path projectDir) {
        return persistenceAdder(projectDir, null);
    }

    /// Create a PersistenceAdder with an optional package override.
    public static Result<PersistenceAdder> persistenceAdder(Path projectDir, String packageOverride) {
        return ProjectConfig.projectConfig(projectDir).flatMap(config -> buildPersistenceAdder(projectDir,
                                                                                               packageOverride,
                                                                                               config));
    }

    /// The migrations directory: `src/main/resources/schema`, or `schema` of a Terra project's application files (#2793).
    public Path schemaDirectory() {
        return terra.map(TerraProject::schema)
                    .or(() -> projectDir.resolve("src/main/resources/schema"));
    }

    /// The file with the database settings, beside the migrations' parent directory in both project kinds.
    public Path resourcesFile() {
        return terra.map(TerraProject::resources)
                    .or(() -> projectDir.resolve("src/main/resources/resources.toml"));
    }

    public boolean isTerra() {
        return terra.isPresent();
    }

    /// Add persistence support to the project.
    public Result<List<Path>> addPersistence() {
        return updatePom().flatMap(_ -> createDirectories())
                        .flatMap(_ -> createFiles())
                        .flatMap(this::ensureDatabaseConfig);
    }

    public String persistencePackage() {
        return persistencePackage;
    }

    /// Render a `[database]`-style config stub for the given section name, reusing the
    /// local-development template. The section header and its nested `pool_config` table
    /// are adapted to the requested section so non-default datasources (e.g.
    /// `database.orders`) get a correctly-scoped stub. Exposed for add-only config
    /// fixers (e.g. `fix-slice`).
    public static String databaseConfigStub(String section) {
        return DATABASE_CONFIG_TEMPLATE.replace("[database.pool_config]", "[" + section + ".pool_config]").replace("[database]",
                                                                                                                   "[" + section
                                                                                                                  + "]");
    }

    private static Result<PersistenceAdder> buildPersistenceAdder(Path projectDir,
                                                                  String packageOverride,
                                                                  ProjectConfig config) {
        return resolvePersistencePackage(projectDir, config, packageOverride).map(persistencePackage -> new PersistenceAdder(projectDir,
                                                                                                                             config.basePackage(),
                                                                                                                             config.groupId(),
                                                                                                                             config.artifactId(),
                                                                                                                             persistencePackage));
    }

    /// The override when given, else the `io` package of the project's slices (see [SlicePackages#ioPackage]).
    private static Result<String> resolvePersistencePackage(Path projectDir,
                                                            ProjectConfig config,
                                                            String packageOverride) {
        return Option.option(packageOverride)
                     .filter(Verify.Is::notBlank)
                     .fold(() -> ioPackageOfSlices(projectDir, config),
                           spec -> Result.success(config.resolvePackage(spec)));
    }

    private static Result<String> ioPackageOfSlices(Path projectDir, ProjectConfig config) {
        return SlicePackages.slicePackages(projectDir).map(slices -> SlicePackages.ioPackage(config.basePackage(),
                                                                                             slices));
    }

    private Result<Unit> createDirectories() {
        try {
            var packagePath = persistencePackage.replace(".", "/");
            var srcMainJava = projectDir.resolve("src/main/java");
            var schemaDir = schemaDirectory();

            Files.createDirectories(srcMainJava.resolve(packagePath));
            Files.createDirectories(schemaDir);

            return Result.success(Unit.unit());
        } catch (Exception e) {
            return Causes.cause("Failed to create directories: " + e.getMessage()).result();
        }
    }

    private Result<List<Path>> createFiles() {
        var packagePath = persistencePackage.replace(".", "/");
        var srcMainJava = projectDir.resolve("src/main/java");
        var schemaDir = schemaDirectory();
        var interfacePath = srcMainJava.resolve(packagePath).resolve("SamplePersistence.java");
        var migrationPath = schemaDir.resolve("V001__initial.sql");

        return Result.allOf(ProjectFiles.writeNewFile(interfacePath, substituteVariables(PERSISTENCE_INTERFACE_TEMPLATE)),
                            ProjectFiles.writeNewFile(migrationPath, MIGRATION_TEMPLATE));
    }

    /// All insertions are found before the pom is written, so a refusal leaves the project as it was.
    private Result<Unit> updatePom() {
        var pomPath = projectDir.resolve("pom.xml");

        return Result.lift(() -> Files.readString(pomPath))
                     .flatMap(content -> updatedPom(new PomEdit(content)).flatMap(pom -> writeWhenChanged(pomPath,
                                                                                                          content,
                                                                                                          pom.text())))
                     .mapError(cause -> Causes.cause("Failed to update pom.xml: " + cause.message()));
    }

    private static Result<Unit> writeWhenChanged(Path pomPath, String content, String updated) {
        return updated.equals(content)
               ? Result.unitResult()
               : Result.lift(() -> Files.writeString(pomPath, updated)).mapToUnit();
    }

    private Result<PomEdit> updatedPom(PomEdit pom) {
        return addAnnotationProcessor(pom).flatMap(this::addPgCodegenDependency)
                                     .flatMap(updated -> isTerra()
                                                         ? addDatabaseDependency(updated).flatMap(this::addTerraSchemaResource)
                                                         : Result.success(updated));
    }

    /// An Aether pom without a place for an entry stays as it is: the entry may come from its parent pom. A Terra project packages
    /// what its own pom names, so there the entry has to be added by hand (#2793).
    private Result<PomEdit> placed(PomEdit pom, Option<PomEdit> edited, String element, String lines) {
        return isTerra()
               ? edited.toResult(NO_PLACE.apply(element, lines))
               : Result.success(edited.or(pom));
    }

    /// Ensure src/main/resources/resources.toml declares a [database] section.
    /// Creates the file when absent, appends the section when present without one,
    /// and is a no-op when a [database] table already exists (idempotent).
    private Result<List<Path>> ensureDatabaseConfig(List<Path> createdFiles) {
        var resourcesToml = resourcesFile();
        var databaseConfig = isTerra()
                             ? TERRA_DATABASE_CONFIG_TEMPLATE
                             : DATABASE_CONFIG_TEMPLATE;

        try {
            if (!Files.exists(resourcesToml)) {
                Files.writeString(resourcesToml, databaseConfig);

                return Result.success(append(createdFiles, resourcesToml));
            }

            var content = Files.readString(resourcesToml);

            if (DATABASE_SECTION_PRESENT.matcher(content).find()) {
                return Result.success(createdFiles);
            }

            Files.writeString(resourcesToml, content + sectionSeparator(content) + databaseConfig);

            return Result.success(append(createdFiles, resourcesToml));
        } catch (Exception e) {
            return Causes.cause("Failed to update resources.toml: " + e.getMessage()).result();
        }
    }

    private static List<Path> append(List<Path> files, Path added) {
        var result = new ArrayList<>(files);

        result.add(added);

        return result;
    }

    private static String sectionSeparator(String content) {
        return content.endsWith("\n")
               ? "\n"
               : "\n\n";
    }

    private Result<PomEdit> addAnnotationProcessor(PomEdit pom) {
        return PG_CODEGEN_PATH_PRESENT.matcher(pom.text()).find()
               ? Result.success(pom)
               : placed(pom,
                        pom.withProcessorPath(PG_CODEGEN_PATH_FRAGMENT),
                        "<annotationProcessorPaths> of the maven-compiler-plugin",
                        PG_CODEGEN_PATH_FRAGMENT);
    }

    /// Adds `pg-codegen` as a `provided` dependency. The generated persistence interface imports `@Query` from it, so without the
    /// dependency the project does not compile (#1998). It used to be skipped whenever `resource-api` was present, which a slice
    /// project always has.
    private Result<PomEdit> addPgCodegenDependency(PomEdit pom) {
        return addDependency(pom, PG_CODEGEN_DEPENDENCY_PRESENT, PG_CODEGEN_DEPENDENCY_FRAGMENT);
    }

    /// Terra has no node that brings the database driver: the application packages it.
    private Result<PomEdit> addDatabaseDependency(PomEdit pom) {
        return addDependency(pom, DATABASE_DEPENDENCY_PRESENT, DATABASE_DEPENDENCY_FRAGMENT);
    }

    private Result<PomEdit> addDependency(PomEdit pom, Pattern present, String lines) {
        return pom.holds(present)
               ? Result.success(pom)
               : placed(pom, pom.withDependency(lines), "the project's <dependencies>", lines);
    }

    /// Puts the migrations on the class path of the compiler, where pg-codegen checks the queries against them.
    private Result<PomEdit> addTerraSchemaResource(PomEdit pom) {
        return pom.holds(TERRA_SCHEMA_RESOURCE_PRESENT)
               ? Result.success(pom)
               : placed(pom,
                        pom.withResource(DEFAULT_RESOURCE, TERRA_SCHEMA_RESOURCE),
                        "the <resources> of the project's <build>",
                        TERRA_SCHEMA_RESOURCE);
    }

    private String substituteVariables(String template) {
        return template.replace("{{persistencePackage}}", persistencePackage);
    }

    // POM fragments
    private static final String PG_CODEGEN_PATH_FRAGMENT = """
                                <path>
                                    <groupId>org.pragmatica-lite.aether</groupId>
                                    <artifactId>pg-codegen</artifactId>
                                    <version>${aether.version}</version>
                                </path>
        """;

    private static final String PG_CODEGEN_DEPENDENCY_FRAGMENT = """
                <!-- PostgreSQL persistence: the query annotations, needed at compile time only -->
                <dependency>
                    <groupId>org.pragmatica-lite.aether</groupId>
                    <artifactId>pg-codegen</artifactId>
                    <version>${aether.version}</version>
                    <scope>provided</scope>
                </dependency>

        """;

    private static final String DATABASE_DEPENDENCY_FRAGMENT = """
                <!-- PostgreSQL driver, pool and migrations -->
                <dependency>
                    <groupId>org.pragmatica-lite.aether</groupId>
                    <artifactId>resource-db-async</artifactId>
                    <version>${aether.version}</version>
                </dependency>

        """;

    private static final String DEFAULT_RESOURCE = """
                    <resource>
                        <directory>src/main/resources</directory>
                    </resource>
        """;

    private static final String TERRA_SCHEMA_RESOURCE = """
                    <!-- The queries are checked against the migrations at compile time -->
                    <resource>
                        <directory>src/main/terra</directory>
                        <includes>
                            <include>schema/**</include>
                        </includes>
                    </resource>
        """;

    // File templates
    // The examples live in the doc comment, not in the body: the formatter flushes body line comments to column 0 and drops their blank
    // lines, so a body of commented examples is rewritten by `format-check` (#1998). Two blank lines follow the imports for the same reason.
    private static final String PERSISTENCE_INTERFACE_TEMPLATE = """
        package {{persistencePackage}};

        import org.pragmatica.aether.pg.codegen.annotation.Query;
        import org.pragmatica.aether.resource.db.PgSql;
        import org.pragmatica.lang.Option;
        import org.pragmatica.lang.Promise;


        /// Sample persistence interface.
        ///
        /// Annotate a method with `@Query` for explicit SQL, or use method-name conventions. Examples (uncomment and adapt):
        ///
        /// ```
        /// @Query("SELECT id, name, email FROM users WHERE id = :id")
        /// Promise<Option<UserRow>> findById(long id);
        ///
        /// Promise<Option<UserRow>> findByEmail(String email);
        ///
        /// Promise<UserRow> insert(CreateUserRequest request);
        /// ```
        ///
        /// This file is I/O code: it lives in an `io` package. Reach it from a step nested in your use case.
        /// Inject into your slice factory:
        ///
        /// ```
        /// static MySlice mySlice(@PgSql SamplePersistence persistence) { ... }
        /// ```
        @PgSql
        public interface SamplePersistence {}
        """;

    private static final String MIGRATION_TEMPLATE = """
        -- Initial database schema
        -- Add your CREATE TABLE statements here.
        -- The annotation processor validates queries against this schema at compile time.
        --
        -- Example:
        -- CREATE TABLE IF NOT EXISTS users (
        --     id        BIGSERIAL PRIMARY KEY,
        --     name      TEXT      NOT NULL,
        --     email     TEXT      NOT NULL UNIQUE,
        --     created   TIMESTAMPTZ NOT NULL DEFAULT now()
        -- );
        """;

    private static final String TERRA_DATABASE_CONFIG_TEMPLATE = """
        # The database for @PgSql persistence: values for local development. An environment variable overrides each of them,
        # for example TERRA_DATABASE__PASSWORD.
        [database]
        type = "POSTGRESQL"
        async_url = "postgresql://localhost:5432/appdb"
        username = "postgres"
        password = "postgres"
        """;

    private static final String DATABASE_CONFIG_TEMPLATE = """
        # Database configuration for @PgSql persistence.
        # These are placeholder values for local development. At deploy time they are
        # overridden from the node's aether.toml / environment.
        [database]
        type = "POSTGRESQL"
        name = "primary"
        host = "localhost"
        port = 5432
        database = "appdb"
        username = "postgres"
        password = "postgres"
        async_url = "postgresql://localhost:5432/appdb"

        [database.pool_config]
        min_connections = 4
        max_connections = 20
        idle_timeout = "10m"
        connection_timeout = "5s"
        max_lifetime = "30m"
        leak_detection_timeout = "0s"
        io_threads = 0
        """;
}
