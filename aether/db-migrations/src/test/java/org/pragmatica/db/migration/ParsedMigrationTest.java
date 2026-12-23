// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.db.migration;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.db.migration.ParsedMigration.MigrationType.*;
import static org.pragmatica.db.migration.MigrationScript.migrationScript;

class ParsedMigrationTest {

    private static final String SAMPLE_SQL = "SELECT 1";
    private static final long SAMPLE_CHECKSUM = 12345L;

    @Nested
    class VersionedMigrations {

        @Test
        void parsedMigration_versionedPrefix_parsesTypeVersionAndDescription() {
            var entry = migrationScript("V001__create_tables.sql", SAMPLE_SQL, SAMPLE_CHECKSUM);

            ParsedMigration.parsedMigration(entry)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(parsed -> {
                    assertThat(parsed.type()).isEqualTo(VERSIONED);
                    assertThat(parsed.version()).isEqualTo(1);
                    assertThat(parsed.description()).isEqualTo("create_tables");
                    assertThat(parsed.entry()).isSameAs(entry);
                });
        }

        @Test
        void parsedMigration_leadingZeros_parsesVersionCorrectly() {
            var entry = migrationScript("V0042__add_indexes.sql", SAMPLE_SQL, SAMPLE_CHECKSUM);

            ParsedMigration.parsedMigration(entry)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(parsed -> {
                    assertThat(parsed.type()).isEqualTo(VERSIONED);
                    assertThat(parsed.version()).isEqualTo(42);
                });
        }
    }

    @Nested
    class RepeatableMigrations {

        @Test
        void parsedMigration_repeatablePrefix_parsesDescription() {
            var entry = migrationScript("R__refresh_views.sql", SAMPLE_SQL, SAMPLE_CHECKSUM);

            ParsedMigration.parsedMigration(entry)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(parsed -> {
                    assertThat(parsed.type()).isEqualTo(REPEATABLE);
                    assertThat(parsed.description()).isEqualTo("refresh_views");
                });
        }

        @Test
        void parsedMigration_repeatablePrefix_hasVersionZero() {
            var entry = migrationScript("R__seed_data.sql", SAMPLE_SQL, SAMPLE_CHECKSUM);

            ParsedMigration.parsedMigration(entry)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(parsed -> {
                    assertThat(parsed.version()).isEqualTo(0);
                });
        }
    }

    @Nested
    class UndoMigrations {

        @Test
        void parsedMigration_undoPrefix_parsesTypeVersionAndDescription() {
            var entry = migrationScript("U001__undo_create.sql", SAMPLE_SQL, SAMPLE_CHECKSUM);

            ParsedMigration.parsedMigration(entry)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(parsed -> {
                    assertThat(parsed.type()).isEqualTo(UNDO);
                    assertThat(parsed.version()).isEqualTo(1);
                    assertThat(parsed.description()).isEqualTo("undo_create");
                });
        }
    }

    @Nested
    class BaselineMigrations {

        @Test
        void parsedMigration_baselinePrefix_parsesTypeVersionAndDescription() {
            var entry = migrationScript("B005__baseline.sql", SAMPLE_SQL, SAMPLE_CHECKSUM);

            ParsedMigration.parsedMigration(entry)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(parsed -> {
                    assertThat(parsed.type()).isEqualTo(BASELINE);
                    assertThat(parsed.version()).isEqualTo(5);
                    assertThat(parsed.description()).isEqualTo("baseline");
                });
        }
    }

    @Nested
    class InvalidFormats {

        @Test
        void parsedMigration_noSqlExtension_returnsFailure() {
            var entry = migrationScript("V001__create_tables.txt", SAMPLE_SQL, SAMPLE_CHECKSUM);

            ParsedMigration.parsedMigration(entry)
                .onSuccessRun(Assertions::fail)
                .onFailure(cause -> assertThat(cause.message()).contains(".sql"));
        }

        @Test
        void parsedMigration_unknownPrefix_returnsFailure() {
            var entry = migrationScript("X001__create_tables.sql", SAMPLE_SQL, SAMPLE_CHECKSUM);

            ParsedMigration.parsedMigration(entry)
                .onSuccessRun(Assertions::fail)
                .onFailure(cause -> assertThat(cause.message()).contains("unknown prefix"));
        }

        @Test
        void parsedMigration_missingSeparator_returnsFailure() {
            var entry = migrationScript("V001create_tables.sql", SAMPLE_SQL, SAMPLE_CHECKSUM);

            ParsedMigration.parsedMigration(entry)
                .onSuccessRun(Assertions::fail)
                .onFailure(cause -> assertThat(cause.message()).contains("separator"));
        }

        @Test
        void parsedMigration_emptyDescription_returnsFailure() {
            var entry = migrationScript("V001__.sql", SAMPLE_SQL, SAMPLE_CHECKSUM);

            ParsedMigration.parsedMigration(entry)
                .onSuccessRun(Assertions::fail)
                .onFailure(cause -> assertThat(cause.message()).contains("description"));
        }
    }

    /// #2636: the history table's key holds 255 bytes of script name; a longer one is refused, not truncated.
    @org.junit.jupiter.api.Test
    void parsedMigration_scriptNameOverTheKeyLimit_returnsScriptNameTooLong() {
        var longest = "R__" + "x".repeat(ParsedMigration.MAX_SCRIPT_NAME_BYTES - 7) + ".sql";
        var tooLong = "R__x" + longest.substring(3);

        assertThat(ParsedMigration.parsedMigration(MigrationScript.migrationScript(longest, "SELECT 1", 1L)).isSuccess()).isTrue();
        ParsedMigration.parsedMigration(MigrationScript.migrationScript(tooLong, "SELECT 1", 1L))
                       .onSuccessRun(() -> org.assertj.core.api.Assertions.fail("accepted"))
                       .onFailure(cause -> assertThat(cause).isInstanceOf(MigrationError.ScriptNameTooLong.class));
    }
}
