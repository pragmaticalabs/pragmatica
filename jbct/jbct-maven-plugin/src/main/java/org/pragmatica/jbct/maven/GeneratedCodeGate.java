// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.maven;

import java.util.List;

import org.pragmatica.jbct.inputs.InputCheck;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;


/// The Maven face of [InputCheck] for the packaging goals: a refusal is a build failure.
final class GeneratedCodeGate {
    private GeneratedCodeGate() {}

    @Contract
    static void requireCurrent(MavenProject project, List<MavenProject> allProjects) throws MojoExecutionException {
        if (InputCheck.check(project, allProjects) instanceof Result.Failure<Unit>(var cause)) {
            throw new MojoExecutionException(cause.message());
        }
    }
}
