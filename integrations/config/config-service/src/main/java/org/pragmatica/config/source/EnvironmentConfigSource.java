package org.pragmatica.config.source;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.pragmatica.config.ConfigSource;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.option;


/// Configuration source backed by environment variables.
///
/// Environment variables are filtered by prefix and converted from
/// SCREAMING_SNAKE_CASE to dot.notation.
///
/// Example with prefix "AETHER_":
///
///   - AETHER_DATABASE_HOST -> database.host
///   - AETHER_SERVER_PORT -> server.port
///
public final class EnvironmentConfigSource implements ConfigSource {
    private static final int DEFAULT_PRIORITY = 100;

    private final String prefix;
    private final int priority;
    private final Map<String, String> values;

    private EnvironmentConfigSource(String prefix, int priority, Map<String, String> values) {
        this.prefix = prefix;
        this.priority = priority;
        this.values = Map.copyOf(values);
    }

    /// Create an EnvironmentConfigSource with the specified prefix.
    ///
    /// @param prefix Prefix to filter environment variables (e.g., "AETHER_")
    /// @return New EnvironmentConfigSource
    public static EnvironmentConfigSource environmentConfigSource(String prefix) {
        return environmentConfigSource(prefix, DEFAULT_PRIORITY);
    }

    /// Create an EnvironmentConfigSource with specified prefix and priority.
    ///
    /// @param prefix   Prefix to filter environment variables
    /// @param priority Source priority
    /// @return New EnvironmentConfigSource
    public static EnvironmentConfigSource environmentConfigSource(String prefix, int priority) {
        return environmentConfigSource(prefix, priority, System.getenv());
    }

    /// Create an EnvironmentConfigSource over an explicit environment: the same prefix filtering and key
    /// normalization as the process environment gets, for callers that hold the environment as a value.
    ///
    /// @param prefix      Prefix to filter environment variables
    /// @param priority    Source priority
    /// @param environment Environment variable name to value
    /// @return New EnvironmentConfigSource
    public static EnvironmentConfigSource environmentConfigSource(String prefix,
                                                                  int priority,
                                                                  Map<String, String> environment) {
        return new EnvironmentConfigSource(prefix, priority, fetchFromEnvironment(prefix, environment));
    }

    @Override
    public Option<String> getString(String key) {
        return option(values.get(key));
    }

    @Override
    public Set<String> keys() {
        return values.keySet();
    }

    @Override
    public Map<String, String> asMap() {
        return new LinkedHashMap<>(values);
    }

    @Override
    public int priority() {
        return priority;
    }

    @Override
    public String name() {
        return "EnvironmentConfigSource[prefix=" + prefix + "]";
    }

    private static Map<String, String> fetchFromEnvironment(String prefix, Map<String, String> env) {
        var result = new LinkedHashMap<String, String>();
        var filteredKeys = filterKeysByPrefix(env, prefix);

        filteredKeys.forEach(key -> insertNormalized(result, key, prefix, env));

        return result;
    }

    private static List<String> filterKeysByPrefix(Map<String, String> env, String prefix) {
        return env.keySet()
                  .stream()
                  .filter(key -> key.startsWith(prefix))
                  .toList();
    }

    private static void insertNormalized(Map<String, String> result,
                                         String key,
                                         String prefix,
                                         Map<String, String> env) {
        result.put(normalizeKey(key.substring(prefix.length())),
                   env.get(key));
    }

    /// Convert SCREAMING_SNAKE_CASE to dot.notation.lowercase.
    private static String normalizeKey(String key) {
        return key.toLowerCase(Locale.ROOT)
                  .replace('_', '.');
    }
}
