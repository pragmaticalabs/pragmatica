/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.swim;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;


/// Error types for the SWIM protocol module.
public sealed interface SwimError extends Cause {
    /// Fixed-message errors.
    enum General implements SwimError {
        TRANSPORT_NOT_STARTED("Transport has not been started"),
        PROTOCOL_ALREADY_RUNNING("Protocol is already running"),
        PROTOCOL_NOT_RUNNING("Protocol is not running"),
        NO_MEMBERS_AVAILABLE("No members available for probing"),
        CALL_FROM_INSIDE_TASK("A waiting SerialExecutor test seam (call) from inside a task would wait on itself");
        private final String message;
        General(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// Transport-level failure wrapping an underlying exception.
    record TransportFailure(Throwable cause) implements SwimError {
        @Override
        public String message() {
            return "Transport failure: " + Causes.fromThrowable(cause);
        }

        @Override
        public String clientMessage() {
            return "SWIM transport failure";
        }
    }

    /// Transport shutdown did not complete within its bound (#929). Distinct from
    /// [`TransportFailure`] because nothing threw: the wait simply ran out while the event loop was
    /// still wedged. Reported instead of the pre-#929 unconditional "SWIM transport stopped" log,
    /// which claimed success on exactly this path.
    record ShutdownTimeout(String stage, long timeoutMs) implements SwimError {
        @Override
        public String message() {
            return "SWIM transport " + stage + " did not complete within " + timeoutMs + " ms";
        }
    }

    /// Transport shutdown was INTERRUPTED before completing (#929). The interrupt flag is
    /// re-asserted by the caller; this reports that the shutdown was aborted, not finished.
    record ShutdownInterrupted(String stage) implements SwimError {
        @Override
        public String message() {
            return "SWIM transport " + stage + " was interrupted before completing";
        }
    }

    /// Transport shutdown COMPLETED but failed (#929 verification round 1). Netty's
    /// `Future.await(long)` returns true when the future is DONE, whatever its outcome, so a close or
    /// group shutdown that completes exceptionally is a third case — distinct from both
    /// [`ShutdownTimeout`] and [`ShutdownInterrupted`]. The pre-#929 `.sync()` rethrew this cause;
    /// reporting it as success would have been a NEW dishonesty in the property part 3 exists to
    /// establish.
    record ShutdownFailed(String stage, Throwable cause) implements SwimError {
        @Override
        public String message() {
            return "SWIM transport " + stage + " failed: " + Causes.fromThrowable(cause);
        }

        @Override
        public String clientMessage() {
            return "SWIM transport shutdown failed";
        }
    }

    /// Serialization failure.
    record SerializationFailure(Throwable cause) implements SwimError {
        @Override
        public String message() {
            return "Serialization failure: " + Causes.fromThrowable(cause);
        }

        @Override
        public String clientMessage() {
            return "SWIM serialization failure";
        }
    }
}
