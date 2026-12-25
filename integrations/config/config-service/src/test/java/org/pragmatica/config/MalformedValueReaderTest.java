package org.pragmatica.config;

import java.util.Map;

import org.pragmatica.config.source.MapConfigSource;
import org.pragmatica.config.source.TomlConfigSource;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.config.ProviderBasedConfigService.providerBasedConfigService;
import static org.assertj.core.api.Assertions.assertThat;


/// #1098 — a value that is PRESENT but UNPARSEABLE must not read the same as a key that was never
/// configured. Every typed reader answers `Result<Option<T>>`: absent → `Success(None)`, malformed
/// → a [ConfigError.TypeMismatch] naming the key, never the value. Before #1098 every probe here
/// read `None()` (or, for booleans, a silently coerced `false`), which is exactly what let a
/// caller's default apply without a word.
class MalformedValueReaderTest {
    private static ConfigSource source(Map<String, String> values) {
        return MapConfigSource.mapConfigSource("test-source", values).unwrap();
    }

    private static ConfigService service(Map<String, String> values) {
        return providerBasedConfigService(ConfigurationProvider.builder().withSource(source(values)).build());
    }

    private static void assertRefusedNamingTheKeyOnly(Result<?> read, String key, String raw) {
        assertThat(read.isFailure()).describedAs("%s=\"%s\" must be refused, not read as %s", key, raw, read).isTrue();
        read.onFailure(cause -> {
            assertThat(cause).isInstanceOf(ConfigError.TypeMismatch.class);
            assertThat(cause.message()).contains(key)
                      .contains("got a text of " + raw.length() + " characters");
            assertThat(cause.message() + cause).doesNotContain(raw);
        });
    }

    @Nested
    class ConfigSourceReaders {
        @Test
        void getInt_malformedValue_isRefusedNamingTheKeyOnly() {
            assertRefusedNamingTheKeyOnly(source(Map.of("server.port", "80x")).getInt("server.port"),
                                           "server.port",
                                           "80x");
        }

        @Test
        void getLong_malformedValue_isRefusedNamingTheKeyOnly() {
            assertRefusedNamingTheKeyOnly(source(Map.of("pool.size", "twelve")).getLong("pool.size"),
                                           "pool.size",
                                           "twelve");
        }

        @Test
        void getDouble_malformedValue_isRefusedNamingTheKeyOnly() {
            assertRefusedNamingTheKeyOnly(source(Map.of("pool.ratio", "half")).getDouble("pool.ratio"),
                                           "pool.ratio",
                                           "half");
        }

        @Test
        void getBoolean_malformedValue_isRefusedNamingTheKeyOnly() {
            assertRefusedNamingTheKeyOnly(source(Map.of("server.secure", "yes")).getBoolean("server.secure"),
                                           "server.secure",
                                           "yes");
        }

        /// Control: absent stays absent, as `Success(None)`.
        @Test
        void absentKey_isSuccessNone() {
            assertThat(source(Map.of()).getInt("server.port")).isEqualTo(Result.success(Option.none()));
            assertThat(source(Map.of()).getLong("pool.size")).isEqualTo(Result.success(Option.none()));
            assertThat(source(Map.of()).getDouble("pool.ratio")).isEqualTo(Result.success(Option.none()));
            assertThat(source(Map.of()).getBoolean("server.secure")).isEqualTo(Result.success(Option.none()));
        }

        /// Control: well-formed values parse, booleans in any case.
        @Test
        void wellFormedValue_isSuccessSome() {
            var values = Map.of("server.port",
                                "8443",
                                "pool.size",
                                "9000000000",
                                "pool.ratio",
                                "0.25",
                                "server.secure",
                                "TRUE");

            assertThat(source(values).getInt("server.port")).isEqualTo(Result.success(Option.some(8443)));
            assertThat(source(values).getLong("pool.size")).isEqualTo(Result.success(Option.some(9_000_000_000L)));
            assertThat(source(values).getDouble("pool.ratio")).isEqualTo(Result.success(Option.some(0.25)));
            assertThat(source(values).getBoolean("server.secure")).isEqualTo(Result.success(Option.some(true)));
        }
    }

    @Nested
    class ConfigServiceReaders {
        @Test
        void getInt_malformedValue_isRefusedNamingTheKeyOnly() {
            assertRefusedNamingTheKeyOnly(service(Map.of("server.port", "80x")).getInt("server.port"),
                                           "server.port",
                                           "80x");
        }

        @Test
        void getBoolean_malformedValue_isRefusedNotCoercedToFalse() {
            assertRefusedNamingTheKeyOnly(service(Map.of("server.secure", "yes")).getBoolean("server.secure"),
                                           "server.secure",
                                           "yes");
        }

