// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.bodykinds;

/// One component of every inline field kind (the eight primitives and String), then both enum forms, then a dispatched
/// (boxed) one: the record whose binary body exercises every branch of the shared emitter.
public record Kinds(byte b,
                    short s,
                    char c,
                    int i,
                    long l,
                    float f,
                    double d,
                    boolean z,
                    String text,
                    Level level,
                    Mood mood,
                    Integer boxed) {
    public static Kinds kinds(byte b,
                              short s,
                              char c,
                              int i,
                              long l,
                              float f,
                              double d,
                              boolean z,
                              String text,
                              Level level,
                              Mood mood,
                              Integer boxed) {
        return new Kinds(b, s, c, i, l, f, d, z, text, level, mood, boxed);
    }
}
