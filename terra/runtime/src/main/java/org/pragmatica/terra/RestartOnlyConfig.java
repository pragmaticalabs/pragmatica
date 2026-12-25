// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.terra;

import java.util.List;

import org.pragmatica.aether.slice.ConfigFacade;
import org.pragmatica.aether.slice.Watched;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;


/// Terra's configuration view (#2794): plain reads pass through, and `Watched`/`Live` is refused because Terra reads
/// configuration once and delivers no changes.
record RestartOnlyConfig(ConfigFacade reads) implements ConfigFacade {
    static RestartOnlyConfig restartOnlyConfig(ConfigFacade reads) {
        return new RestartOnlyConfig(reads);
    }

    @Override
    public <T> Result<Watched<T>> watched(String section, Fn1<Result<T>, ConfigFacade> binder) {
        return new TerraError.UnsupportedCapability("Terra does not support Watched/Live configuration: restart the instance after a configuration change (section " + section
                                                   + ")").result();
    }

    @Override
    public Result<String> requireString(String section, String key) {
        return reads.requireString(section, key);
    }

    @Override
    public Result<Integer> requireInt(String section, String key) {
        return reads.requireInt(section, key);
    }

    @Override
    public Result<Long> requireLong(String section, String key) {
        return reads.requireLong(section, key);
    }

    @Override
    public Result<Double> requireDouble(String section, String key) {
        return reads.requireDouble(section, key);
    }

    @Override
    public Result<Boolean> requireBoolean(String section, String key) {
        return reads.requireBoolean(section, key);
    }

    @Override
    public Result<List<String>> requireStringList(String section, String key) {
        return reads.requireStringList(section, key);
    }

    @Override
    public Option<String> getString(String section, String key) {
        return reads.getString(section, key);
    }

    @Override
    public Result<Option<Integer>> getInt(String section, String key) {
        return reads.getInt(section, key);
    }

    @Override
    public Result<Option<Long>> getLong(String section, String key) {
        return reads.getLong(section, key);
    }

    @Override
    public Result<Option<Double>> getDouble(String section, String key) {
        return reads.getDouble(section, key);
    }

    @Override
    public Result<Option<Boolean>> getBoolean(String section, String key) {
        return reads.getBoolean(section, key);
    }
}
