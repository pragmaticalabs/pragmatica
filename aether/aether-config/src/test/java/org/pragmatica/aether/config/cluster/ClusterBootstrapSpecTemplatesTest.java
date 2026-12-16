// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #2066 — the spec's `[template.aws-base]` examples are real configs: parsed and validated by the real parser and
/// validator, they carry the cloud credentials the aws provider requires (`node_config` `[cloud.credentials]`; a scalar
/// `credentials` is an api token and satisfies only hetzner).
class ClusterBootstrapSpecTemplatesTest {
    private static final String SPEC = "aether/docs/specs/cluster-bootstrap-spec.md";
    private static final Pattern TOML_FENCE = Pattern.compile("```toml\\n(.*?)```", Pattern.DOTALL);

    @Test
    void awsTemplateExamples_areFound() {
        assertThat(awsTemplateExamples()).as("fenced toml blocks of the spec defining [template.aws-base]").hasSize(2);
    }

    @Test
    void awsTemplateExamples_parseAndCarryTheCredentialsAwsRequires() {
        for (var example : awsTemplateExamples()) {
            var parsed = ClusterBootstrapConfigParser.parse(example);

            var detail = parsed.fold(cause -> cause.message(), config -> "ok");

            assertThat(parsed.isSuccess()).as("spec example parses: " + detail).isTrue();
            parsed.flatMap(ClusterBootstrapConfigValidator::validate)
                  .onFailure(cause -> assertThat(cause.message()).as("spec example validates its aws credentials")
                                                                 .doesNotContain("PF-28")
                                                                 .doesNotContain("missing required cloud credential"));
        }
    }

    private static List<String> awsTemplateExamples() {
        var matcher = TOML_FENCE.matcher(RepoPaths.read(SPEC));
        var examples = new ArrayList<String>();

        while (matcher.find()) {
            if (matcher.group(1).contains("[template.aws-base]")) {
                examples.add(matcher.group(1));
            }
        }

        return examples;
    }
}
