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
 *
 */
package org.pragmatica.lang.io;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Tuple.Tuple2;
import org.pragmatica.lang.Verify.Is;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Tuple.tuple;


/// Representation of time span.
///
/// A time span can be built from numbers (see [#timeSpan(long)]) or parsed from human-friendly text
/// (see [#timeSpan(String)]). Supported units:
/// - `d` - days
/// - `h` - hours
/// - `m` - minutes
/// - `s` - seconds
/// - `ms` - milliseconds
/// - `us` - microseconds
/// - `ns` - nanoseconds
///
/// Examples:
/// - "100ms" - 100 milliseconds
/// - "1d16h10m18s" - 1 day, 16 hours, 10 minutes, 18 seconds
/// - "1d 16h 10m 18s" - same as above (whitespace allowed between components)
/// - "500us" - 500 microseconds
/// - "1s500ms" - 1.5 seconds
public sealed interface TimeSpan extends Comparable<TimeSpan> {
    /// Time span value represented as number of nanoseconds.
    ///
    /// @return time span in nanoseconds
    long nanos();

    /// Time span value represented as number of microseconds.
    ///
    /// @return time span in microseconds
    default long micros() {
        return TimeUnit.NANOSECONDS.toMicros(nanos());
    }

    /// Time span value represented as number of milliseconds.
    ///
    /// @return time span in milliseconds
    default long millis() {
        return TimeUnit.NANOSECONDS.toMillis(nanos());
    }

    /// Create a time span as a sum of current time span and provided argument.
    default TimeSpan plus(TimeSpan other) {
        return new TimeSpanImpl(nanos() + other.nanos());
    }

    /// Create a time span as a sum of current time span and provided argument.
    default TimeSpan plus(long value) {
        return plus(value, TimeUnit.NANOSECONDS);
    }

    /// Create a time span as a sum of current time span and provided argument.
    default TimeSpan plus(long value, TimeUnit unit) {
        return new TimeSpanImpl(nanos() + unit.toNanos(value));
    }

    long NANOS_IN_SECOND = TimeUnit.SECONDS.toNanos(1);

    long MILLIS_IN_SECOND = TimeUnit.MILLISECONDS.toNanos(1);

    /// Time span value represented as number of whole seconds and remaining nanoseconds. This representation is compatible with many use cases, for
    /// example, with [Duration] (see [#duration()]).
    ///
    /// @return time span represented as tuple containing number of seconds and remaining nanoseconds
    default Tuple2<Long, Integer> secondsAndNanos() {
        return tuple(nanos() / NANOS_IN_SECOND, (int)(nanos() % NANOS_IN_SECOND));
    }

    /// Time span value represented as number of whole milliseconds and remaining nanoseconds. This representation is compatible with many use cases, for
    /// example, with [span represented as a tuple containing the number of milliseconds and remaining nanoseconds][#sleep(long,int).time]
    default Tuple2<Long, Integer> millisAndNanos() {
        return tuple(nanos() / MILLIS_IN_SECOND, (int)(nanos() % MILLIS_IN_SECOND));
    }

    /// Time span value represented as [Duration].
    ///
    /// @return time span as [Duration]
    default Duration duration() {
        return secondsAndNanos().map(Duration::ofSeconds);
    }

    @Override
    default int compareTo(TimeSpan o) {
        return Long.compare(nanos(), o.nanos());
    }

