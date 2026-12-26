package org.pragmatica.config;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.config.toml.PrintedKey.printedKey;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


/// Error types for configuration operations. The factories take keys as written and keep their printed form
/// ([org.pragmatica.config.toml.PrintedKey]).
public sealed interface ConfigError extends Cause {
    /// Config section not found in configuration.
    record SectionNotFound(String section) implements ConfigError {
        public static Result<SectionNotFound> sectionNotFound(String section) {
            return success(new SectionNotFound(printedKey(section)));
        }

        @Override
        public String message() {
            return "Config section not found: " + section;
        }
    }

    static SectionNotFound sectionNotFound(String section) {
        return SectionNotFound.sectionNotFound(section).unwrap();
    }

    /// A required field is missing from a section that IS present, and nothing supplies a default for it.
    ///
    /// Distinct from [SectionNotFound] on purpose (#822): a nested record whose field is missing used to
    /// fail with `SectionNotFound("Record.field")`, which the enclosing record read as "this component's
    /// section is absent" and answered with its own `SectionNotFound("Outer.component")` — an operator who
    /// wrote the section was told it does not exist. Absence is the one cause a `DEFAULT` may satisfy;
    /// this is not absence, so it propagates.
    ///
    /// @param key   the full key that is missing, e.g. `notification.smtp_config.host`
    /// @param owner the record component that requires it, e.g. `SmtpConfig.host`
    record MissingField(String key, String owner) implements ConfigError {
        @Override
        public String message() {
            return "Required config field '" + key + "' is missing (" + owner + " has no default)";
        }
    }

    static MissingField missingField(String key, String owner) {
        return new MissingField(printedKey(key), owner);
    }

    /// Failed to parse configuration section.
    record ParseFailed(String section, String reason, Option<Throwable> cause) implements ConfigError {
        @Override
        public String clientMessage() {
            return "Configuration could not be parsed";
        }

        public static Result<ParseFailed> parseFailed(String section, String reason) {
            return success(new ParseFailed(printedKey(section), reason, none()));
        }

        public static Result<ParseFailed> parseFailed(String section, Throwable cause) {
            return success(new ParseFailed(printedKey(section), cause.getMessage(), option(cause)));
        }

        @Override
        public String message() {
            return "Failed to parse config section '" + section + "': " + reason;
        }

        @Override
        public Option<Cause> source() {
            return cause.map(Causes::fromThrowable);
        }
    }

    static ParseFailed parseFailed(String section, String reason) {
        return ParseFailed.parseFailed(section, reason).unwrap();
    }

    static ParseFailed parseFailed(String section, Throwable cause) {
        return ParseFailed.parseFailed(section, cause).unwrap();
    }

    /// Type mismatch in configuration section.
    record TypeMismatch(String section, String expected, String actual) implements ConfigError {
        public static Result<TypeMismatch> typeMismatch(String section, String expected, String actual) {
            return success(new TypeMismatch(printedKey(section), expected, actual));
        }

        @Override
        public String message() {
            return "Config type mismatch in '" + section + "': expected " + expected + ", got " + actual;
        }
    }

    static TypeMismatch typeMismatch(String section, String expected, String actual) {
        return TypeMismatch.typeMismatch(section, expected, actual).unwrap();
    }

    /// A text that does not read as the expected type; the refusal gives its length, never the text.
    static TypeMismatch malformedText(String section, String expected, String text) {
        return typeMismatch(section, expected, "a text of " + text.length() + " characters");
    }

    /// Configuration file not found.
    record FileNotFound(String path) implements ConfigError {
        public static Result<FileNotFound> fileNotFound(String path) {
            return success(new FileNotFound(path));
        }

        @Override
        public String message() {
            return "Config file not found: " + path;
        }
    }

    static FileNotFound fileNotFound(String path) {
        return FileNotFound.fileNotFound(path).unwrap();
    }

    /// Failed to read configuration file.
    record ReadFailed(String path, Throwable cause) implements ConfigError {
        @Override
        public String clientMessage() {
            return "Configuration could not be read";
        }

        public static Result<ReadFailed> readFailed(String path, Throwable cause) {
            return success(new ReadFailed(path, cause));
        }

        @Override
        public String message() {
            return "Failed to read config file '" + path + "': " + cause.getMessage();
        }

        @Override
        public Option<Cause> source() {
            return some(Causes.fromThrowable(cause));
        }
    }

