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

    private void addPersistence() {
        PersistenceAdder.persistenceAdder(project)
                        .flatMap(PersistenceAdder::addPersistence)
                        .onFailure(cause -> fail(cause.message()));
    }

    private String read(String name) throws Exception {
        return Files.readString(project.resolve(name));
    }
}
