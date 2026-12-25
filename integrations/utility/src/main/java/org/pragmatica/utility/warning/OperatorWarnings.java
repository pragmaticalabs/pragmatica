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
package org.pragmatica.utility.warning;

import java.util.Arrays;
import java.util.function.UnaryOperator;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.helpers.MessageFormatter;

import static org.pragmatica.lang.Result.lift;
import static org.pragmatica.lang.Unit.unit;


/// Reports an operator warning to both the log and the cluster event log, from one call site (#1574).
///
/// The log comes first and is unconditional. Warnings tend to fire exactly when the event log cannot
/// take them, for example during quorum loss, bootstrap or an event-stream outage. So the log line is
/// the floor, and the emitted event is an addition to it. The site's existing `{}` template is kept
/// word for word, prefixed with `[code]`, so a log search on either the old text or the code still finds
/// the line.
public sealed interface OperatorWarnings {
    /// Logs the warning at the level its code declares, then offers it to `sink`.
    ///
    /// **The two sides read a failure differently (#4109).** The sink's event is served by `GET /api/events`, so pass
    /// the [Cause] or [Throwable] itself, never its text: the log line gets [Cause#message()] (a throwable's
    /// `toString()`), the event gets [Cause#clientMessage()] (a throwable's fixed client text). Every other argument
    /// reads the same on both sides.
    ///
    /// **It does not block on emission.** Every [OperatorWarningSink] either discards the warning or
    /// enqueues it onto a bounded hand-off queue and returns (#1617 R2), so the caller's thread never runs
    /// the publisher. A full queue drops the event, never the log line.
    ///
    /// **It never throws a non-fatal exception.** A sink that throws is logged at WARN and the event is
    /// dropped. That is forward recovery: the log line written just before it is the report, and nothing
    /// is retried. A `VirtualMachineError` is rethrown by design: `Result.lift` calls `rethrowIfFatal`,
    /// because a JVM in that state must not carry on as if a warning had been handled.
    ///
    /// Throttling is the aggregator's concern, because only the node's aggregator knows the window. So
    /// every call logs, and only the emit is rate-limited.
    static Unit raise(Logger log,
                      OperatorWarningSink sink,
                      OperatorWarningCode code,
                      String subject,
                      String template,
                      Object... args) {
        logWarning(log, warning(code, subject, template, args, OperatorWarnings::logText));

        return emit(log, sink, event(code, subject, template, args));
    }

    /// The warning as [#raise] hands it to the sink, for a caller that also keeps it.
    static OperatorWarning event(OperatorWarningCode code, String subject, String template, Object... args) {
        return warning(code, subject, template, args, OperatorWarnings::clientText);
    }

    /// For a failure's text that is stored and raised later from the stored string (#4109). The raise no longer holds the
    /// cause, so what the client text leaves out is written to the node log here; nothing is logged when it leaves nothing out.
    static String recordedText(Cause cause) {
        var text = cause.clientMessage();

        if (!text.equals(cause.message())) {
            LoggerFactory.getLogger(OperatorWarnings.class).warn("Recorded as '{}': {}", text, cause.message());
        }

        return text;
    }

    private static OperatorWarning warning(OperatorWarningCode code,
                                           String subject,
                                           String template,
                                           Object[] args,
                                           UnaryOperator<Object> rendering) {
        var rendered = Arrays.stream(args).map(rendering).toArray();

        return OperatorWarning.operatorWarning(code,
                                               subject,
                                               MessageFormatter.arrayFormat(template, rendered).getMessage());
    }

    private static Object logText(Object argument) {
        return switch (argument) {
            case Cause cause -> cause.message();
            case Throwable thrown -> thrown.toString();
            case null, default -> argument;
        };
    }

    private static Object clientText(Object argument) {
        return switch (argument) {
            case Cause cause -> cause.clientMessage();
            case Throwable thrown -> Causes.fromThrowable(thrown).clientMessage();
            case null, default -> argument;
        };
    }

    /// An argument for [#raise] whose two readings are composed by the caller: `message` for the log, `clientMessage`
    /// for the event.
    record SplitText(String message, String clientMessage) implements Cause {
        public static SplitText splitText(String message, String clientMessage) {
            return new SplitText(message, clientMessage);
        }

        /// Fixed text around a cause: the log reads the cause's message, the event its client text.
        public static SplitText splitText(String before, Cause cause, String after) {
            return splitText(before + cause.message() + after, before + cause.clientMessage() + after);
        }
    }

    private static Unit emit(Logger log, OperatorWarningSink sink, OperatorWarning warning) {
        return lift(Causes::fromThrowable,
                    () -> sink.accept(warning)).onFailure(cause -> log.warn("[{}] operator warning for {} not emitted, the log line stands: {}",
                                                                            warning.code().code(),
                                                                            warning.subject(),
                                                                            cause.message()))
                   .or(unit());
    }

    private static Unit logWarning(Logger log, OperatorWarning warning) {
        switch (warning.code().level()) {
            case INFO -> log.info("[{}] {}",
                                  warning.code().code(),
                                  warning.message());
            case WARNING -> log.warn("[{}] {}",
                                     warning.code().code(),
                                     warning.message());
            case CRITICAL -> log.error("[{}] {}",
                                       warning.code().code(),
                                       warning.message());
        }

        return unit();
    }

    record unused() implements OperatorWarnings {}
}