        @Test
        void absentKey_isSuccessNone_wellFormed_isSuccessSome() {
            assertThat(service(Map.of()).getInt("server.port")).isEqualTo(Result.success(Option.none()));
            assertThat(service(Map.of()).getBoolean("server.secure")).isEqualTo(Result.success(Option.none()));
            assertThat(service(Map.of("server.port", "80")).getInt("server.port")).isEqualTo(Result.success(Option.some(80)));
            assertThat(service(Map.of("server.secure", "false")).getBoolean("server.secure")).isEqualTo(Result.success(Option.some(false)));
        }
    }

    /// The production `ConfigService` over a TOML source (#810: the only reflective binder): a quoted
    /// value that is not a number or a boolean is refused, not read as absent.
    @Nested
    class TomlSourceReaders {
        private ConfigService toml(String content) {
            return providerBasedConfigService(ConfigurationProvider.builder()
                                                                   .withSource(TomlConfigSource.tomlConfigSource(content).unwrap())
                                                                   .build());
        }

        @Test
        void getInt_malformedValue_isRefusedNamingTheKeyOnly() {
            assertRefusedNamingTheKeyOnly(toml("[server]\nport = \"80x\"\n").getInt("server.port"), "server.port", "80x");
        }

        @Test
        void getBoolean_malformedValue_isRefusedNamingTheKeyOnly() {
            assertRefusedNamingTheKeyOnly(toml("[server]\nsecure = \"yes\"\n").getBoolean("server.secure"),
                                           "server.secure",
                                           "yes");
        }

        record OptionalTimeouts(String name, Option<org.pragmatica.lang.parse.TimeSpan> timeout, Option<java.time.Duration> window) {}

        /// An optional duration component that does not parse bound `none()` and the record was built (#1455).
        @Test
        void config_unparseableOptionalDuration_isRefusedNamingTheKeyOnly() {
            for (var key : java.util.List.of("timeout", "window")) {
                var result = toml("[test]\nname = \"n\"\n" + key + " = \"soon\"\n").config("test", OptionalTimeouts.class);

                assertThat(result.isFailure()).describedAs("%s = \"soon\" must refuse, bound %s", key, result).isTrue();
                result.onFailure(cause -> assertThat(cause.message()).contains("test." + key)
                                                                     .doesNotContain("soon"));
            }

            var bound = toml("[test]\nname = \"n\"\ntimeout = \"5s\"\nwindow = \"1m\"\n").config("test", OptionalTimeouts.class).unwrap();

            assertThat(bound.timeout().isPresent()).isTrue();
            assertThat(bound.window().isPresent()).isTrue();
        }

        record OptionalPort(String name, Option<Integer> port) {}

        /// The record binder reads through TomlDocument's typed getters; a mistyped optional component
        /// bound `none()` and the record was built. The bind refuses it by name (#1455, A4).
        @Test
        void config_malformedOptionalComponent_isRefusedNamingTheKeyOnly() {
            var result = toml("[test]\nname = \"n\"\nport = \"80x\"\n").config("test", OptionalPort.class);

            assertThat(result.isFailure()).describedAs("port = \"80x\" must refuse the bind, bound %s", result)
                                          .isTrue();
            result.onFailure(cause -> assertThat(cause.message()).contains("test.port")
                                                                 .doesNotContain("80x"));
            assertThat(toml("[test]\nname = \"n\"\nport = 8443\n").config("test", OptionalPort.class).unwrap().port()).isEqualTo(Option.some(8443));
        }

        /// The service's document outlives a bind; a mistyped section must refuse only its own bind
        /// (#1455, A4) -- not every later bind of an unrelated, well-formed section.
        @Test
        void config_malformedSection_doesNotRefuseAnUnrelatedSectionBoundLater() {
            var service = toml("[bad]\nname = \"n\"\nport = \"80x\"\n\n[good]\nname = \"g\"\nport = 8443\n");

            assertThat(service.config("bad", OptionalPort.class).isFailure()).isTrue();
            assertThat(service.config("good", OptionalPort.class).unwrap().port()).isEqualTo(Option.some(8443));
            service.config("bad", OptionalPort.class)
                   .onSuccess(bound -> Assertions.fail("must refuse, bound " + bound))
                   .onFailure(cause -> assertThat(cause.message().split("bad.port", -1)).hasSize(2));
        }

        @Test
        void absentKey_isSuccessNone_wellFormed_isSuccessSome() {
            assertThat(toml("[server]\nport = 80\nsecure = true\n").getInt("server.nope")).isEqualTo(Result.success(Option.none()));
            assertThat(toml("[server]\nport = 80\nsecure = true\n").getInt("server.port")).isEqualTo(Result.success(Option.some(80)));
            assertThat(toml("[server]\nport = 80\nsecure = true\n").getBoolean("server.secure")).isEqualTo(Result.success(Option.some(true)));
        }
    }
}
