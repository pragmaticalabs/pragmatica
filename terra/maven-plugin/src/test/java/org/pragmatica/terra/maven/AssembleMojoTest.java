// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.terra.maven;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.apache.maven.model.Build;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AssembleMojoTest {
    @TempDir
    Path directory;

    /// #4724: the routes file is gone, the code generated from it is still in the class output.
    @Test
    void execute_refusesCodeGeneratedFromAnotherRoutesFile() throws Exception {
        var records = Files.createDirectories(directory.resolve("target/classes/META-INF/pragmatica/processor-inputs"));
        var project = new MavenProject();
        var mojo = new AssembleMojo();

        Files.writeString(records.resolve("sample.Orders"), "0123 sample/routes.toml\n");
        project.setArtifactId("orders");
        project.getModel().setBuild(new Build());
        project.getBuild().setOutputDirectory(directory.resolve("target/classes").toString());
        set(mojo, "project", project);
        set(mojo, "reactorProjects", List.of(project));

        assertThatThrownBy(mojo::execute).isInstanceOf(MojoExecutionException.class)
                                         .hasMessageContaining("orders: sample/routes.toml was removed")
                                         .hasMessageContaining("mvn clean package");
    }

    private static void set(AssembleMojo mojo, String name, Object value) throws Exception {
        var field = AssembleMojo.class.getDeclaredField(name);

        field.setAccessible(true);
        field.set(mojo, value);
    }
}
