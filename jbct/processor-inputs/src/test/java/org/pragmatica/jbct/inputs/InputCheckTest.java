// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.inputs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.tools.ToolProvider;

import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.model.Build;
import org.apache.maven.model.Resource;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// Every test follows the order of a build: resources are copied, the processor records, the project is edited,
/// resources are copied again (Maven overwrites, it never deletes), and the check runs without a new compilation.
/// `edit` writes the project file and its copy, `write` one of them: Maven does not always copy again.
class InputCheckTest {
    private static final String ROUTES = "sample/routes.toml";
    private static final String MIGRATIONS = "schema/V*__*.sql";

    @TempDir
    Path base;

    private MavenProject app;

    @BeforeEach
    void compileApp() throws IOException {
        app = module("app");
        edit(app, ROUTES, "default = \"public\"");
        edit(app, "schema/V001__init.sql", "create table a (id int);");
        compile(app, "sample.Orders", ROUTES, "sample/routes-base.toml", MIGRATIONS);
        write(output(app).resolve("META-INF/slice/Orders.manifest"), "slice.interface=sample.Orders\n");
    }

    @Test
    void check_unchangedProject_passes() {
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
    }

    @Test
    void check_changedFile_refusedInBothDirections() throws IOException {
        edit(app, ROUTES, "default = \"authenticated\"");
        assertRefused(app, "app: sample/routes.toml was changed", "mvn clean package");
        compile(app, "sample.Orders", ROUTES);
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
        edit(app, ROUTES, "default = \"public\"");
        assertRefused(app, "app: sample/routes.toml was changed");
    }

    /// Maven does not copy a file whose time stamp is older than the copy, so the old copy stays.
    @Test
    void check_changedFileNotCopied_refused() throws IOException {
        write(source(app).resolve(ROUTES), "default = \"authenticated\"");
        assertRefused(app, "app: sample/routes.toml was changed");
    }

    /// A plugin edits the copy before the compilation, so already the first build after a clean differs, and so does every other.
    @Test
    void check_copyEditedByPlugin_refusalNamesTheWayOut() throws IOException {
        write(output(app).resolve(ROUTES), "default = \"authenticated\"");
        compile(app, "sample.Orders", ROUTES);
        assertRefused(app,
                      "app: sample/routes.toml was changed (if a plugin changes it in target/classes, use resource filtering or let the plugin write into a directory declared as a <resource>)");
    }

    @Test
    void check_editedFile_refusalNamesNoPlugin() throws IOException {
        edit(app, ROUTES, "default = \"authenticated\"");
        assertRefused(app, "[app: sample/routes.toml was changed]");
    }

    @Test
    void check_usedOneOfTwoFilesDeleted_refused() throws IOException {
        var other = base.resolve("app/other");

        app.getBuild().addResource(resource(other));
        write(other.resolve(ROUTES), "default = \"authenticated\"");
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
        Files.delete(source(app).resolve(ROUTES));
        assertRefused(app, "app: sample/routes.toml was changed");
    }

    @Test
    void check_filteredFile_comparedByItsCopy() throws IOException {
        app.getResources().getFirst().setFiltering(true);
        write(source(app).resolve(ROUTES), "default = \"${security}\"");
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
        write(output(app).resolve(ROUTES), "default = \"authenticated\"");
        assertRefused(app, "app: sample/routes.toml was changed");
    }

    /// The usual pair: one directory, declared with filtering for some files and without it for the others.
    @Test
    void check_directoryAlsoDeclaredWithFiltering_fileWithoutPlaceholderNotCopied_refused() throws IOException {
        declareAgainWithFiltering();
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
        write(source(app).resolve(ROUTES), "default = \"authenticated\"");
        assertRefused(app, "app: sample/routes.toml was changed");
    }

    @Test
    void check_directoryAlsoDeclaredWithFiltering_fileWithPlaceholder_comparedByItsCopy() throws IOException {
        declareAgainWithFiltering();
        write(source(app).resolve(ROUTES), "default = \"@security@\"");
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
    }

    /// For example a file that the `<excludes>` of its resource directory name.
    @Test
    void check_fileMavenNeverCopies_passes() throws IOException {
        write(source(app).resolve("sample/routes-base.toml"), "prefix = \"/v1\"");
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
    }

    @Test
    void check_removedFile_refusedThoughMavenKeepsTheCopy() throws IOException {
        Files.delete(source(app).resolve(ROUTES));
        assertThat(output(app).resolve(ROUTES)).exists();
        assertRefused(app, "app: sample/routes.toml was removed", "declare its directory as a <resource>");
    }

    @Test
    void check_addedFile_refused() throws IOException {
        edit(app, "sample/routes-base.toml", "prefix = \"/v1\"");
        edit(app, "schema/V002__more.sql", "create table b (id int);");
        assertRefused(app, "sample/routes-base.toml was added", "schema/V002__more.sql was added");
    }

    @Test
    void check_changedMigration_refused() throws IOException {
        edit(app, "schema/V001__init.sql", "create table a (id bigint);");
        assertRefused(app, "schema/V001__init.sql was changed");
    }

    @Test
    void check_fileTheProcessorDoesNotRead_passes() throws IOException {
        edit(app, "logback.xml", "<configuration/>");
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
    }

