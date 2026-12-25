// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.postgres;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// The server's MESSAGE is log text: no [SqlError.ServerError] hands it to a client. Every record of the sealed family
/// is built, so a new one that overrides the text is seen.
class ServerErrorClientTextTest {
    private static final String SERVER_TEXT = "no pg_hba.conf entry for host \"10.20.30.40\", user \"alice\", database \"payroll\"";

    private static final SqlError.ServerResponse RESPONSE = new SqlError.ServerResponse("28000", "FATAL", SERVER_TEXT);

    @Test
    void clientMessage_ofEveryServerError_carriesSeverityAndSqlstateOnly() throws ReflectiveOperationException {
        var types = SqlError.ServerError.class.getPermittedSubclasses();

        assertThat(types).hasSizeGreaterThanOrEqualTo(43);
        for (var type : types) {
            var error = (SqlError.ServerError) type.getDeclaredConstructor(SqlError.ServerResponse.class, String.class)
                                                   .newInstance(RESPONSE, "readable");

            assertThat(error.clientMessage()).as(type.getSimpleName()).isEqualTo("FATAL: SQLSTATE=28000");
            assertThat(error.message()).as(type.getSimpleName()).contains(SERVER_TEXT);
        }
    }
}
