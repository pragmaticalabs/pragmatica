// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.maven;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.apache.maven.model.Model;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// #4724: each packaging goal refuses stale generated code by itself. In a build that runs several of them, another goal can
/// refuse first and hide that one has lost the check. Without the check both goals here find nothing to package and succeed.
/// `generate-blueprint` has its test in [GenerateBlueprintAdditionsTest].
class GeneratedCodeGateTest {
    @TempDir
    Path tmp;

    @Test
    void packageSlices_codeGeneratedFromAnotherRoutesFile_refused() throws Exception {
        var mojo = new PackageSlicesMojo();

        set(mojo,
            "classesDirectory",
            tmp.resolve("classes").toFile());
        assertRefused(mojo);
    }

    @Test
    void packageBlueprint_codeGeneratedFromAnotherRoutesFile_refused() throws Exception {
        var mojo = new PackageBlueprintMojo();

        set(mojo,
            "blueprintFile",
            tmp.resolve("absent-blueprint.toml").toFile());
        assertRefused(mojo);
    }

    private void assertRefused(AbstractMojo mojo) throws Exception {
        set(mojo, "project", projectWithStaleCode());
        set(mojo, "reactorProjects", List.of());
        assertThatThrownBy(mojo::execute).isInstanceOf(MojoExecutionException.class)
                          .hasMessageContaining("orders-app: org/example/routes.toml")
                          .hasMessageContaining("mvn clean package");
    }

    /// The record names a `routes.toml` that the project does not have.
    private MavenProject projectWithStaleCode() throws Exception {
        var records = Files.createDirectories(tmp.resolve("classes/META-INF/pragmatica/processor-inputs"));

        Files.writeString(records.resolve("org.example.Orders"), "0123 org/example/routes.toml\n");
        var model = new Model();

        model.setGroupId("org.example");
        model.setArtifactId("orders-app");
        model.setVersion("1.0.0");
        var project = new MavenProject(model);

        project.getBuild().setOutputDirectory(tmp.resolve("classes").toString());

        return project;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(name);

        field.setAccessible(true);
        field.set(target, value);
    }
}
