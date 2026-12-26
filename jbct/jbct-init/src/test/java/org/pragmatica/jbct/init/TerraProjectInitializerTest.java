package org.pragmatica.jbct.init;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #2793: `jbct init --terra` and the `jbct add-*` commands on the project it creates. That such a project builds and passes its
/// own `terra --check` is shown by `generated-project-gate`.
class TerraProjectInitializerTest {
    private static final String JBCT = "7.1.0-jbct";
    private static final String CORE = "7.2.0-core";
    private static final String AETHER = "7.3.0-aether";

    @TempDir
    Path tempDir;

    private Path project;
    private List<Path> created;

    @BeforeEach
    void createProject() {
        project = tempDir.resolve("my-shop");
        initializer().flatMap(TerraProjectInitializer::initialize)
                     .onFailure(cause -> fail(cause.message()))
                     .onSuccess(files -> created = files);
    }

    private Result<TerraProjectInitializer> initializer() {
        return TerraProjectInitializer.terraProjectInitializer(project, "org.example", "my-shop", "OrderDesk", JBCT, CORE, AETHER);
    }

    @Test
    void initialize_writesTheApplicationFiles_andNoAetherFiles() throws Exception {
        assertThat(project.resolve("src/main/java/org/example/myshop/orderdesk/OrderDesk.java")).exists();
        assertThat(project.resolve("src/test/java/org/example/myshop/orderdesk/OrderDeskTest.java")).exists();
        assertThat(read("src/main/resources/org/example/myshop/orderdesk/routes.toml")).contains("default = \"public\"");
        assertThat(read("src/main/terra/terra.toml")).contains("port = 8080", "security_mode = \"none\"");

        for (var aetherOnly : new String[]{"aether.toml", "forge.toml", "run-forge.sh", "src/main/resources/slices"}) {
            assertThat(project.resolve(aetherOnly)).doesNotExist();
        }
    }

    @Test
    void initialize_leavesNoPlaceholderInAnyFile() throws Exception {
        assertThat(created).hasSize(9);

        for (var file : created) {
            assertThat(Files.readString(file)).as("%s", file).doesNotContain("{{");
        }
    }

    /// The slice processor names a slice's artifact `<project artifact>-<slice name in kebab case>`; `terra --check` refuses another.
    @Test
    void blueprint_namesTheProjectAndItsSlice_withTheVersionOfThePom() throws Exception {
        assertThat(read("src/main/terra/blueprint.toml")).contains("id = \"org.example:my-shop:1.0.0-SNAPSHOT\"",
                                                                   "artifact = \"org.example:my-shop-order-desk:1.0.0-SNAPSHOT\"");
        assertThat(read("pom.xml")).contains("<version>1.0.0-SNAPSHOT</version>");
    }

    @Test
    void pom_platformVersionsAreTheGivenOnes_andPinnedByProperty() throws Exception {
        var pom = GeneratedPomVersionsTest.parse(project.resolve("pom.xml"));

        assertThat(GeneratedPomVersionsTest.properties(pom)).containsEntry("pragmatica-lite.version", CORE)
                                                            .containsEntry("aether.version", AETHER)
                                                            .containsEntry("jbct.version", JBCT);
        assertThat(GeneratedPomVersionsTest.platformCoordinatesWithLiteralVersion(pom)).isEmpty();
    }

    @Test
    void initialize_keepsAnExistingFile() throws Exception {
        Files.writeString(project.resolve("src/main/terra/terra.toml"), "[http]\nport = 9\n");

        assertThat(initializer().flatMap(TerraProjectInitializer::initialize).isSuccess()).isTrue();
        assertThat(read("src/main/terra/terra.toml")).isEqualTo("[http]\nport = 9\n");
    }

    /// The version comes from the blueprint, so it stays right after the project's version was raised.
    @Test
    void addSlice_entersTheSliceInTheBlueprint_withItsCurrentVersion() throws Exception {
        var blueprint = project.resolve("src/main/terra/blueprint.toml");

        Files.writeString(blueprint, Files.readString(blueprint).replace("1.0.0-SNAPSHOT", "2.1.0"));

        SliceAdder.sliceAdder(project, "PriceList")
                  .flatMap(SliceAdder::addSlice)
                  .onFailure(cause -> fail(cause.message()))
                  .onSuccess(files -> assertThat(files).contains(blueprint));

        assertThat(Files.readString(blueprint)).contains("artifact = \"org.example:my-shop-order-desk:2.1.0\"",
                                                         "[[slices]]\nartifact = \"org.example:my-shop-price-list:2.1.0\"");
        assertThat(read("src/main/resources/org/example/myshop/pricelist/routes.toml")).contains("[security]\ndefault = \"public\"",
                                                                                                "prefix = \"/api/price-list\"");
        assertThat(project.resolve("src/main/resources/slices")).doesNotExist();
    }

