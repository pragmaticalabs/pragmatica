package org.pragmatica.config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.config.internal.DeepMerger;
import org.pragmatica.config.source.EnvironmentConfigSource;
import org.pragmatica.config.source.MapConfigSource;
import org.pragmatica.config.source.SystemPropertyConfigSource;
import org.pragmatica.config.source.TomlConfigSource;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;


/// Layered configuration provider that merges multiple sources.
///
/// Sources are merged in priority order (higher priority wins).
/// Nested maps are deep-merged, other values are replaced.
///
/// Typical layering (lowest to highest priority):
/// <ol>
///   - Default values (built-in)
///   - TOML file (aether.toml)
///   - Environment variables (AETHER_*)
///   - System properties (-Daether.*)
/// </ol>
///
/// Example usage:
/// ```{@code
/// var config = ConfigurationProvider.builder()
///     .withDefaults(Map.of("server.port", "8080"))
///     .withTomlFile(Path.of("aether.toml"))
///     .withEnvironment("AETHER_")
///     .withSystemProperties("aether.")
///     .build();
///
/// config.getString("server.port")  // Returns merged value
/// }```
public interface ConfigurationProvider extends ConfigSource {
    /// Get all registered sources in priority order (highest first).
    ///
    /// @return List of configuration sources
    List<ConfigSource> sources();

    /// Keys sourced from static, file-backed configuration only — a TOML file
    /// ([TomlConfigSource]) or a slice's own intrinsic `resources.toml` ([IntrinsicConfigProvider])
    /// — excluding environment variables, system properties, and any mutable runtime overlay (the
    /// operator KV store, [DynamicConfigurationProvider]).
    ///
    /// Exists for [StrictKeys] validation ([ProviderBasedConfigService]): an environment variable,
    /// system property, or KV entry that happens to land at `<section>.<one segment>` must never
    /// fail a bind the file alone would have accepted — none of those layers wrote the section
    /// that declares the annotated record (#738 review finding). A composite built through
    /// [LayeredConfigProvider] or [NamedConfigProvider] unions this recursively through nested
    /// layers; [DynamicConfigurationProvider] excludes its own overlay entirely;
    /// [SecretResolvingConfigurationProvider] delegates unchanged (it resolves values, not keys).
    ///
    /// Default: same as [#keys()] — a provider that is itself a single static layer (a bare
    /// [#builder()] result with no environment/system-property source added, or
    /// [IntrinsicConfigProvider]) has nothing dynamic to exclude.
    default Set<String> staticKeys() {
        return keys();
    }

    /// Short, operator-facing layer label used for attribution in composites.
    ///
    /// Default implementation returns [#name()] so existing providers remain valid. Wrap
    /// a provider with [NamedConfigProvider] to override this with a canonical short
    /// label (e.g. `"KV"`, `"node.toml"`, `"slice.toml"`).
    default String displayName() {
        return name();
    }

    /// Create a new builder for ConfigurationProvider.
    ///
    /// @return Builder instance
    static Builder builder() {
        return new Builder();
    }

    /// Create a minimal configuration provider from a single source.
    ///
    /// @param source The configuration source
    /// @return ConfigurationProvider wrapping the source
    static ConfigurationProvider configurationProvider(ConfigSource source) {
        return builder().withSource(source)
                      .build();
    }

    /// Resolve ${secrets:path} placeholders in all config values.
    ///
    /// Scans all merged values for ${secrets:path} patterns and resolves them
    /// using the provided resolver function. Resolution is eager (at call time).
    ///
    /// @param provider       The configuration provider with unresolved values
    /// @param secretResolver Function that resolves secret paths to values
    /// @return New ConfigurationProvider with all secrets resolved, or failure
    static Result<ConfigurationProvider> withSecretResolution(ConfigurationProvider provider,
                                                              Fn1<Promise<String>, String> secretResolver) {
        return SecretResolvingConfigurationProvider.resolve(provider, secretResolver);
    }

    /// The no-resolver counterpart of [#withSecretResolution]: refuse a provider that carries a
    /// `${secrets:path}` placeholder nothing can resolve, instead of serving the placeholder text
    /// as the value (#904).
    ///
    /// @param provider The configuration provider to check
    /// @return `provider` itself when no value carries a placeholder, or
    ///         [ConfigError.SecretResolutionFailed] naming the first offending key and path
    static Result<ConfigurationProvider> withoutSecretResolution(ConfigurationProvider provider) {
        return SecretResolvingConfigurationProvider.requireNoPlaceholders(provider);
    }

    /// Builder for creating layered ConfigurationProvider instances.
    final class Builder {
        private static final Logger log = LoggerFactory.getLogger(ConfigurationProvider.class);

        private final List<ConfigSource> sources = new ArrayList<>();

        private Builder() {}

        /// Add a configuration source.
        ///
        /// @param source The source to add
        /// @return This builder
        public Builder withSource(ConfigSource source) {
            sources.add(source);

            return this;
        }

        /// Add default values (lowest priority: -1000).
        ///
        /// @param defaults Map of default key-value pairs
        /// @return This builder
        public Builder withDefaults(Map<String, String> defaults) {
            return withSource(MapConfigSource.mapConfigSource("defaults", defaults, -1000).unwrap());
        }

