// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.runtimecodecs;

import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;

import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Promise;


/// Fixture for #4120 (C-4029-5b, C-4029-6): platform types `FrameworkCodecs` does not register. The enums get
/// generated ENUM codecs; `ArrayList` goes on the startup checklist and resolves through the `List` codec.
@Slice
public interface PlatformTypesSlice {
    Promise<String> weekday(DayOfWeek day);

    Promise<String> unit(ChronoUnit unit);

    Promise<String> rounding(RoundingMode mode);

    Promise<String> count(ArrayList<String> items);

    static PlatformTypesSlice platformTypesSlice() {
        return new PlatformTypesSlice() {
            @Override
            public Promise<String> weekday(DayOfWeek day) {
                return Promise.success(day.name());
            }

            @Override
            public Promise<String> unit(ChronoUnit unit) {
                return Promise.success(unit.name());
            }

            @Override
            public Promise<String> rounding(RoundingMode mode) {
                return Promise.success(mode.name());
            }

            @Override
            public Promise<String> count(ArrayList<String> items) {
                return Promise.success(String.valueOf(items.size()));
            }
        };
    }
}
