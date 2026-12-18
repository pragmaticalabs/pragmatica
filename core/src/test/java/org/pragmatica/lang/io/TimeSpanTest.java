package org.pragmatica.lang.io;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.lang.io.TimeSpan.TimeSpanError;

import java.time.Duration;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

class TimeSpanTest {

    @Test
    void testRandomization() {
        testForScale(timeSpan(1).millis(), 0.1);
        testForScale(timeSpan(1).millis(), 0.2);
        testForScale(timeSpan(1).millis(), 0.3);
        testForScale(timeSpan(1).millis(), 0.4);
        testForScale(timeSpan(1).millis(), 0.5);
        testForScale(timeSpan(1).millis(), 0.6);
        testForScale(timeSpan(1).millis(), 0.7);
        testForScale(timeSpan(1).millis(), 0.8);
        testForScale(timeSpan(1).millis(), 0.9);
    }

    private static void testForScale(TimeSpan timeSpan, double scale) {
        var nominalNanos = timeSpan.nanos();

        var values = IntStream.range(0, 10000)
                .mapToObj(_ -> timeSpan.randomize(scale))
                .toList();

        var min = values.stream().mapToLong(TimeSpan::nanos).min().orElseThrow();
        var max = values.stream().mapToLong(TimeSpan::nanos).max().orElseThrow();

        System.out.println("Min: " + min + " Max: " + max + " Nominal: " + nominalNanos);

        assertTrue(min >= nominalNanos - nominalNanos * scale);
        assertTrue(max <= nominalNanos + nominalNanos * scale);
        assertTrue(min < nominalNanos);
        assertTrue(max > nominalNanos);
    }

    @Nested
    class SuccessfulParsing {

        @Test
        void timeSpan_succeeds_forMilliseconds() {
            timeSpan("100ms")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(100, ts.millis()));
        }