    @Test
    void addSlice_blueprintWithoutId_isRefusedAndNothingIsWritten() throws Exception {
        Files.writeString(project.resolve("src/main/terra/blueprint.toml"), "[[slices]]\n");

        SliceAdder.sliceAdder(project, "PriceList")
                  .flatMap(SliceAdder::addSlice)
                  .onSuccess(_ -> fail("a slice that is not in the blueprint would never run"))
                  .onFailure(cause -> assertThat(cause.message()).contains("blueprint.toml"));

        assertThat(project.resolve("src/main/java/org/example/myshop/pricelist")).doesNotExist();
    }

    /// Files left over from a removed slice: the blueprint must not name a slice the command then fails to create.
    @Test
    void addSlice_leftoverTestOrRoutes_isRefusedAndTheBlueprintStays() throws Exception {
        var blueprint = read("src/main/terra/blueprint.toml");

        for (var leftover : List.of("src/test/java/org/example/myshop/pricelist/PriceListTest.java",
                                    "src/main/resources/org/example/myshop/pricelist/routes.toml")) {
            var file = project.resolve(leftover);

            Files.createDirectories(file.getParent());
            Files.writeString(file, "mine");
            assertRefused(SliceAdder.sliceAdder(project, "PriceList").flatMap(SliceAdder::addSlice), file.getFileName().toString());
            assertThat(read("src/main/terra/blueprint.toml")).isEqualTo(blueprint);
            assertThat(project.resolve("src/main/java/org/example/myshop/pricelist")).doesNotExist();
            assertThat(read(leftover)).isEqualTo("mine");
            Files.delete(file);
        }
    }

    /// The artifact is named after the slice alone, so the same name in another package is the same artifact.
    @Test
    void addSlice_alreadyInTheBlueprint_isRefusedAndNothingIsWritten() throws Exception {
        var blueprint = read("src/main/terra/blueprint.toml");

        assertRefused(SliceAdder.sliceAdder(project, "OrderDesk", ".other").flatMap(SliceAdder::addSlice), "my-shop-order-desk");
        assertThat(read("src/main/terra/blueprint.toml")).isEqualTo(blueprint);
        assertThat(project.resolve("src/main/java/org/example/myshop/other")).doesNotExist();
    }

    /// `src/main/terra` alone does not make a Terra project: the blueprint does.
    @Test
    void addEvent_directoryWithoutABlueprint_isNoTerraProject() throws Exception {
        Files.delete(project.resolve("src/main/terra/blueprint.toml"));
        Files.writeString(project.resolve("aether.toml"), "[app]\n");

        EventAdder.eventAdder(project, "order-created")
                  .flatMap(EventAdder::addEvent)
                  .onFailure(cause -> fail(cause.message()));

        assertThat(read("aether.toml")).contains("[messaging.order-created]");
        assertThat(project.resolve("src/main/terra/resources.toml")).doesNotExist();
    }

    /// The existing pom would be kept, and it builds no Terra application.
    @Test
    void initialize_pomWithoutTheTerraPlugin_isRefusedAndNothingIsWritten() throws Exception {
        project = Files.createDirectories(tempDir.resolve("other"));
        Files.writeString(project.resolve("pom.xml"), "<project/>");

        assertRefused(initializer().flatMap(TerraProjectInitializer::initialize), "terra-maven-plugin");
        assertThat(project.resolve("src")).doesNotExist();
        assertThat(read("pom.xml")).isEqualTo("<project/>");
    }

    @Test
    void addEvent_configuresTheTopicInTheApplicationsResources() throws Exception {
        EventAdder.eventAdder(project, "order-created")
                  .flatMap(EventAdder::addEvent)
                  .onFailure(cause -> fail(cause.message()));

        assertThat(read("src/main/terra/resources.toml")).isEqualTo("[messaging.order-created]\ntopic_name = \"order-created\"\n");
    }

    @Test
    void addPersistence_putsMigrationsAndSettingsWithTheApplication_andTheDriverInThePom() throws Exception {
        addPersistence();

        assertThat(project.resolve("src/main/terra/schema/V001__initial.sql")).exists();
        assertThat(read("src/main/terra/resources.toml")).contains("[database]", "async_url = ");
        assertThat(project.resolve("src/main/resources/schema")).doesNotExist();
        assertThat(project.resolve("src/main/resources/resources.toml")).doesNotExist();

        var pom = read("pom.xml");

        assertThat(pom).containsOnlyOnce("<artifactId>resource-db-async</artifactId>")
                       .containsOnlyOnce("<directory>src/main/resources</directory>")
                       .containsOnlyOnce("<directory>src/main/terra</directory>");
    }