    /// Sleep for this time span duration.
    /// <p>
    /// If interrupted, restores the interrupt flag and returns immediately.
    @Contract
    default void sleep() {
        try {
            Thread.sleep(millis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    default TimeSpan randomize(double scale) {
        var random = (long)((Math.random() - 0.5) * 2.0 * scale * nanos());

        return TimeSpan.timeSpan(random + nanos()).nanos();
    }

    static TimeSpan fromDuration(Duration duration) {
        return TimeSpan.timeSpan(duration.toNanos()).nanos();
    }

    /// Create an instance of time span builder.
    ///
    /// @param value initial value passed to builder.
    ///
    /// @return builder instance
    static TimeSpanBuilder timeSpan(long value) {
        return () -> value;
    }

    /// Parse a human-friendly duration string.
    ///
    /// The input is stripped and all inner whitespace is removed. A string of digits only is a number
    /// of seconds (`"30"` is 30 s). Otherwise the input is a sequence of `(\d+)(ns|us|ms|d|h|m|s)`
    /// components. Units are case-sensitive (`"100MS"` is an [TimeSpanError.InvalidComponent]),
    /// repeated units add up (`"1s1s"` is 2 s) and the order is free (`"5s3d"`).
    ///
    /// The parse succeeds if and only if every count fits a `long` and the exact sum lies in
    /// `[0, Long.MAX_VALUE]` nanoseconds (about 292 years). A count that does not fit a `long` is an
    /// [TimeSpanError.InvalidValue]; any other overflow is an [TimeSpanError.OutOfRange]. The result is
    /// never clamped.
    ///
    /// @param text the duration string to parse
    ///
    /// @return the parsed time span, or the typed parsing failure
    static Result<TimeSpan> timeSpan(String text) {
        return option(text).toResult(TimeSpanError.General.NULL_INPUT)
                     .map(String::strip)
                     .map(TimeSpan::compact)
                     .flatMap(TimeSpan::interpret);
    }

    /// Failures of [#timeSpan(String)].
    sealed interface TimeSpanError extends Cause {
        /// Fixed-text failures.
        enum General implements TimeSpanError {
            NULL_INPUT("Input cannot be null"),
            EMPTY_INPUT("Input cannot be empty");
            private final String message;
            General(String message) {
                this.message = message;
            }
            @Override
            public String message() {
                return message;
            }
        }

        /// The text between or after components is not a `count` + `unit` pair.
        record InvalidComponent(String component, String message) implements TimeSpanError {
            static final Fn1<InvalidComponent, String> FACTORY = Causes.forOneValue("Invalid duration component: %s",
                                                                                    InvalidComponent::new);

            /// Create the failure for an unparseable component.
            ///
            /// @param component the offending text
            /// @return the typed failure
            public static InvalidComponent invalidComponent(String component) {
                return FACTORY.apply(component);
            }
        }

        /// A component count does not fit a `long`.
        record InvalidValue(String value, String unit, String message) implements TimeSpanError {
            static final Fn2<InvalidValue, String, String> FACTORY = Causes.forTwoValues("Invalid value '%s' for unit '%s'",
                                                                                         InvalidValue::new);

            /// Create the failure for a count that is not a `long`.
            ///
            /// @param value the count text
            /// @param unit the unit the count was given in
            /// @return the typed failure
            public static InvalidValue invalidValue(String value, String unit) {
                return FACTORY.apply(value, unit);
            }
        }

        /// The total does not lie in `[0, Long.MAX_VALUE]` nanoseconds.
        record OutOfRange(String text, String message) implements TimeSpanError {
            static final Fn1<OutOfRange, String> FACTORY = Causes.forOneValue("Duration exceeds ±292 years: %s",
                                                                              OutOfRange::new);

            /// Create the failure for a total beyond the representable range.
            ///
            /// @param text the normalised input
            /// @return the typed failure
            public static OutOfRange outOfRange(String text) {
                return FACTORY.apply(text);
            }
        }
    }

    private static String compact(String stripped) {
        return stripped.replaceAll("\\s+", "");
    }

    private static Result<TimeSpan> interpret(String normalized) {
        return Is.empty(normalized)
               ? TimeSpanError.General.EMPTY_INPUT.result()
               : parseComponents(asComponents(normalized));
    }

    // A bare integer is one component with unit seconds, so it takes the same path as "<n>s".
    private static String asComponents(String normalized) {
        return Is.matches(normalized, "\\d+")
               ? normalized + "s"
               : normalized;
    }

    // One pass over the components. Each term goes through addTerm, so the bare-number form
    // (rewritten to "<n>s" above) and the explicit forms share one arithmetic path.
    private static Result<TimeSpan> parseComponents(String text) {
        var matcher = Pattern.compile("(\\d+)(ns|us|ms|d|h|m|s)").matcher(text);
        Result<Long> total = success(0L);
        var lastEnd = 0;

        while (total.isSuccess() && matcher.find()) {
            total = addComponent(total, text, lastEnd, matcher);
            lastEnd = matcher.end();
        }

        var consumed = lastEnd;

        return total.flatMap(sum -> finish(sum, text, consumed));
    }

    private static Result<Long> addComponent(Result<Long> total, String text, int lastEnd, Matcher matcher) {
        return matcher.start() != lastEnd
               ? TimeSpanError.InvalidComponent.invalidComponent(text.substring(lastEnd, matcher.start())).result()
               : total.flatMap(sum -> addTerm(sum, matcher.group(1), matcher.group(2), text));
    }

    private static Result<TimeSpan> finish(long sum, String text, int consumed) {
        return consumed == text.length()
               ? success(new TimeSpanImpl(sum))
               : TimeSpanError.InvalidComponent.invalidComponent(text.substring(consumed)).result();
    }

    private static Result<Long> addTerm(long sum, String count, String unit, String text) {
        return Number.parseLong(count)
                     .mapError(_ -> TimeSpanError.InvalidValue.invalidValue(count, unit))
                     .flatMap(value -> exactSum(sum,
                                                value,
                                                unitNanos(unit),
                                                text));
    }

    // The one place both exact operations sit: any ArithmeticException here is the range refusal.
    // Never use TimeUnit.toNanos or the TimeSpanBuilder units here: both saturate at Long.MAX_VALUE.
    private static Result<Long> exactSum(long sum, long count, long unitNanos, String text) {
        return Result.lift(_ -> TimeSpanError.OutOfRange.outOfRange(text),
                           () -> Math.addExact(sum, Math.multiplyExact(count, unitNanos)));
    }

    // The component pattern admits exactly these seven unit symbols; "ns" is the default arm.
    private static long unitNanos(String unit) {
        return switch (unit) {
            case "d" -> 86_400_000_000_000L;
            case "h" -> 3_600_000_000_000L;
            case "m" -> 60_000_000_000L;
            case "s" -> 1_000_000_000L;
            case "ms" -> 1_000_000L;
            case "us" -> 1_000L;
            default -> 1L;
        };
    }

    // Human form: components d, h, m, s, ms, us, ns, zero components omitted, "0s" for zero. A negative
    // value is "-" followed by the form of its magnitude. Long.MIN_VALUE has no positive counterpart, so
    // magnitudes are handled as unsigned 64-bit values.
    // Inverse of timeSpan(String) for non-negative values only, by design: the grammar has no sign, so the
    // "-" form is output-only and the parser refuses it as an InvalidComponent.
    private static String format(long nanos) {
        return nanos < 0
               ? "-" + formatMagnitude(-nanos)
               : formatMagnitude(nanos);
    }

    private static String formatMagnitude(long unsignedNanos) {
        var sizes = new long[]{86_400_000_000_000L, 3_600_000_000_000L, 60_000_000_000L, 1_000_000_000L, 1_000_000L, 1_000L, 1L};
        var symbols = new String[]{"d", "h", "m", "s", "ms", "us", "ns"};
        var builder = new StringBuilder();
        var rest = unsignedNanos;

        for (var i = 0; i < sizes.length; i++) {
            var count = Long.divideUnsigned(rest, sizes[i]);

            rest = Long.remainderUnsigned(rest, sizes[i]);
            if (count != 0) {
                builder.append(count).append(symbols[i]);
            }
        }

        return builder.isEmpty()
               ? "0s"
               : builder.toString();
    }

    record TimeSpanImpl(long nanos) implements TimeSpan {
        @Override
        public String toString() {
            return format(nanos);
        }
    }

    /// Fluent interval conversion builder
    interface TimeSpanBuilder {
        long value();

        /// Create [TimeSpan] instance by interpreting value as nanoseconds.
        ///
        /// @return Created instance
        default TimeSpan nanos() {
            return new TimeSpanImpl(value());
        }

        /// Create [TimeSpan] instance by interpreting value as microseconds.
        ///
        /// @return Created instance
        default TimeSpan micros() {
            return new TimeSpanImpl(TimeUnit.MICROSECONDS.toNanos(value()));
        }

        /// Create [TimeSpan] instance by interpreting value as milliseconds.
        ///
        /// @return Created instance
        default TimeSpan millis() {
            return new TimeSpanImpl(TimeUnit.MILLISECONDS.toNanos(value()));
        }

        /// Create [TimeSpan] instance by interpreting value as seconds.
        ///
        /// @return Created instance
        default TimeSpan seconds() {
            return new TimeSpanImpl(TimeUnit.SECONDS.toNanos(value()));
        }

        /// Create [TimeSpan] instance by interpreting value as minutes.
        ///
        /// @return Created instance
        default TimeSpan minutes() {
            return new TimeSpanImpl(TimeUnit.MINUTES.toNanos(value()));
        }

        /// Create [TimeSpan] instance by interpreting value as hours.
        ///
        /// @return Created instance
        default TimeSpan hours() {
            return new TimeSpanImpl(TimeUnit.HOURS.toNanos(value()));
        }

        /// Create [TimeSpan] instance by interpreting value as days.
        ///
        /// @return Created instance
        default TimeSpan days() {
            return new TimeSpanImpl(TimeUnit.DAYS.toNanos(value()));
        }
    }
}
