// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.db.migration;

import java.nio.charset.StandardCharsets;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.db.migration.MigrationError.InvalidMigrationFormat.invalidMigrationFormat;
import static org.pragmatica.db.migration.MigrationError.ScriptNameTooLong.scriptNameTooLong;


public record ParsedMigration(MigrationScript entry,
                              MigrationType type,
                              int version,
                              String description,
                              Option<Long> replaces) {
    public enum MigrationType {
        VERSIONED,
        REPEATABLE,
        UNDO,
        BASELINE
    }

    private static final int SEPARATOR_LENGTH = 2;
    /// The longest script name the history table's primary key holds, in UTF-8 bytes (#2636).
    public static final int MAX_SCRIPT_NAME_BYTES = 255;

    /// The same script, carrying the checksum of the applied repeatable row this run saw and will replace. A row
    /// written by someone else after that read has another checksum, is kept, and collides with this run's insert.
    public ParsedMigration replacing(Option<Long> applied) {
        return new ParsedMigration(entry, type, version, description, applied);
    }

    public static Result<ParsedMigration> parsedMigration(MigrationScript entry) {
        return Option.option(entry.filename())
                     .filter(f -> !f.isEmpty())
                     .toResult(invalidMigrationFormat("", "filename is empty"))
                     .flatMap(ParsedMigration::requireStorableName)
                     .flatMap(filename -> parseFilename(entry, filename));
    }

    private static Result<String> requireStorableName(String filename) {
        var bytes = filename.getBytes(StandardCharsets.UTF_8).length;

        return bytes <= MAX_SCRIPT_NAME_BYTES
               ? Result.success(filename)
               : scriptNameTooLong(filename, bytes, MAX_SCRIPT_NAME_BYTES).result();
    }

    private static Result<ParsedMigration> parseFilename(MigrationScript entry, String filename) {
        if (!filename.endsWith(".sql")) {
            return invalidMigrationFormat(filename, "must end with .sql").result();
        }

        var prefix = filename.charAt(0);

        return switch (prefix) {
            case 'R' -> parseRepeatable(entry, filename);
            case 'V' -> parseVersioned(entry, filename, MigrationType.VERSIONED);
            case 'U' -> parseVersioned(entry, filename, MigrationType.UNDO);
            case 'B' -> parseVersioned(entry, filename, MigrationType.BASELINE);
            default -> invalidMigrationFormat(filename, "unknown prefix '" + prefix + "', expected V/R/U/B").result();
        };
    }

    private static Result<ParsedMigration> parseRepeatable(MigrationScript entry, String filename) {
        var separatorIndex = filename.indexOf("__");

        if (separatorIndex < 0) {
            return invalidMigrationFormat(filename, "missing '__' separator").result();
        }

        var description = filename.substring(separatorIndex + SEPARATOR_LENGTH, filename.length() - 4);

        if (description.isEmpty()) {
            return invalidMigrationFormat(filename, "description is empty").result();
        }

        return Result.success(new ParsedMigration(entry, MigrationType.REPEATABLE, 0, description, Option.none()));
    }

    private static Result<ParsedMigration> parseVersioned(MigrationScript entry, String filename, MigrationType type) {
        var separatorIndex = filename.indexOf("__");

        if (separatorIndex < 1) {
            return invalidMigrationFormat(filename, "missing '__' separator or version number").result();
        }

        var versionStr = filename.substring(1, separatorIndex);

        return parseVersion(filename, versionStr).map(version -> extractDescription(filename, separatorIndex))
                           .flatMap(desc -> validateDescription(filename, desc))
                           .map(desc -> new ParsedMigration(entry,
                                                            type,
                                                            parseVersionUnchecked(versionStr),
                                                            desc,
                                                            Option.none()));
    }

    private static Result<Integer> parseVersion(String filename, String versionStr) {
        if (versionStr.isEmpty()) {
            return invalidMigrationFormat(filename, "version number is empty").result();
        }

        return Result.lift(cause -> invalidMigrationFormat(filename, "invalid version number '" + versionStr + "'"),
                           () -> Integer.parseInt(versionStr));
    }

    private static String extractDescription(String filename, int separatorIndex) {
        return filename.substring(separatorIndex + SEPARATOR_LENGTH, filename.length() - 4);
    }

    private static Result<String> validateDescription(String filename, String description) {
        if (description.isEmpty()) {
            return invalidMigrationFormat(filename, "description is empty").result();
        }

        return Result.success(description);
    }

    private static int parseVersionUnchecked(String versionStr) {
        return Integer.parseInt(versionStr);
    }
}
