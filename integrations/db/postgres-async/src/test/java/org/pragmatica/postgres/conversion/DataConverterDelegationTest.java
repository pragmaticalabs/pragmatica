/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.pragmatica.postgres;

package org.pragmatica.postgres.conversion;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.pragmatica.postgres.Oid;
import static org.assertj.core.api.Assertions.assertThat;

/// Pins audit D4: the 2-arg and 3-arg `DataConverter` reads are the offset form with the whole array, so all three give equal output.
class DataConverterDelegationTest {
    private final DataConverter converter = new DataConverter(List.of(), StandardCharsets.UTF_8);

    private static byte[] text(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] int8(long value) {
        return ByteBuffer.allocate(8).putLong(value).array();
    }

    private static byte[] int4(int value) {
        return ByteBuffer.allocate(4).putInt(value).array();
    }

    @Test void toLong_allForms_agree() {
        var bytes = text("42");
        var binary = int8(42L);

        assertThat(converter.toLong(Oid.INT8, bytes)).isEqualTo(42L);
        assertThat(converter.toLong(Oid.INT8, bytes, false)).isEqualTo(converter.toLong(Oid.INT8, bytes, 0, bytes.length, false));
        assertThat(converter.toLong(Oid.INT8, binary, true)).isEqualTo(converter.toLong(Oid.INT8, binary, 0, binary.length, true))
                                                            .isEqualTo(42L);
        assertThat(converter.toLong(Oid.INT8, null)).isNull();
        assertThat(converter.toLong(Oid.INT8, null, true)).isNull();
    }

    @Test void toLocalDate_allForms_agree() {
        var bytes = text("2024-03-05");
        var binary = int4(0);

        assertThat(converter.toLocalDate(Oid.DATE, bytes)).isEqualTo(converter.toLocalDate(Oid.DATE, bytes, false))
                                                          .isEqualTo(converter.toLocalDate(Oid.DATE, bytes, 0, bytes.length, false));
        assertThat(converter.toLocalDate(Oid.DATE, binary, true)).isEqualTo(converter.toLocalDate(Oid.DATE, binary, 0, binary.length, true));
        assertThat(converter.toLocalDate(Oid.DATE, null, true)).isNull();
    }

    @Test void toString_allForms_agree() {
        var bytes = text("hello");
        var binary = int8(7L);

        assertThat(converter.toString(Oid.TEXT, bytes)).isEqualTo(converter.toString(Oid.TEXT, bytes, false))
                                                       .isEqualTo(converter.toString(Oid.TEXT, bytes, 0, bytes.length, false))
                                                       .isEqualTo("hello");
        assertThat(converter.toString(Oid.INT8, binary, true)).isEqualTo(converter.toString(Oid.INT8, binary, 0, binary.length, true))
                                                              .isEqualTo("7");
        assertThat(converter.toString(Oid.TEXT, null)).isNull();
    }

    @Test void toBytes_allForms_agree() {
        var binary = new byte[]{1, 2, 3};
        var hex = text("\\x010203");

        assertThat(converter.toBytes(Oid.BYTEA, hex)).isEqualTo(converter.toBytes(Oid.BYTEA, hex, false))
                                                     .isEqualTo(converter.toBytes(Oid.BYTEA, hex, 0, hex.length, false))
                                                     .isEqualTo(binary);
        assertThat(converter.toBytes(Oid.BYTEA, binary, true)).isEqualTo(converter.toBytes(Oid.BYTEA, binary, 0, binary.length, true))
                                                              .isEqualTo(binary);
        assertThat(converter.toBytes(Oid.BYTEA, null, true)).isNull();
    }

    @Test void toBytes_binary_returnsCopy() {
        var binary = new byte[]{1, 2, 3};

        assertThat(converter.toBytes(Oid.BYTEA, binary, true)).isNotSameAs(binary);
    }
}
