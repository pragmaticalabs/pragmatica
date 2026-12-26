package org.pragmatica.jbct.init;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class PersistenceAdderTest {
    @TempDir
    Path tempDir;

    private static final String MOCK_POM = """
        <?xml version="1.0" encoding="UTF-8"?>
        <project>
            <groupId>com.example</groupId>
            <artifactId>my-slice</artifactId>
            <version>1.0.0-SNAPSHOT</version>
        </project>
        """;

    @Test
    void addPersistence_noResourcesToml_createsDatabaseConfig() throws Exception {
        var projectDir = setupProject();
        var resourcesToml = projectDir.resolve("src/main/resources/resources.toml");

        var result = PersistenceAdder.persistenceAdder(projectDir)
                                     .flatMap(PersistenceAdder::addPersistence);

        assertThat(result.isSuccess())
                  .as("addPersistence should succeed")
                  .isTrue();
        assertThat(resourcesToml)
                  .exists();
        var content = Files.readString(resourcesToml);
        assertThat(content)
                  .contains("[database]")
                  .contains("type = \"POSTGRESQL\"")
                  .contains("[database.pool_config]")
                  .contains("async_url = \"postgresql://localhost:5432/appdb\"");
        result.onSuccess(files -> assertThat(files).contains(resourcesToml));
    }

    @Test
    void addPersistence_existingResourcesTomlWithoutDatabase_appendsSection() throws Exception {
        var projectDir = setupProject();
        var resourcesToml = projectDir.resolve("src/main/resources/resources.toml");
        Files.createDirectories(resourcesToml.getParent());
        Files.writeString(resourcesToml, "[http]\nport = 8070\n");

        var result = PersistenceAdder.persistenceAdder(projectDir)
                                     .flatMap(PersistenceAdder::addPersistence);

        assertThat(result.isSuccess())
                  .isTrue();
        var content = Files.readString(resourcesToml);
        assertThat(content)
                  .contains("[http]")
                  .contains("port = 8070")
                  .contains("[database]")
                  .contains("[database.pool_config]");
        result.onSuccess(files -> assertThat(files).contains(resourcesToml));
    }

    @Test
    void addPersistence_existingDatabaseSection_isIdempotent() throws Exception {
        var projectDir = setupProject();
        var resourcesToml = projectDir.resolve("src/main/resources/resources.toml");
        Files.createDirectories(resourcesToml.getParent());
        var original = "[database]\ntype = \"POSTGRESQL\"\nname = \"custom\"\ndatabase = \"customdb\"\n";
        Files.writeString(resourcesToml, original);

        var result = PersistenceAdder.persistenceAdder(projectDir)
                                     .flatMap(PersistenceAdder::addPersistence);

        assertThat(result.isSuccess())
                  .isTrue();
        assertThat(Files.readString(resourcesToml))
                  .as("existing [database] section must be left untouched")
                  .isEqualTo(original);
        result.onSuccess(files -> assertThat(files).doesNotContain(resourcesToml));
    }

    /// #1998: a slice project always has `resource-api`, and the dependency used to be skipped whenever it was present, so the
    /// generated `SamplePersistence` (which imports `@Query` from pg-codegen) did not compile.
    @Test
    void addPersistence_sliceProject_addsPgCodegenAsProvidedDependencyAndAsProcessorPath() throws Exception {
        var projectDir = tempDir.resolve("slice");

        SliceProjectInitializer.sliceProjectInitializer(projectDir, "com.example", "slice", "Hello", "1.0.0", "1.0.0", "1.0.0")
                               .flatMap(SliceProjectInitializer::initialize)
                               .onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));

        var withResourceApi = Files.readString(projectDir.resolve("pom.xml"));

        assertThat(withResourceApi).as("control: a slice pom carries resource-api, the case that hid the defect")
                                   .contains("<artifactId>resource-api</artifactId>")
                                   .doesNotContain("pg-codegen");

        PersistenceAdder.persistenceAdder(projectDir).flatMap(PersistenceAdder::addPersistence);

        var pom = Files.readString(projectDir.resolve("pom.xml"));

        assertThat(pom).containsPattern("<dependency>\\s*<groupId>org.pragmatica-lite.aether</groupId>\\s*<artifactId>pg-codegen</artifactId>\\s*<version>\\$\\{aether.version}</version>\\s*<scope>provided</scope>");
        assertThat(pom).containsPattern("<path>\\s*<groupId>org.pragmatica-lite.aether</groupId>\\s*<artifactId>pg-codegen</artifactId>");
    }

    @Test
    void persistenceAdder_package_noSlice_defaultsToIoUnderBasePackage_unlessOverridden() throws Exception {
        var projectDir = setupProject();

        assertThat(PersistenceAdder.persistenceAdder(projectDir).map(PersistenceAdder::persistencePackage).unwrap())
                  .isEqualTo("com.example.myslice.io");
        assertThat(PersistenceAdder.persistenceAdder(projectDir, "  ").map(PersistenceAdder::persistencePackage).unwrap())
                  .isEqualTo("com.example.myslice.io");
        assertThat(PersistenceAdder.persistenceAdder(projectDir, ".db").map(PersistenceAdder::persistencePackage).unwrap())
                  .isEqualTo("com.example.myslice.db");
    }

    /// #2530: the I/O code of one slice sits in that slice's own `io` package, never in a layer package.
    @Test
    void persistenceAdder_package_oneSlice_isTheIoPackageOfThatSlice() throws Exception {
        var projectDir = setupProject();

        writeSlice(projectDir, "com.example.myslice.orders", "Orders");

        assertThat(PersistenceAdder.persistenceAdder(projectDir).map(PersistenceAdder::persistencePackage).unwrap())
                  .isEqualTo("com.example.myslice.orders.io");
    }

    /// #2530: several slices share one `io` package at their lowest common ancestor.
    @Test
    void persistenceAdder_package_severalSlices_isTheIoPackageAtTheLowestCommonAncestor() throws Exception {
        var projectDir = setupProject();

        writeSlice(projectDir, "com.example.myslice.orders", "Orders");
        writeSlice(projectDir, "com.example.myslice.billing", "Billing");

        assertThat(PersistenceAdder.persistenceAdder(projectDir).map(PersistenceAdder::persistencePackage).unwrap())
                  .isEqualTo("com.example.myslice.io");

        var shopOnly = tempDir.resolve("shop-only");

        Files.createDirectories(shopOnly);
        Files.writeString(shopOnly.resolve("pom.xml"), MOCK_POM);
        writeSlice(shopOnly, "com.example.myslice.shop.cart", "Cart");
        writeSlice(shopOnly, "com.example.myslice.shop.checkout", "Checkout");

        assertThat(PersistenceAdder.persistenceAdder(shopOnly).map(PersistenceAdder::persistencePackage).unwrap())
                  .isEqualTo("com.example.myslice.shop.io");
    }

    @Test
    void addPersistence_oneSlice_writesTheSampleIntoTheSlicesIoPackage_andNoPersistencePackage() throws Exception {
        var projectDir = tempDir.resolve("slice-io");

        SliceProjectInitializer.sliceProjectInitializer(projectDir, "com.example", "slice", "Hello", "1.0.0", "1.0.0", "1.0.0")
                               .flatMap(SliceProjectInitializer::initialize)
                               .onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));
        PersistenceAdder.persistenceAdder(projectDir).flatMap(PersistenceAdder::addPersistence);

        var sample = projectDir.resolve("src/main/java/com/example/slice/hello/io/SamplePersistence.java");

        assertThat(sample).exists();
        assertThat(Files.readString(sample)).contains("package com.example.slice.hello.io;");
        assertThat(projectDir.resolve("src/main/java/com/example/slice/persistence")).doesNotExist();
    }

    @Test
    void addPersistence_runTwice_changesThePomOnlyTheFirstTime() throws Exception {
        var projectDir = tempDir.resolve("slice-twice");

        SliceProjectInitializer.sliceProjectInitializer(projectDir, "com.example", "slice", "Hello", "1.0.0", "1.0.0", "1.0.0")
                               .flatMap(SliceProjectInitializer::initialize)
                               .onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));
        PersistenceAdder.persistenceAdder(projectDir).flatMap(PersistenceAdder::addPersistence);

        var first = Files.readString(projectDir.resolve("pom.xml"));

        PersistenceAdder.persistenceAdder(projectDir).flatMap(PersistenceAdder::addPersistence);

        assertThat(Files.readString(projectDir.resolve("pom.xml"))).isEqualTo(first);
        assertThat(first.split("<artifactId>pg-codegen</artifactId>", -1).length - 1).as("one path, one dependency").isEqualTo(2);
    }

    @Test
    void addPersistence_pomWithoutTheTestingMarker_stillGetsTheDependency() throws Exception {
        var projectDir = tempDir.resolve("odd-pom");

        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("pom.xml"),
                          "<project><artifactId>odd</artifactId><dependencies><dependency><groupId>g</groupId><artifactId>resource-api</artifactId></dependency></dependencies></project>");
        PersistenceAdder.persistenceAdder(projectDir).flatMap(PersistenceAdder::addPersistence);

        assertThat(Files.readString(projectDir.resolve("pom.xml"))).contains("<artifactId>pg-codegen</artifactId>").contains("<scope>provided</scope>");
    }

    /// #2793: a marker that shares its line with other text is no line start; the element goes in at the marker itself.
    @Test
    void addPersistence_pomWithSeveralElementsOnOneLine_getsTheElementsInTheRightPlaces() throws Exception {
        var oneLine = pomAfterAddPersistence("one-line",
                                             "<project><groupId>g</groupId><artifactId>one-line</artifactId>\n<build><annotationProcessorPaths></annotationProcessorPaths></build>\n<dependencies></dependencies>\n</project>");

        assertThat(oneLine).containsPattern("<dependencies>\\s*<!--[^>]*-->\\s*<dependency>[\\s\\S]*</dependency>\\s*</dependencies>")
                           .containsPattern("<annotationProcessorPaths>\\s*<path>[\\s\\S]*</path>\\s*</annotationProcessorPaths>");

        var commentOnTheLine = pomAfterAddPersistence("comment",
                                                      "<project><groupId>g</groupId><artifactId>comment</artifactId><dependencies>\n<dependency><artifactId>own</artifactId>\n</dependency> <!-- Testing -->\n</dependencies></project>");

        assertThat(commentOnTheLine).containsPattern("<artifactId>own</artifactId>\\s*</dependency>\\s*<!--[^>]*-->\\s*<dependency>");
    }

    /// Each compiler configuration of a project needs the generator, not the first one alone.
    @Test
    void addPersistence_severalProcessorPaths_allGetTheGenerator() throws Exception {
        var configuration = "<annotationProcessorPaths>\n    </annotationProcessorPaths>\n";
        var pom = pomAfterAddPersistence("two-paths",
                                         "<project><groupId>g</groupId><artifactId>two-paths</artifactId>\n" + configuration + configuration + "</project>");

        assertThat(pom.split("<path>", -1)).hasSize(3);
    }

    /// A managed dependency is not a dependency of the project.
    @Test
    void addPersistence_dependencyManagement_isNotWhereTheDependencyGoes() throws Exception {
        var pom = pomAfterAddPersistence("managed",
                                         "<project><groupId>g</groupId><artifactId>managed</artifactId>\n<dependencyManagement>\n<dependencies>\n</dependencies>\n</dependencyManagement>\n<dependencies>\n</dependencies>\n</project>");

        assertThat(pom).containsPattern("</dependencyManagement>\\s*<dependencies>[\\s\\S]*pg-codegen")
                       .containsOnlyOnce("<artifactId>pg-codegen</artifactId>");
    }

    private String pomAfterAddPersistence(String name, String pom) throws Exception {
        var projectDir = Files.createDirectories(tempDir.resolve(name));

        Files.writeString(projectDir.resolve("pom.xml"), pom);
        assertThat(PersistenceAdder.persistenceAdder(projectDir).flatMap(PersistenceAdder::addPersistence).isSuccess()).isTrue();

        return Files.readString(projectDir.resolve("pom.xml"));
    }

    private static void writeSlice(Path projectDir, String packageName, String name) throws Exception {
        var dir = projectDir.resolve("src/main/java").resolve(packageName.replace(".", "/"));

        Files.createDirectories(dir);
        Files.writeString(dir.resolve(name + ".java"),
                          "package " + packageName + ";\n\nimport org.pragmatica.aether.slice.annotation.Slice;\n\n\n@Slice\npublic interface " + name + " {}\n");
    }

    private Path setupProject() throws Exception {
        var projectDir = tempDir.resolve("my-slice-project");
        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("pom.xml"), MOCK_POM);
        return projectDir;
    }
}
