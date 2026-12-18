package org.pragmatica.storage;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;


/// Compression-related error hierarchy.
public sealed interface CompressionError extends Cause {
    record CompressionFailed(Throwable cause) implements CompressionError {
        @Override
        public String message() {
            return "Compression failed: " + Causes.fromThrowable(cause).message();
        }

        @Override
        public String clientMessage() {
            return "Compression failed: " + Causes.fromThrowable(cause).clientMessage();
        }
    }

    record DecompressionFailed(Throwable cause) implements CompressionError {
        @Override
        public String message() {
            return "Decompression failed: " + Causes.fromThrowable(cause).message();
        }

        @Override
        public String clientMessage() {
            return "Decompression failed: " + Causes.fromThrowable(cause).clientMessage();
        }
    }
}