        /// Add a TOML file source (priority: 0). A file that cannot be loaded is left out with a warning; use
        /// [#withRequiredTomlFile] to refuse it.
        ///
        /// @param path Path to the TOML file
        /// @return This builder
        public Builder withTomlFile(Path path) {
            TomlConfigSource.tomlConfigSource(path)
                            .onSuccess(this::withSource)
                            .onFailure(cause -> log.warn("Configuration file left out, none of its settings apply: {}",
                                                         cause.message()));

            return this;
        }

        /// Add a TOML file source, returning error if file cannot be loaded.
        ///
        /// @param path Path to the TOML file
        /// @return Result containing this builder or error
        public Result<Builder> withRequiredTomlFile(Path path) {
            return TomlConfigSource.tomlConfigSource(path).map(this::includeSourceAndReturn);
        }

        /// Add environment variables with prefix (priority: 100).
        ///
        /// Variables are matched by prefix and converted from SCREAMING_SNAKE_CASE
        /// to dot.notation (e.g., AETHER_DATABASE_HOST -> database.host).
        ///
        /// @param prefix Prefix to filter environment variables (e.g., "AETHER_")
        /// @return This builder
        public Builder withEnvironment(String prefix) {
            return withSource(EnvironmentConfigSource.environmentConfigSource(prefix));
        }

        /// Add system properties with prefix (priority: 200).
        ///
        /// Properties are matched by prefix and the prefix is stripped
        /// (e.g., -Daether.database.host -> database.host).
        ///
        /// @param prefix Prefix to filter system properties (e.g., "aether.")
        /// @return This builder
        public Builder withSystemProperties(String prefix) {
            return withSource(SystemPropertyConfigSource.systemPropertyConfigSource(prefix));
        }

        /// Build the ConfigurationProvider.
        ///
        /// @return Configured provider with all sources merged
        public ConfigurationProvider build() {
            var sortedSources = sources.stream()
                                       .sorted(Comparator.comparingInt(ConfigSource::priority).reversed())
                                       .toList();
            var mergedMap = DeepMerger.mergeSources(sortedSources);

            return new LayeredConfigurationProvider(sortedSources, mergedMap);
        }

        private Builder includeSourceAndReturn(ConfigSource source) {
            sources.add(source);

            return this;
        }
    }
}

/// Implementation of ConfigurationProvider with layered sources.
final class LayeredConfigurationProvider implements ConfigurationProvider {
    private final List<ConfigSource> sources;
    private final Map<String, String> mergedValues;

    LayeredConfigurationProvider(List<ConfigSource> sources, Map<String, String> mergedValues) {
        this.sources = List.copyOf(sources);
        this.mergedValues = Map.copyOf(mergedValues);
    }

    @Override
    public List<ConfigSource> sources() {
        return sources;
    }

    @Override
    public Option<String> getString(String key) {
        return option(mergedValues.get(key));
    }

    @Override
    public Set<String> keys() {
        return mergedValues.keySet();
    }

    /// Allowlists [TomlConfigSource] by type — the one genuinely file-backed source a
    /// builder-composed provider can carry — from the union of `sources`' own [ConfigSource#keys()].
    /// Deliberately reads the raw per-source key sets rather than `mergedValues.keySet()`: the
    /// merged map has already lost which layer contributed which key.
    ///
    /// Allowlist, not denylist: an earlier version excluded [EnvironmentConfigSource] and
    /// [SystemPropertyConfigSource] by name, so any OTHER `ConfigSource` type — present or, worse,
    /// added later — defaulted to "static" and was checked, silently reopening the #738 hole for a
    /// dynamic source nobody had named yet. A [MapConfigSource] (in-memory defaults, or any
    /// programmatic/dynamic layer built on it) is excluded here for the same reason it would be
    /// excluded if written tomorrow: it is not file-backed, and this method's job is to name the
    /// ones that are (#738 review finding, round 2).
    @Override
    public Set<String> staticKeys() {
        var result = new LinkedHashSet<String>();

        for (var source : sources) {
            if (!isStaticSource(source)) {
                continue;
            }

            result.addAll(source.keys());
        }

        return Collections.unmodifiableSet(result);
    }

    private static boolean isStaticSource(ConfigSource source) {
        return source instanceof TomlConfigSource;
    }

    @Override
    public Map<String, String> asMap() {
        return new LinkedHashMap<>(mergedValues);
    }

    @Override
    public String name() {
        return "LayeredConfigurationProvider[" + sources.size() + " sources]";
    }

    @Override
    public Result<ConfigSource> reload() {
        var reloadedSources = new ArrayList<ConfigSource>();

        for (var source : sources) {
            var reloaded = source.reload();

            if (reloaded.isFailure()) {
                return reloaded;
            }

            reloadedSources.add(reloaded.unwrap());
        }

        var newMerged = DeepMerger.mergeSources(reloadedSources);

        return success(new LayeredConfigurationProvider(reloadedSources, newMerged));
    }
}
