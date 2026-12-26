// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db;

import java.util.List;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Result.success;
import static org.assertj.core.api.Assertions.assertThat;


/// A row which cannot be decoded answers a client with a fixed text, and no text about it repeats the stored value.
class RowDecodeErrorTest {
    private static final String STORED = "stored-SECRET-4711";
    private static final String FIXED = "Database query failed";

    private record UnknownCode(String message) implements Cause {}

    private record Code(String value) {
        static Result<Code> code(String raw) {
            return raw.startsWith("ok")
                   ? success(new Code(raw))
                   : new UnknownCode("Unknown code: " + raw).result();
        }
    }

    @Test
    void rejectedValue_clientMessage_isTheFixedText() {
        assertThat(rejected().clientMessage()).isEqualTo(FIXED);
    }

    @Test
    void rejectedValue_message_namesColumnAndCauseTypeOnly() {
        assertThat(rejected().message()).isEqualTo("Failed to decode column 'code': UnknownCode");
    }

    @Test
    void rejectedValue_printedForm_doesNotCarryTheValue() {
        assertThat(String.valueOf(rejected())).doesNotContain(STORED);
    }

    @Test
    void rejectedValue_keepsTheCauseObject() {
        assertThat(rejected()).isInstanceOfSatisfying(RowDecodeError.RowDecode.class,
                                                      decode -> assertThat(decode.cause()).isInstanceOf(UnknownCode.class));
    }

    @Test
    void oneFailingColumnOfSeveral_answersTheFixedText() {
        var cause = failureOf(Result.all(RowDecodeError.guard("code",
                                                              Code.code(STORED)),
                                         success("fine"))
                                    .map((code, other) -> code));

        assertThat(cause.clientMessage()).isEqualTo(FIXED);
        assertThat(cause.message()).contains("'code'").doesNotContain(STORED);
    }

    @Test
    void severalFailingColumns_carryNoValue() {
        var cause = failureOf(Result.all(RowDecodeError.guard("first",
                                                              Code.code(STORED)),
                                         RowDecodeError.guard("second",
                                                              Code.code(STORED)))
                                    .map((first, second) -> first));

        assertThat(cause.clientMessage()).contains(FIXED).doesNotContain(STORED);
        assertThat(cause.message()).contains("'first'").contains("'second'").doesNotContain(STORED);
    }

    @Test
    void nestedDecodeFailure_message_keepsEveryColumnName() {
        var parts = Result.all(RowDecodeError.guard("amount",
                                                    Code.code(STORED)),
                               RowDecodeError.guard("currency",
                                                    Code.code(STORED)))
                          .map((amount, currency) -> amount);
        var cause = failureOf(RowDecodeError.guard("price", parts));

        assertThat(cause.clientMessage()).isEqualTo(FIXED);
        assertThat(cause.message()).isEqualTo("Failed to decode column 'price': "
                                             + "Failed to decode column 'amount': UnknownCode; "
                                             + "Failed to decode column 'currency': UnknownCode");
    }

    /// A composite part without a `lift` is a plain read: its failures reach the composite's guard unwrapped.
    @Test
    void unwrappedFailuresInsideAComposite_areNamedByTypeOnly() {
        var parts = Result.all(Code.code(STORED), Code.code(STORED)).map((first, second) -> first);

        assertThat(failureOf(RowDecodeError.guard("price", parts)).message()).isEqualTo("Failed to decode column 'price': "
                                                                                       + "UnknownCode; UnknownCode");
    }

    @Test
    void partialComposite_clientMessage_isTheFixedText() {
        var cause = RowDecodeError.PartialComposite.partialComposite("price", List.of("amount"));

        assertThat(cause.clientMessage()).isEqualTo(FIXED);
        assertThat(cause.message()).contains("'price'").contains("amount");
    }

    @Test
    void rowRejected_clientMessage_isTheFixedText() {
        assertThat(RowDecodeError.rejected(rejection()).clientMessage()).isEqualTo(FIXED);
    }

    @Test
    void rowRejected_messageAndPrintedForm_nameTheCauseTypeOnly() {
        var cause = RowDecodeError.rejected(rejection());

        assertThat(cause.message()).isEqualTo("Failed to decode row: UnknownCode");
        assertThat(cause.toString()).isEqualTo("Failed to decode row: UnknownCode");
    }

    @Test
    void rejected_keepsTheOriginalRejectionObject() {
        var rejection = rejection();

        assertThat(RowDecodeError.rejected(rejection)).isInstanceOfSatisfying(RowDecodeError.RowRejected.class,
                                                                              rowRejected -> assertThat(rowRejected.cause()).isSameAs(rejection));
    }

    @Test
    void rejected_decodeAndConnectorFailures_stayAsTheyAre() {
        var decode = rejected();
        var read = DatabaseConnectorError.readFailed("getInt(code)", new IllegalStateException(STORED));

        assertThat(RowDecodeError.rejected(decode)).isSameAs(decode);
        assertThat(RowDecodeError.rejected(read)).isSameAs(read);
    }

    @Test
    void rejected_compositeOfDecodeAndConnectorFailures_staysAsItIs() {
        var composite = failureOf(Result.all(RowDecodeError.guard("code",
                                                                  Code.code(STORED)),
                                             DatabaseConnectorError.readFailed("getInt(id)",
                                                                               new IllegalStateException(STORED)).result())
                                        .map((first, second) -> first));

        assertThat(RowDecodeError.rejected(composite)).isSameAs(composite);
    }

    @Test
    void rejected_compositeHoldingAnotherFailure_isARejectedRow() {
        var composite = failureOf(Result.all(RowDecodeError.guard("code",
                                                                  Code.code(STORED)),
                                             Code.code(STORED))
                                        .map((first, second) -> first));
        var cause = RowDecodeError.rejected(composite);

        assertThat(cause).isInstanceOf(RowDecodeError.RowRejected.class);
        assertThat(cause.message()).doesNotContain(STORED);
    }

    @Test
    void readFailed_keepsTheReadAndTheErrorClassOnly() {
        var cause = DatabaseConnectorError.readFailed("getInt(code)", new IllegalStateException(STORED));

        assertThat(cause.message()).contains("getInt(code)").contains("IllegalStateException").doesNotContain(STORED);
        assertThat(cause.toString()).doesNotContain(STORED);
    }

    private static Cause rejection() {
        return failureOf(Code.code(STORED));
    }

    private static Cause rejected() {
        return failureOf(RowDecodeError.guard("code", Code.code(STORED)));
    }

    private static Cause failureOf(Result<?> result) {
        return result.fold(cause -> cause,
                           value -> Causes.cause("unexpectedly decoded " + value));
    }
}