        @Test
        void timeSpan_succeeds_forSeconds() {
            timeSpan("5s")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(5000, ts.millis()));
        }

        @Test
        void timeSpan_succeeds_forMinutes() {
            timeSpan("2m")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(120, ts.duration().toSeconds()));
        }

        @Test
        void timeSpan_succeeds_forHours() {
            timeSpan("3h")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(3 * 60 * 60, ts.duration().toSeconds()));
        }

        @Test
        void timeSpan_succeeds_forDays() {
            timeSpan("2d")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(2 * 24 * 60 * 60, ts.duration().toSeconds()));
        }

        @Test
        void timeSpan_succeeds_forMicroseconds() {
            timeSpan("500us")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(500_000, ts.nanos()));
        }

        @Test
        void timeSpan_succeeds_forNanoseconds() {
            timeSpan("1000ns")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(1000, ts.nanos()));
        }

        @Test
        void timeSpan_succeeds_forComplexDuration() {
            // 1d16h10m18s = 1 day + 16 hours + 10 minutes + 18 seconds
            var expected = Duration.ofDays(1)
                                   .plusHours(16)
                                   .plusMinutes(10)
                                   .plusSeconds(18);

            timeSpan("1d16h10m18s")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(expected, ts.duration()));
        }

        @Test
        void timeSpan_succeeds_forComplexDurationWithWhitespace() {
            var expected = Duration.ofDays(1)
                                   .plusHours(16)
                                   .plusMinutes(10)
                                   .plusSeconds(18);

            timeSpan("1d 16h 10m 18s")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(expected, ts.duration()));
        }

        @Test
        void timeSpan_succeeds_forMixedUnits() {
            // 1s500ms = 1500 milliseconds
            timeSpan("1s500ms")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(1500, ts.millis()));
        }

        @Test
        void timeSpan_succeeds_forPlainNumberAsSeconds() {
            timeSpan("100")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(100_000, ts.millis()));
        }

        @Test
        void timeSpan_succeeds_forPlainZeroAsSeconds() {
            timeSpan("0")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(0, ts.millis()));
        }

        @Test
        void timeSpan_succeeds_forZeroValues() {
            timeSpan("0s")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(0, ts.millis()));
        }

        @Test
        void timeSpan_succeeds_forLargeValues() {
            timeSpan("365d")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(365L * 24 * 60 * 60, ts.duration().toSeconds()));
        }

        @Test
        void timeSpan_succeeds_withLeadingWhitespace() {
            timeSpan("  100ms")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(100, ts.millis()));
        }

        @Test
        void timeSpan_succeeds_withTrailingWhitespace() {
            timeSpan("100ms  ")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(100, ts.millis()));
        }

        @Test
        void timeSpan_succeeds_forEquivalentDurations() {
            var expectedMillis = 86400000L;

            timeSpan("1d")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(expectedMillis, ts.millis()));

            timeSpan("24h")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(expectedMillis, ts.millis()));

            timeSpan("1440m")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(expectedMillis, ts.millis()));

            timeSpan("86400s")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(expectedMillis, ts.millis()));

            timeSpan("86400000ms")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(expectedMillis, ts.millis()));
        }

        @Test
        void timeSpan_succeeds_forAllUnitsCombo() {
            var expected = Duration.ofDays(1)
                                   .plusHours(2)
                                   .plusMinutes(3)
                                   .plusSeconds(4)
                                   .plusMillis(5)
                                   .plusNanos(6_007L); // 6us + 7ns

            timeSpan("1d2h3m4s5ms6us7ns")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(expected, ts.duration()));
        }
    }

    @Nested
    class FailureCases {

        @Test
        void timeSpan_fails_forNullInput() {
            timeSpan(null)
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertEquals(TimeSpanError.General.NULL_INPUT, cause));
        }

        @Test
        void timeSpan_fails_forEmptyInput() {
            timeSpan("")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertEquals(TimeSpanError.General.EMPTY_INPUT, cause));
        }

        @Test
        void timeSpan_fails_forWhitespaceOnlyInput() {
            timeSpan("   ")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertEquals(TimeSpanError.General.EMPTY_INPUT, cause));
        }

        @Test
        void timeSpan_fails_forInvalidUnit() {
            timeSpan("100x")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidComponent.class, cause));
        }

        @Test
        void timeSpan_fails_forUnitOnly() {
            timeSpan("ms")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidComponent.class, cause));
        }

        @Test
        void timeSpan_fails_forNegativeValue() {
            timeSpan("-100ms")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidComponent.class, cause));
        }

        @Test
        void timeSpan_fails_forDecimalValue() {
            timeSpan("1.5s")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidComponent.class, cause));
        }

        @Test
        void timeSpan_fails_forInvalidFormats() {
            timeSpan("abc")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidComponent.class, cause));

            timeSpan("hello")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidComponent.class, cause));

            timeSpan("one second")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidComponent.class, cause));

            timeSpan("1 second")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidComponent.class, cause));
        }

        @Test
        void timeSpan_fails_forMixedValidAndInvalid() {
            timeSpan("1s2x")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidComponent.class, cause));
        }
    }

    @Nested
    class DurationAccess {

        @Test
        void duration_returnsCorrectValue() {
            var expected = Duration.ofMillis(100);

            timeSpan("100ms")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(expected, ts.duration()));
        }

        @Test
        void nanos_returnsCorrectValue() {
            timeSpan("1ms")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(1_000_000, ts.nanos()));
        }

        @Test
        void millis_returnsCorrectValue() {
            timeSpan("1s")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(1000, ts.millis()));
        }

        @Test
        void durationSeconds_returnsCorrectValue() {
            timeSpan("1m")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(60, ts.duration().toSeconds()));
        }
    }

    @Nested
    class EdgeCases {

        @Test
        void timeSpan_succeeds_forRepeatedUnits() {
            // 1s1s = 2s (accumulates)
            timeSpan("1s1s")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(2000, ts.millis()));
        }

        @Test
        void timeSpan_succeeds_forVeryLargeDuration() {
            timeSpan("9999999999ns")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(9999999999L, ts.nanos()));
        }

        @Test
        void timeSpan_succeeds_forMultipleWhitespace() {
            timeSpan("1d   2h      3m")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> {
                        var expected = Duration.ofDays(1).plusHours(2).plusMinutes(3);
                        assertEquals(expected, ts.duration());
                    });
        }

        @Test
        void timeSpan_succeeds_forOutOfOrderUnits() {
            // Units in non-standard order (seconds before days) - accumulates correctly
            timeSpan("5s3d")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> {
                        var expected = Duration.ofDays(3).plusSeconds(5);
                        assertEquals(expected, ts.duration());
                    });
        }

        @Test
        void timeSpan_fails_forOverflow() {
            // Very large number that overflows Long.parseLong
            timeSpan("99999999999999999999999d")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidValue.class, cause));
        }

        @Test
        void timeSpan_fails_forUppercaseUnits() {
            // Units are case-sensitive - uppercase should fail
            timeSpan("100MS")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidComponent.class, cause));
        }

        @Test
        void timeSpan_verifyErrorMessages() {
            // Verify InvalidComponent error message format
            timeSpan("100x")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> {
                        assertInstanceOf(TimeSpanError.InvalidComponent.class, cause);
                        assertTrue(cause.message().contains("100x"));
                    });

            // Verify InvalidValue error message format
            timeSpan("99999999999999999999999d")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> {
                        assertInstanceOf(TimeSpanError.InvalidValue.class, cause);
                        assertTrue(cause.message().contains("99999999999999999999999"));
                    });
        }
    }

    @Nested
    class RangeRefusal {

        @Test
        void timeSpan_errorMessages_unchanged() {
            assertEquals("Input cannot be null", TimeSpanError.General.NULL_INPUT.message());
            assertEquals("Input cannot be empty", TimeSpanError.General.EMPTY_INPUT.message());
            assertEquals("Invalid duration component: 100x", TimeSpanError.InvalidComponent.invalidComponent("100x").message());
            assertEquals("Invalid value '99999999999999999999' for unit 'd'",
                         TimeSpanError.InvalidValue.invalidValue("99999999999999999999", "d").message());
            assertEquals("Duration exceeds ±292 years: 106752d", TimeSpanError.OutOfRange.outOfRange("106752d").message());
        }

        // floor(Long.MAX_VALUE / unit) succeeds with exactly count x unit ns; one more is refused.
        @ParameterizedTest
        @CsvSource({
                "9223372036,         1000000000, 9223372037",
                "9223372036s,        1000000000, 9223372037s",
                "9223372036854ms,       1000000, 9223372036855ms",
                "9223372036854775us,       1000, 9223372036854776us",
                "153722867m,        60000000000, 153722868m",
                "2562047h,        3600000000000, 2562048h",
                "106751d,        86400000000000, 106752d"
        })
        void timeSpan_unitBoundary_table(String succeeds, long unitNanos, String fails) {
            var count = Long.parseLong(succeeds.replaceAll("\\D", ""));

            timeSpan(succeeds)
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(Math.multiplyExact(count, unitNanos), ts.nanos()));

            timeSpan(fails)
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.OutOfRange.class, cause));
        }

        @Test
        void timeSpan_unitBoundary_nanosecondsCountItselfOverflows() {
            timeSpan("9223372036854775807ns")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(Long.MAX_VALUE, ts.nanos()));

            timeSpan("9223372036854775808ns")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidValue.class, cause));
        }

        @Test
        void timeSpan_fails_outOfRange_forCountOverflow() {
            timeSpan("9223372036854775807d")
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.OutOfRange.class, cause));
        }

        @ParameterizedTest
        @CsvSource({"106751d106751d", "9223372036854775807ns1ns"})
        void timeSpan_fails_outOfRange_forSumOverflow(String text) {
            timeSpan(text)
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.OutOfRange.class, cause));
        }

        @ParameterizedTest
        @CsvSource({"99999999999999999999", "99999999999999999999d"})
        void timeSpan_fails_invalidValue_forTwentyDigitCount(String text) {
            timeSpan(text)
                    .onSuccessRun(Assertions::fail)
                    .onFailure(cause -> assertInstanceOf(TimeSpanError.InvalidValue.class, cause));
        }
    }

    @Nested
    class ToStringFormatting {

        @Test
        void toString_formatsSimpleDuration() {
            timeSpan("100ms")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals("100ms", ts.toString()));
        }

        @Test
        void toString_formatsComplexDuration() {
            timeSpan("1d 2h 3m 4s")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals("1d2h3m4s", ts.toString()));
        }

        @Test
        void toString_formatsZeroDuration() {
            timeSpan("0s")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals("0s", ts.toString()));
        }

        @Test
        void toString_omitsZeroComponents() {
            timeSpan("1h30m")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals("1h30m", ts.toString()));
        }

        @Test
        void toString_includesSubsecondUnits() {
            timeSpan("1s500ms250us125ns")
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals("1s500ms250us125ns", ts.toString()));
        }

        @ParameterizedTest
        @CsvSource({
                "0,                         0s",
                "1,                         1ns",
                "999,                       999ns",
                "1000,                      1us",
                "1000000,                   1ms",
                "1000000000,                1s",
                "60000000000,               1m",
                "3600000000000,             1h",
                "86400000000000,            1d",
                "93784005006007,            1d2h3m4s5ms6us7ns",
                "-5000000000,               -5s",
                "9223372036854775807,       106751d23h47m16s854ms775us807ns",
                "-9223372036854775808,      -106751d23h47m16s854ms775us808ns"
        })
        void toString_rendersHumanForm(long nanos, String expected) {
            assertEquals(expected, timeSpan(nanos).nanos().toString());
        }

        @ParameterizedTest
        @ValueSource(strings = {"0", "1ns", "999ns", "1us", "1ms", "1s", "1m", "1h", "1d", "1d2h3m4s5ms6us7ns", "9223372036854775807ns",
                "106751d23h47m16s854ms775us807ns", "100ms", "5s", "2m", "3h", "2d", "500us", "1000ns", "1d16h10m18s", "1d 16h 10m 18s",
                "1s500ms", "100", "365d", "  100ms", "100ms  ", "1440m", "86400s", "86400000ms", "1s1s", "9999999999ns", "5s3d"})
        void toString_roundTripsThroughParser(String text) {
            timeSpan(text)
                    .onFailureRun(Assertions::fail)
                    .onSuccess(ts -> assertEquals(success(ts), timeSpan(ts.toString())));
        }
    }
}
