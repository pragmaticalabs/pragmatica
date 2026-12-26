package org.pragmatica.postgres;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.pragmatica.lang.Option;
import org.pragmatica.postgres.conversion.DataConverter;
import org.pragmatica.postgres.message.backend.DataRow;

import static org.pragmatica.lang.Option.option;


/// Builds a text-format driver row without a server; `PgRow`'s constructor is package-private.
public final class TestPgRows {
    private static final int NULL_LENGTH = -1;

    private TestPgRows() {}

    /// A row with a TEXT column `text` and a BYTEA column `bytes`, holding the given wire texts, or SQL NULL.
    public static PgRow textAndBytes(String text, String bytes) {
        var textData = wire(option(text));
        var bytesData = wire(option(bytes));
        var data = new byte[textData.length + bytesData.length];

        System.arraycopy(textData, 0, data, 0, textData.length);
        System.arraycopy(bytesData, 0, data, textData.length, bytesData.length);
        var columns = new PgColumn[]{new PgColumn(0, "text", Oid.TEXT, (short) 0), new PgColumn(1,
                                                                                                "bytes",
                                                                                                Oid.BYTEA,
                                                                                                (short) 0)};

        return new PgRow(new DataRow(data,
                                     new int[]{0, textData.length},
                                     new int[]{length(option(text), textData), length(option(bytes), bytesData)}),
                         Map.of("text", columns[0], "bytes", columns[1]),
                         columns,
                         new DataConverter(List.of(), StandardCharsets.UTF_8));
    }

    /// A row with one column `name` of type `type`, holding the given wire text.
    public static PgRow single(String name, Oid type, String text) {
        var data = wire(option(text));
        var columns = new PgColumn[]{new PgColumn(0, name, type, (short) 0)};

        return new PgRow(new DataRow(data, new int[]{0}, new int[]{data.length}),
                         Map.of(name, columns[0]),
                         columns,
                         new DataConverter(List.of(), StandardCharsets.UTF_8));
    }

    private static byte[] wire(Option<String> value) {
        return value.map(text -> text.getBytes(StandardCharsets.UTF_8))
                    .or(new byte[0]);
    }

    private static int length(Option<String> value, byte[] wire) {
        return value.map(_ -> wire.length)
                    .or(NULL_LENGTH);
    }
}
