package org.pragmatica.aether.resource.db.jdbc;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import org.pragmatica.aether.resource.db.RowMapper.RowAccessor;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// SQL NULL read into a plain `String` or `byte[]` fails; an empty value stays empty (#3012).
class JdbcRowAccessorNullReadTest {
    private static final String ROW_SQL = "SELECT CAST(NULL AS VARCHAR) AS null_text, CAST(NULL AS VARBINARY) AS null_bytes,"
                                        + " '' AS empty_text, X'' AS empty_bytes";

    private Connection connection;
    private RowAccessor row;

    @BeforeEach
    void openRow() throws SQLException {
        connection = DriverManager.getConnection("jdbc:h2:mem:null_reads");
        var resultSet = connection.createStatement().executeQuery(ROW_SQL);

        assertThat(resultSet.next()).isTrue();
        row = new JdbcRowAccessor(resultSet);
    }

    @AfterEach
    void close() throws SQLException {
        connection.close();
    }

    @Test
    void getString_sqlNull_failsAsNullValue() {
        assertNullFailure(row.getString("null_text"), "getString(null_text)");
    }

    @Test
    void getBytes_sqlNull_failsAsNullValue() {
        assertNullFailure(row.getBytes("null_bytes"), "getBytes(null_bytes)");
    }

    @Test
    void getString_emptyText_staysEmpty() {
        row.getString("empty_text")
           .onFailure(cause -> fail(cause.message()))
           .onSuccess(value -> assertThat(value).isEmpty());
    }

    @Test
    void getBytes_emptyArray_staysEmpty() {
        row.getBytes("empty_bytes")
           .onFailure(cause -> fail(cause.message()))
           .onSuccess(value -> assertThat(value).isEmpty());
    }

    private static <T> void assertNullFailure(Result<T> result, String context) {
        result.onSuccess(value -> fail("Expected a failure, got " + value))
              .onFailure(cause -> assertThat(cause.message()).contains(context, "Column value was NULL"));
    }
}