    @Test
    void addPersistence_pomWithItsOwnResources_keepsThem() throws Exception {
        var pom = project.resolve("pom.xml");
        var own = "        <resources>\n            <resource>\n                <directory>own</directory>\n            </resource>\n        </resources>\n";

        Files.writeString(pom, Files.readString(pom).replace("    <build>\n", "    <build>\n" + own));
        addPersistence();

        assertThat(Files.readString(pom)).containsOnlyOnce("<resources>")
                                         .contains("<directory>own</directory>", "<directory>src/main/terra</directory>")
                                         .doesNotContain("<directory>src/main/resources</directory>");
    }

    /// The inserted elements used to start in column 0 or in the middle of a line.
    @Test
    void addPersistence_indentsWhatItInsertsIntoThePom() throws Exception {
        addPersistence();

        assertThat(read("pom.xml")).contains("\n        <dependency>\n            <groupId>org.pragmatica-lite.aether</groupId>\n            <artifactId>pg-codegen</artifactId>",
                                             "\n                        <path>\n                            <groupId>org.pragmatica-lite.aether</groupId>\n                            <artifactId>pg-codegen</artifactId>",
                                             "\n                    </annotationProcessorPaths>");
    }

    /// A `<resources>` of a plugin or a profile is not the project's own.
    @Test
    void addPersistence_resourcesOfAPluginAndAProfile_areLeftAlone() throws Exception {
        var foreign = "<configuration><resources><resource/></resources></configuration>";
        var profile = "    <profiles><profile><build><resources><resource/></resources></build></profile></profiles>\n";

        editPom("<plugins>\n", "<plugins>\n<plugin><artifactId>maven-resources-plugin</artifactId>" + foreign + "</plugin>\n");
        editPom("    <build>\n", profile + "    <build>\n");
        addPersistence();

        assertThat(read("pom.xml")).contains(foreign, profile)
                                   .containsPattern("</profiles>\\s*<build>\\s*<resources>[\\s\\S]*src/main/terra")
                                   .containsOnlyOnce("<directory>src/main/terra</directory>");
    }

    @Test
    void addPersistence_buildAndPluginsOnOneLine_getTheMigrationsToo() throws Exception {
        editPom("    <build>\n", "    <build><!-- mine -->");
        addPersistence();

        assertThat(read("pom.xml")).containsPattern("<build>\\s*<resources>[\\s\\S]*<directory>src/main/terra</directory>[\\s\\S]*</resources>\\s*<!-- mine -->");
    }

    /// A driver that is only managed, or only in a profile, is not packaged.
    @Test
    void addPersistence_driverOnlyManaged_isAdded() throws Exception {
        editPom("    <dependencies>\n",
                "    <dependencyManagement><dependencies><dependency><artifactId>resource-db-async</artifactId></dependency></dependencies></dependencyManagement>\n    <dependencies>\n");
        addPersistence();

        assertThat(read("pom.xml").split("<artifactId>resource-db-async</artifactId>", -1)).hasSize(3);
    }

    /// Nothing may be reported as added that has no place in the pom: the command says what to add by hand.
    @Test
    void addPersistence_noPlaceInThePom_isRefusedAndNothingIsWritten() throws Exception {
        var pom = read("pom.xml");

        for (var missing : List.of(List.of("build>", "<directory>src/main/terra</directory>"),
                                   List.of("dependencies>", "<artifactId>resource-db-async</artifactId>"),
                                   List.of("annotationProcessorPaths>", "<artifactId>pg-codegen</artifactId>"))) {
            var without = pom.replace("<" + missing.getFirst(), "<x-" + missing.getFirst())
                             .replace("</" + missing.getFirst(), "</x-" + missing.getFirst());

            Files.writeString(project.resolve("pom.xml"), without);
            assertRefused(PersistenceAdder.persistenceAdder(project).flatMap(PersistenceAdder::addPersistence), missing.getLast());
            assertThat(read("pom.xml")).isEqualTo(without);
            assertThat(project.resolve("src/main/terra/schema")).doesNotExist();
            assertThat(project.resolve("src/main/terra/resources.toml")).doesNotExist();
        }
    }

    private void editPom(String from, String to) throws Exception {
        var pom = read("pom.xml");

        assertThat(pom).containsOnlyOnce(from);
        Files.writeString(project.resolve("pom.xml"), pom.replace(from, to));
    }

    private static void assertRefused(Result<?> result, String named) {
        result.onSuccess(_ -> fail("expected a refusal that names " + named))
              .onFailure(cause -> assertThat(cause.message()).contains(named));
    }

    private void addPersistence() {
        PersistenceAdder.persistenceAdder(project)
                        .flatMap(PersistenceAdder::addPersistence)
                        .onFailure(cause -> fail(cause.message()));
    }

    private String read(String name) throws Exception {
        return Files.readString(project.resolve(name));
    }
}
