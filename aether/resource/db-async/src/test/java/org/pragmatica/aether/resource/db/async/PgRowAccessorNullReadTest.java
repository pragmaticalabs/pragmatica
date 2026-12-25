package org.pragmatica.aether.resource.db.async;

import org.pragmatica.aether.resource.db.RowMapper.RowAccessor;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.postgres.TestPgRows;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// SQL NULL read into a plain `String` or `byte[]` fails; an `Option` read gives empty (#3012).
class PgRowAccessorNullReadTest {
    private static final RowAccessor NULLS = new PgRowAccessor(TestPgRows.textAndBytes(null, null));
    private static final RowAccessor EMPTIES = new PgRowAccessor(TestPgRows.textAndBytes("", "\\x"));

    @Test
    void getString_sqlNull_failsAsNullValue() {
        assertNullFailure(NULLS.getString("text"), "getString(text)");
    }

    @Test
    void getBytes_sqlNull_failsAsNullValue() {
        assertNullFailure(NULLS.getBytes("bytes"), "getBytes(bytes)");
    }

    @Test
    void getString_emptyText_staysEmpty() {
        EMPTIES.getString("text")
               .onFailure(cause -> fail(cause.message()))
               .onSuccess(value -> assertThat(value).isEmpty());
    }

    @Test
    void getBytes_emptyArray_staysEmpty() {
        EMPTIES.getBytes("bytes")
               .onFailure(cause -> fail(cause.message()))
               .onSuccess(value -> assertThat(value).isEmpty());
    }

    @Test
    void getOptional_sqlNull_isEmpty() {
        NULLS.getOptional("text", String.class)
             .onFailure(cause -> fail(cause.message()))
             .onSuccess(value -> assertThat(value).isEqualTo(Option.none()));
    }

    private static <T> void assertNullFailure(Result<T> result, String context) {
        result.onSuccess(value -> fail("Expected a failure, got " + value))
              .onFailure(cause -> assertThat(cause.message()).contains(context, "Column value was NULL"));
    }
}