    static ReadFailed readFailed(String path, Throwable cause) {
        return ReadFailed.readFailed(path, cause).unwrap();
    }

    /// Failed to resolve a secret placeholder in configuration.
    record SecretResolutionFailed(String key, String secretPath, Cause underlying) implements ConfigError {
        public static Result<SecretResolutionFailed> secretResolutionFailed(String key,
                                                                            String secretPath,
                                                                            Cause underlying) {
            return success(new SecretResolutionFailed(printedKey(key), secretPath, underlying));
        }

        @Override
        public String message() {
            return "Failed to resolve secret '${secrets:" + secretPath
                 + "}' in config key '" + key
                 + "': " + underlying.message();
        }

        @Override
        public String clientMessage() {
            return "Failed to resolve secret '${secrets:" + secretPath
                 + "}' in config key '" + key
                 + "': " + underlying.clientMessage();
        }

        @Override
        public Option<Cause> source() {
            return some(underlying);
        }
    }

    static SecretResolutionFailed secretResolutionFailed(String key, String secretPath, Cause underlying) {
        return SecretResolutionFailed.secretResolutionFailed(key, secretPath, underlying).unwrap();
    }

    /// Unknown key(s) found in a section bound by a [StrictKeys]-annotated config record. Carries
    /// every unknown key in the section, not just the first, each with its own nearest-match
    /// suggestion (empty when no known key is within [ProviderBasedConfigService]'s suggestion
    /// distance bound).
    record UnknownKey(String section, List<String> keys, Map<String, String> suggestions) implements ConfigError {
        public static Result<UnknownKey> unknownKey(String section,
                                                    List<String> keys,
                                                    Map<String, String> suggestions) {
            return success(new UnknownKey(printedKey(section),
                                          keys.stream().map(key -> printedKey(section, key)).toList(),
                                          printedSuggestions(section, suggestions)));
        }

        /// Keys that print the same share one entry without a suggestion: it cannot be attributed to one of them.
        private static Map<String, String> printedSuggestions(String section, Map<String, String> suggestions) {
            return suggestions.entrySet()
                              .stream()
                              .collect(Collectors.toMap(entry -> printedKey(section,
                                                                            entry.getKey()),
                                                        Map.Entry::getValue,
                                                        (_, _) -> ""));
        }

        @Override
        public String message() {
            var parts = keys.stream().map(k -> describeKey(k, suggestions.get(k))).collect(Collectors.joining(", "));

            return "Unknown config key" + (keys.size() > 1
                                           ? "s"
                                           : "") + " in section '" + section + "': " + parts;
        }

        private static String describeKey(String key, String nearestMatch) {
            return nearestMatch == null || nearestMatch.isEmpty()
                   ? key
                   : key + " (did you mean '" + nearestMatch + "'?)";
        }
    }

    static UnknownKey unknownKey(String section, List<String> keys, Map<String, String> suggestions) {
        return UnknownKey.unknownKey(section, keys, suggestions).unwrap();
    }

    /// #761 — a record component whose DECLARED type the binder cannot bind at all (an `Option<X>`
    /// whose X is a nested generic, or a class that is neither primitive, enum nor record). Distinct
    /// from [TypeMismatch], which is about a present VALUE of the wrong shape: this is a declaration
    /// error, so it is never satisfied by an absent key or a `DEFAULT` instance and is never
    /// reported as [SectionNotFound] — [ProviderBasedConfigService] propagates it past those
    /// fallbacks. It surfaces where the record is bound: at slice activation, as
    /// `SliceLoadingFailure.Fatal.ConfigurationFailed`, never at node boot.
    record UnsupportedType(String key, String declaredType) implements ConfigError {
        public static Result<UnsupportedType> unsupportedType(String key, String declaredType) {
            return success(new UnsupportedType(printedKey(key), declaredType));
        }

        @Override
        public String message() {
            return "Config key '" + key
                 + "' is declared as " + declaredType
                 + ", which this binder cannot bind (supported inside Option: primitive, enum or record types); "
                 + "this is a declaration error, not an absent or malformed value";
        }
    }

    static UnsupportedType unsupportedType(String key, String declaredType) {
        return UnsupportedType.unsupportedType(key, declaredType).unwrap();
    }

    record unused() implements ConfigError {
        public static Result<unused > unused() {
            return success(new unused());
        }

        @Override
        public String message() {
            return "";
        }
    }
}
