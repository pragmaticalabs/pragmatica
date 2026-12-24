package org.pragmatica.jbct.format;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #4081 (O-1219-4081): an I/O failure keeps the exception's text in `message()` for the build log and hides it from `clientMessage()`.
class HoldsThrowableFormatTest {
    private static final String SENTINEL = "SENTINEL-4081-format-exception-text";

    @Test
    void ioFailed_clientMessageNeverCarriesTheExceptionMessage() {
        var error = new FormattingError.IoFailed("Foo.java", new IllegalStateException(SENTINEL));

        assertThat(error.message()).contains(SENTINEL);
        assertThat(error.clientMessage()).doesNotContain(SENTINEL);
    }
}
