// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.EnvironmentError.SettingUnreadable;
import org.pragmatica.aether.environment.EnvironmentError.SettingsIncomplete;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.parse.Number;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;


/// One `[cloud.*]` section as a provider factory reads it (#4548). A blank value counts as not set, and the caller keeps its default.
/// A value that is set and cannot be read is a failure naming the key and the expected form. The parse failure behind it is
/// dropped on purpose: its text quotes the value, which may be a secret pasted under the wrong key.
public record CloudSection(String name, Map<String, String> values) {
    private static final String WHOLE_NUMBER = "a whole number";

    public static CloudSection cloudSection(String name, Map<String, String> values) {
        return new CloudSection(name, Map.copyOf(values));
    }

    public static CloudSection compute(CloudConfig config) {
        return cloudSection("cloud.compute", config.compute());
    }

    public static CloudSection loadBalancer(CloudConfig config) {
        return cloudSection("cloud.load_balancer", config.loadBalancer());
    }

    public static CloudSection discovery(CloudConfig config) {
        return cloudSection("cloud.discovery", config.discovery());
    }

    public Option<String> text(String key) {
        return option(values.get(key)).filter(Verify.Is::present);
    }

    public Result<Option<Integer>> intValue(String key) {
        return optional(key, Number::parseInt, WHOLE_NUMBER);
    }

    public Result<Option<Long>> longValue(String key) {
        return optional(key, Number::parseLong, WHOLE_NUMBER);
    }

    /// Exactly `true` or `false`, in any letter case: any other word used to read as `false`.
    public Result<Option<Boolean>> flag(String key) {
        return optional(key, CloudSection::parseFlag, "true or false");
    }

    public Result<List<Long>> longList(String key) {
        return readable(key,
                        Result.allOf(Arrays.stream(text(key).or("").split(","))
                                           .map(String::trim)
                                           .filter(Verify.Is::present)
                                           .map(Number::parseLong)),
                        "whole numbers separated by commas");
    }

    public Result<Option<ClusterName>> clusterName() {
        return optional("cluster_name",
                        ClusterName::clusterName,
                        "a lowercase letter, then lowercase letters, digits or hyphens, ending in a letter or digit, at most 63 characters");
    }

    /// Settings that only work together: all of them or none.
    public Result<Unit> allOrNone(List<String> keys) {
        var missing = keys.stream().filter(key -> text(key).isEmpty()).toList();

        return missing.isEmpty() || missing.size() == keys.size()
               ? Result.unitResult()
               : SettingsIncomplete.settingsIncomplete(name, missing).result();
    }

    private static Result<Boolean> parseFlag(String raw) {
        return Verify.ensure(raw, Verify.Is::matches, "(?i)true|false").map(Boolean::parseBoolean);
    }

    private <T> Result<Option<T>> optional(String key, Fn1<Result<T>, String> parser, String expected) {
        return text(key).fold(() -> success(Option.<T> none()),
                              raw -> readable(key, parser.apply(raw), expected).map(Option::some));
    }

    private <T> Result<T> readable(String key, Result<T> parsed, String expected) {
        return parsed.mapError(_ -> SettingUnreadable.settingUnreadable("[" + name + "] " + key, expected));
    }
}