    @Test
    void check_sliceWithoutRecord_refused() throws IOException {
        Files.delete(output(app).resolve(InputRecord.DIRECTORY + "sample.Orders"));
        assertRefused(app, "no record of the files sample.Orders was generated from", "mvn clean package");
    }

    @Test
    void check_terraSliceWithoutRecord_refused() throws IOException {
        write(output(app).resolve("META-INF/services/org.pragmatica.terra.TerraFactory"), "sample.BillingTerraFactory\n");
        assertRefused(app, "no record of the files sample.Billing was generated from");
    }

    @Test
    void check_terraSliceBesideHandWrittenService_refusedWithoutRecord() throws IOException {
        var services = "META-INF/services/org.pragmatica.terra.TerraFactory";

        edit(app, services, "sample.ManualTerraFactory\n");
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
        write(output(app).resolve(services), "sample.ManualTerraFactory\nsample.BillingTerraFactory\n");
        assertRefused(app, "[app: no record of the files sample.Billing was generated from]");
    }

    @Test
    void check_generatedSliceDeps_comparedWithoutSource() throws IOException {
        var deps = output(app).resolve("slice-deps.properties");

        write(deps, "a=1");
        compile(app, "sample.Orders", "slice-deps.properties");
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
        write(deps, "a=2");
        assertRefused(app, "slice-deps.properties was changed");
    }

    @Test
    void check_resourceWithTargetPath_found() throws IOException {
        var extra = new Resource();

        extra.setDirectory(base.resolve("app/config").toString());
        extra.setTargetPath("sample");
        app.getBuild().addResource(extra);
        write(base.resolve("app/config/routes.toml"), "default = \"public\"");
        Files.delete(source(app).resolve(ROUTES));
        InputCheck.check(app, List.of(app)).onFailure(cause -> fail(cause.message()));
    }

    @Test
    void check_moduleOfTheSameBuild_refusedOnlyWhenPackaged() throws IOException {
        var assembly = module("assembly");

        edit(app, ROUTES, "default = \"authenticated\"");
        InputCheck.check(assembly, List.of(app, assembly)).onFailure(cause -> fail(cause.message()));
        assembly.setArtifacts(Set.of(new DefaultArtifact("sample",
                                                         "app",
                                                         "1.0",
                                                         "compile",
                                                         "jar",
                                                         null,
                                                         new DefaultArtifactHandler("jar"))));
        InputCheck.check(assembly,
                         List.of(app, assembly))
                  .onSuccess(_ -> fail("a stale module of the same build must be refused"))
                  .onFailure(cause -> assertThat(cause.message()).contains("app: sample/routes.toml was changed"));
    }

    private static void assertRefused(MavenProject project, String... parts) {
        InputCheck.check(project,
                         List.of(project))
                  .onSuccess(_ -> fail("stale generated code must be refused"))
                  .onFailure(cause -> assertThat(cause.message()).contains(parts));
    }

    private MavenProject module(String name) {
        var project = new MavenProject();

        project.setGroupId("sample");
        project.setArtifactId(name);
        project.setVersion("1.0");
        project.getModel().setBuild(new Build());
        project.getBuild().setOutputDirectory(base.resolve(name).resolve("target/classes").toString());
        project.getBuild().addResource(resource(base.resolve(name).resolve("src/main/resources")));

        return project;
    }

    private void declareAgainWithFiltering() {
        var filtered = resource(source(app));

        filtered.setFiltering(true);
        app.getBuild().addResource(filtered);
    }

    private static Resource resource(Path directory) {
        var resource = new Resource();

        resource.setDirectory(directory.toString());

        return resource;
    }

    private static Path source(MavenProject project) {
        return Path.of(project.getResources().getFirst().getDirectory());
    }

    private static Path output(MavenProject project) {
        return Path.of(project.getBuild().getOutputDirectory());
    }

    /// Edits the project file and copies it, as process-resources does.
    private static void edit(MavenProject project, String path, String content) throws IOException {
        write(source(project).resolve(path), content);
        write(output(project).resolve(path), content);
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private void compile(MavenProject project, String name, String... inputs) throws IOException {
        var java = base.resolve("Probe.java");
        var compiler = ToolProvider.getSystemJavaCompiler();

        write(java, "interface Probe {}");
        try (var files = compiler.getStandardFileManager(null, null, null)) {
            var task = compiler.getTask(null,
                                        files,
                                        null,
                                        List.of("-d", output(project).toString()),
                                        null,
                                        files.getJavaFileObjects(java));

            task.setProcessors(List.of(new Recorder(name, List.of(inputs))));
            assertThat(task.call()).isTrue();
        }
    }

    @SupportedAnnotationTypes("*")
    private static final class Recorder extends AbstractProcessor {
        private final String name;
        private final List<String> inputs;

        private Recorder(String name, List<String> inputs) {
            this.name = name;
            this.inputs = inputs;
        }

        @Override
        public SourceVersion getSupportedSourceVersion() {
            return SourceVersion.latest();
        }

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
            if (round.processingOver()) {
                InputRecord.write(processingEnv.getFiler(), name, inputs).onFailure(cause -> fail(cause.message()));
            }

            return false;
        }
    }
}
