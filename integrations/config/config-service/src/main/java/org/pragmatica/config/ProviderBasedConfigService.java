package org.pragmatica.config;

import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.lang.parse.Text;
import org.pragmatica.lang.parse.TimeSpan;
import org.pragmatica.lang.utils.Retry.BackoffStrategy;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Result.unitResult;


/// ConfigService implementation that delegates to a ConfigurationProvider.
///
/// Bridges the ConfigurationProvider (layered key-value configuration) to ConfigService
/// (typed section binding). This enables AetherNode to create a ConfigService from
/// a ConfigurationProvider for resource provisioning.
public final class ProviderBasedConfigService implements ConfigService {
    private final ConfigurationProvider provider;

    private ProviderBasedConfigService(ConfigurationProvider provider) {
        this.provider = provider;
    }

    /// Create a ConfigService from a ConfigurationProvider.
    ///
    /// @param provider The configuration provider to delegate to
    /// @return ConfigService implementation
    public static ProviderBasedConfigService providerBasedConfigService(ConfigurationProvider provider) {
        return new ProviderBasedConfigService(provider);
    }

    @Override
    public <T> Result<T> config(String section, Class<T> configClass) {
        if (!hasSection(section)) {
            return ConfigError.sectionNotFound(section).result();
        }

        return bindToClass(section, configClass);
    }

    @Override
    public boolean hasSection(String section) {
        var prefix = section + ".";

        return provider.keys()
                       .stream()
                       .anyMatch(key -> hasSectionPrefix(key, prefix, section));
    }

    @Override
    public Option<String> getString(String key) {
        return provider.getString(key);
    }

    /// #1098 — both typed readers are the provider's own: absent → `Success(None)`, present but
    /// malformed → [ConfigError.TypeMismatch] naming the key and the value. The old `getBoolean`
    /// went through `Boolean.parseBoolean`, which read `"yes"` as `false` and never failed.
    @Override
    public Result<Option<Integer>> getInt(String key) {
        return provider.getInt(key);
    }

    @Override
    public Result<Option<Boolean>> getBoolean(String key) {
        return provider.getBoolean(key);
    }

    /// Whether `path` is a SECTION a record can bind from: something is keyed UNDER it. [#hasSection] also
    /// answers true for a path that exists only as a scalar key (`retention = "time"` makes
    /// `streams.x.retention` a "section"), which is right for asking whether a name is configured at all and wrong
    /// for deciding to bind a record there: the record then fails on its first required field. A scalar where a
    /// record is expected is NOT a record section, so a nested record falls to its default (or `none()` for an
    /// `Option`) exactly as if the key were absent. That is the explicit choice for shorthand keys such as a
    /// stream's `retention = "time"`, which the stream parser, not this binder, interprets (#822).
    private boolean hasRecordSection(String path) {
        var prefix = path + ".";

        return provider.keys()
                       .stream()
                       .anyMatch(key -> key.startsWith(prefix));
    }

    /// A key that holds a SCALAR where a record is expected is an operator error, not an absent section: treating it
    /// as absent bound the record's default (or `none()`) and dropped what the operator wrote (`json = "snake_case"`
    /// where a `[http.x.json]` table was expected). It is a [ConfigError.TypeMismatch] naming the key and saying a
    /// table was expected; the value is not echoed, since a misplaced scalar can be a credential.
    private Option<Result<Object>> scalarWhereTableExpected(String path, Class<?> recordType) {
        return provider.getString(path)
                       .map(_ -> ConfigError.typeMismatch(path,
                                                          "a table of keys for " + recordType.getSimpleName(),
                                                          "a scalar value")
                                            .result());
    }

    private static boolean hasSectionPrefix(String key, String prefix, String section) {
        return key.startsWith(prefix) || key.equals(section);
    }

    // --- Record binding ---
    private <T> Result<T> bindToClass(String section, Class<T> configClass) {
        if (!configClass.isRecord()) {
            return ConfigError.typeMismatch(section,
                                            "record",
                                            configClass.getSimpleName())
                              .result();
        }

        try {
            var components = configClass.getRecordComponents();
            var types = extractComponentTypes(components);
            Constructor<T> constructor = configClass.getDeclaredConstructor(types);

            return strictKeyCheck(section, configClass, components).flatMap(_ -> collectComponentArgs(section,
                                                                                                      components,
                                                                                                      configClass))
                                 .flatMap(args -> invokeFactoryOrConstructor(configClass, constructor, types, args));
        } catch (ReflectiveOperationException e) {
            return ConfigError.parseFailed(section, e).result();
        }
    }

    /// Opt-in ([StrictKeys]) rejection of keys the annotated record neither declares nor names as foreign. Scoped to
    /// exactly one path segment past the section prefix, so a nested sub-section (e.g. a consumer
    /// group table owned by the stream parser) is never inspected here.
    ///
    /// Scoped to [ConfigurationProvider#staticKeys()] rather than the full merged
    /// [ConfigurationProvider#keys()]: an environment variable, system property, or KV-overlay
    /// entry landing at `<section>.<one segment>` must never fail a bind the file alone would have
    /// accepted, since none of those layers wrote the section that declares this record (#738
    /// review finding).
    ///
    /// A quoted TOML key with a literal dot (e.g. `"a.b" = 1`) is indistinguishable, once
    /// flattened, from a nested sub-table (`[section.a]` / `b = 1`) — [TomlConfigSource]'s
    /// flattening step throws that distinction away before it reaches this class or any
    /// [ConfigurationProvider]. Such a key is therefore never flagged as unknown here, by the same
    /// `indexOf('.') < 0` scoping that protects genuine nested sub-sections; see the class Javadoc
    /// on `org.pragmatica.aether.resource.TopicConfig` for the operator-facing statement of this
    /// limit.
    ///
    /// Reports every unknown key in the section in one error, not just the first.
    private Result<Unit> strictKeyCheck(String section, Class<?> configClass, RecordComponent[] components) {
        if (!configClass.isAnnotationPresent(StrictKeys.class)) {
            return unitResult();
        }

        var known = Stream.concat(Arrays.stream(components).map(c -> toSnakeCase(c.getName())),
                                  Arrays.stream(configClass.getAnnotation(StrictKeys.class).foreignKeys()))
                          .collect(Collectors.toSet());
        var prefix = section + ".";
        var unknownKeys = provider.staticKeys()
                                  .stream()
                                  .filter(k -> k.startsWith(prefix))
                                  .map(k -> k.substring(prefix.length()))
                                  .filter(k -> k.indexOf('.') < 0)
                                  .filter(k -> !known.contains(k))
                                  .sorted()
                                  .toList();

        if (unknownKeys.isEmpty()) {
            return unitResult();
        }

        var suggestions = unknownKeys.stream().collect(Collectors.toMap(k -> k, k -> nearestKey(k, known)));

        return ConfigError.unknownKey(section, unknownKeys, suggestions).<Unit> result();
    }

    private static final int MIN_SUGGESTION_DISTANCE = 3;

    /// Nearest known key by Levenshtein distance, omitted (empty string) beyond a bound of
    /// `max(3, unknown.length() / 2)` — otherwise a typo bearing no real resemblance to any
    /// component (e.g. `zzzzzzzzzzqqqq`) still names the argmin of an unbounded search, which
    /// reads as a real suggestion rather than the noise it is (#738 review finding).
    private static String nearestKey(String unknown, Set<String> known) {
        var threshold = Math.max(MIN_SUGGESTION_DISTANCE, unknown.length() / 2);

        return known.stream()
                    .map(k -> Map.entry(k,
                                        levenshtein(unknown, k)))
                    .min(Comparator.comparingInt(Map.Entry::getValue))
                    .filter(e -> e.getValue() <= threshold)
                    .map(Map.Entry::getKey)
                    .orElse("");
    }

    private static int levenshtein(String a, String b) {
        var dp = new int[a.length() + 1][b.length() + 1];

        for (int i = 0; i <= a.length(); i++) {
            dp[i][0] = i;
        }

        for (int j = 0; j <= b.length(); j++) {
            dp[0][j] = j;
        }

        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                var cost = a.charAt(i - 1) == b.charAt(j - 1)
                           ? 0
                           : 1;

                dp[i][j] = Math.min(Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1), dp[i - 1][j - 1] + cost);
            }
        }

        return dp[a.length()][b.length()];
    }

    private static Class<?>[] extractComponentTypes(RecordComponent[] components) {
        var types = Arrays.stream(components).map(ProviderBasedConfigService::componentType);

        return types.toArray(Class[]::new);
    }

    private static Class<?> componentType(RecordComponent component) {
        return component.getType();
    }

    private <T> Result<T> invokeFactoryOrConstructor(Class<T> configClass,
                                                     Constructor<T> constructor,
                                                     Class<?>[] types,
                                                     Object[] args) {
        return findFactoryMethod(configClass, types).map(method -> invokeFactory(method, args, configClass))
                                .or(() -> invokeConstructor(constructor, args));
    }

    @SuppressWarnings("unchecked")
    private static <T> Result<T> invokeFactory(Method method, Object[] args, Class<T> configClass) {
        try {
            return (Result<T>) method.invoke(null, args);
        } catch (ReflectiveOperationException e) {
            return ConfigError.parseFailed(configClass.getSimpleName(),
                                           e)
                              .result();
        }
    }

    private static Option<Method> findFactoryMethod(Class<?> configClass, Class<?>[] types) {
        var name = factoryMethodName(configClass);

        try {
            var method = configClass.getDeclaredMethod(name, types);

            if (Modifier.isStatic(method.getModifiers()) && method.getReturnType() == Result.class) {
                return some(method);
            }
        } catch (NoSuchMethodException e) {}

        return none();
    }

    private static String factoryMethodName(Class<?> configClass) {
        var simpleName = configClass.getSimpleName();

        return Character.toLowerCase(simpleName.charAt(0)) + simpleName.substring(1);
    }

    private <T> Result<T> invokeConstructor(Constructor<T> constructor, Object[] args) {
        try {
            return success(constructor.newInstance(args));
        } catch (ReflectiveOperationException e) {
            return ConfigError.parseFailed(constructor.getDeclaringClass().getSimpleName(),
                                           e)
                              .result();
        }
    }

    private Result<Object[]> collectComponentArgs(String section, RecordComponent[] components, Class<?> configClass) {
        return IntStream.range(0, components.length)
                        .mapToObj(i -> collectComponentAt(section, components[i], i, configClass))
                        .reduce(success(new Object[components.length]),
                                ProviderBasedConfigService::accumulateArg,
                                ProviderBasedConfigService::mergeArgs);
    }

    private Result<IndexedValue> collectComponentAt(String section,
                                                    RecordComponent component,
                                                    int index,
                                                    Class<?> configClass) {
        var extracted = extractValue(section, component);

        if (!isAbsent(extracted)) {
            // Only ABSENCE may be satisfied by the derived name or the DEFAULT instance. #761 made
            // a declaration error (UnsupportedType) propagate; #1098 inverts the guard so that
            // EVERY other failure does too — a malformed value (TypeMismatch), a nested record's
            // own refusal, an unknown key — because letting any of them fall through turns "wrong"
            // into a silent default. (The derived-name fallback below is String-only, so an Option
            // component never reaches it.)
            return extracted.flatMap(v -> IndexedValue.indexedValue(index, v));
        }
        // Convention: derive `name` (String) from the section suffix when it's absent from TOML.
        // Supports blueprint patterns like [streams.test-events] where the trailing segment IS the name.
        var derived = deriveNameFromSectionSuffix(section, component);

        if (derived.isPresent()) {
            return IndexedValue.indexedValue(index, derived.unwrap());
        }

        return getDefaultComponentValue(section, configClass, component, index);
    }

    private static Option<Object> deriveNameFromSectionSuffix(String section, RecordComponent component) {
        if (!"name".equals(component.getName()) || component.getType() != String.class) {
            return none();
        }

        var lastDot = section.lastIndexOf('.');

        if (lastDot < 0 || lastDot == section.length() - 1) {
            return none();
        }

        return some(section.substring(lastDot + 1));
    }

    private static Result<Object[]> accumulateArg(Result<Object[]> acc, Result<IndexedValue> next) {
        return acc.flatMap(args -> next.map(iv -> setArrayElement(args, iv)));
    }

    private static Object[] setArrayElement(Object[] args, IndexedValue iv) {
        args[iv.index()] = iv.value();

        return args;
    }

    private static Result<Object[]> mergeArgs(Result<Object[]> a, Result<Object[]> b) {
        return a.flatMap(_ -> b);
    }

    private record IndexedValue(int index, Object value) {
        static Result<IndexedValue> indexedValue(int index, Object value) {
            return success(new IndexedValue(index, value));
        }
    }

    // --- Value extraction dispatcher ---
    private Result<Object> extractValue(String section, RecordComponent component) {
        var key = component.getName();
        var type = component.getType();
        var fullKey = section + "." + toSnakeCase(key);

        return lookupByType(section, key, type, fullKey, component.getGenericType());
    }

    private Result<Object> lookupByType(String section, String key, Class<?> type, String fullKey, Type genericType) {
        var simpleResult = lookupPrimitive(fullKey, type).orElse(() -> lookupEnum(fullKey, type))
                                          .orElse(() -> lookupNestedRecord(section, key, type));
        var extendedResult = simpleResult.orElse(() -> lookupMap(fullKey, type))
                                         .orElse(() -> lookupList(type, genericType, fullKey))
                                         .orElse(() -> lookupBackoffStrategy(fullKey, type))
                                         .orElse(() -> lookupOption(section, key, type, genericType));

        return extendedResult.or(typeMismatchError(fullKey, type));
    }

    private static Result<Object> typeMismatchError(String fullKey, Class<?> type) {
        return ConfigError.typeMismatch(fullKey,
                                        "supported type",
                                        type.getSimpleName())
                          .result();
    }

    // --- Primitive parser lookup ---
    /// Each parser answers a failure for a value it cannot read; the caller replaces that cause
    /// with a [ConfigError.TypeMismatch] naming the key, the declared type and the raw value.
    static Option<Fn1<Result<Object>, String>> primitiveParser(Class<?> type) {
        if (type == String.class) {
            return some(Result::success);
        }

        if (type == int.class || type == Integer.class) {
            return some(ProviderBasedConfigService::parseIntAsObject);
        }

        if (type == long.class || type == Long.class) {
            return some(ProviderBasedConfigService::parseLongAsObject);
        }

        if (type == boolean.class || type == Boolean.class) {
            return some(ProviderBasedConfigService::parseBooleanAsObject);
        }

        if (type == double.class || type == Double.class) {
            return some(ProviderBasedConfigService::parseDoubleAsObject);
        }

        if (type == org.pragmatica.lang.io.TimeSpan.class) {
            return some(ProviderBasedConfigService::parseIoTimeSpanAsObject);
        }

        if (type == TimeSpan.class) {
            return some(ProviderBasedConfigService::parseTimeSpanAsObject);
        }

        if (type == Duration.class) {
            return some(ProviderBasedConfigService::parseDurationAsObject);
        }

        return none();
    }

    private static Result<Object> parseIntAsObject(String v) {
        return Number.parseInt(v).map(Object.class::cast);
    }

    private static Result<Object> parseLongAsObject(String v) {
        return Number.parseLong(v).map(Object.class::cast);
    }

    private static Result<Object> parseBooleanAsObject(String v) {
        return ConfigSource.parseBoolean(v).map(Object.class::cast);
    }

    private static Result<Object> parseDoubleAsObject(String v) {
        return Number.parseDouble(v).map(Object.class::cast);
    }

    private static Result<Object> parseTimeSpanAsObject(String v) {
        return TimeSpan.timeSpan(v).map(Object.class::cast);
    }

    private static Result<Object> parseDurationAsObject(String v) {
        return TimeSpan.timeSpan(v).map(ts -> (Object) ts.duration());
    }

    private static Result<Object> parseIoTimeSpanAsObject(String v) {
        return parseIoTimeSpan(v).map(Object.class::cast);
    }

    private static Result<org.pragmatica.lang.io.TimeSpan> parseIoTimeSpan(String v) {
        return TimeSpan.timeSpan(v).map(ts -> org.pragmatica.lang.io.TimeSpan.fromDuration(ts.duration()));
    }

    // --- Type-specific resolvers ---
    private Option<Result<Object>> lookupPrimitive(String fullKey, Class<?> type) {
        return primitiveParser(type).map(parser -> fetchAndParse(fullKey, type, parser));
    }

    /// Absent → [ConfigError.SectionNotFound] (the one cause a DEFAULT may satisfy); present but
    /// unparseable → [ConfigError.TypeMismatch], which propagates (#1098).
    private Result<Object> fetchAndParse(String fullKey, Class<?> type, Fn1<Result<Object>, String> parser) {
        return provider.getString(fullKey)
                       .toResult(ConfigError.sectionNotFound(fullKey))
                       .flatMap(raw -> parseNamed(fullKey, type, raw, parser));
    }

    private static Result<Object> parseNamed(String fullKey,
                                             Class<?> type,
                                             String raw,
                                             Fn1<Result<Object>, String> parser) {
        return parser.apply(raw)
                     .mapError(_ -> toTypeMismatch(fullKey, type, raw));
    }

    private Option<Result<Object>> lookupEnum(String fullKey, Class<?> type) {
        if (!type.isEnum()) {
            return none();
        }

        return some(fetchAndParseEnum(fullKey, type));
    }

    private Result<Object> fetchAndParseEnum(String fullKey, Class<?> type) {
        return provider.getString(fullKey)
                       .toResult(ConfigError.sectionNotFound(fullKey))
                       .flatMap(value -> safeParseEnum(value, type, fullKey));
    }

    @SuppressWarnings("unchecked")
    private Option<Result<Object>> lookupNestedRecord(String section, String key, Class<?> type) {
        if (!type.isRecord()) {
            return none();
        }

        var nestedSection = section + "." + toSnakeCase(key);

        if (!hasRecordSection(nestedSection)) {
            return some(scalarWhereTableExpected(nestedSection, type).or(() -> findDefaultOrError(type, nestedSection)));
        }

        return some((Result<Object>) bindToClass(nestedSection, type));
    }

    private static Result<Object> findDefaultOrError(Class<?> type, String nestedSection) {
        return lookupDefaultField(type).map(Result::success)
                                 .or(ConfigError.sectionNotFound(nestedSection).result());
    }

    private Option<Result<Object>> lookupMap(String fullKey, Class<?> type) {
        if (type != Map.class) {
            return none();
        }

        return some(collectMapValue(fullKey));
    }

    private Option<Result<Object>> lookupOption(String section, String key, Class<?> type, Type genericType) {
        if (type != Option.class) {
            return none();
        }

        return some(extractOptionValue(section, toSnakeCase(key), genericType));
    }

    private Option<Result<Object>> lookupList(Class<?> type, Type genericType, String fullKey) {
        if (type != List.class || !isStringListType(genericType)) {
            return none();
        }

        return some(collectListValue(fullKey));
    }

    private static boolean isStringListType(Type genericType) {
        return genericType instanceof ParameterizedType paramType
               && paramType.getActualTypeArguments().length == 1
               && paramType.getActualTypeArguments() [0] == String.class;
    }

    private Option<Result<Object>> lookupBackoffStrategy(String fullKey, Class<?> type) {
        if (type != BackoffStrategy.class) {
            return none();
        }

        return some(resolveBackoffStrategy(fullKey));
    }

    // --- Map value collection ---
    private Result<Object> collectMapValue(String fullKey) {
        var prefix = fullKey + ".";
        Map<String, String> map = new LinkedHashMap<>();

        provider.keys()
                .stream()
                .filter(mapKey -> mapKey.startsWith(prefix))
                .forEach(mapKey -> insertMapEntry(mapKey, prefix, map));

        return success(map);
    }

    private void insertMapEntry(String mapKey, String prefix, Map<String, String> map) {
        var subKey = mapKey.substring(prefix.length());

        provider.getString(mapKey).onPresent(v -> map.put(subKey, v));
    }

    // --- List<String> value collection ---
    // Values are comma-joined scalars, not native TOML arrays: TomlDocument#getSection flattens
    // every value via toString() before ProviderBasedConfigService ever sees it, so a native array
    // would arrive as Java's accidental "[a, b]" format. This mirrors the repo's established
    // comma-joined-scalar convention (e.g. HetznerEnvironmentIntegrationFactory#ssh_key_ids).
    // Absent key defaults to an empty list, matching collectMapValue's zero-matches behavior.
    private Result<Object> collectListValue(String fullKey) {
        return success(provider.getString(fullKey).map(ProviderBasedConfigService::splitCommaList).or(List.of()));
    }

    private static List<String> splitCommaList(String raw) {
        return Arrays.stream(raw.split(","))
                     .map(String::trim)
                     .filter(s -> !s.isEmpty())
                     .toList();
    }

    // --- BackoffStrategy value resolution ---
    // BackoffStrategy is a closed core value type (fixed/exponential/linear factories on
    // Retry.BackoffStrategy) - not a record, so it can't go through lookupNestedRecord. A
    // discriminated [section.field] sub-section with a `type` key selects the strategy; the
    // exponential branch reuses the same fallback numbers RetryConfig itself already applies
    // when a caller asks for a strategy without specifying details. fixed/linear have no such
    // precedent default, so their per-strategy fields are required and fail loud when absent.
    private Result<Object> resolveBackoffStrategy(String fullKey) {
        return provider.getString(fullKey + ".type")
                       .toResult(ConfigError.sectionNotFound(fullKey))
                       .flatMap(kind -> buildBackoffStrategy(fullKey, kind));
    }

    private Result<Object> buildBackoffStrategy(String fullKey, String kind) {
        return switch (kind.toLowerCase(Locale.ROOT)) {
            case "fixed" -> fixedBackoffStrategy(fullKey);
            case "exponential" -> exponentialBackoffStrategy(fullKey);
            case "linear" -> linearBackoffStrategy(fullKey);
            default -> ConfigError.malformedText(fullKey + ".type", "fixed|exponential|linear", kind).result();
        };
    }

    private Result<Object> fixedBackoffStrategy(String fullKey) {
        return requiredIoTimeSpan(fullKey + ".interval").map(interval -> BackoffStrategy.fixed().interval(interval));
    }

    private Result<Object> exponentialBackoffStrategy(String fullKey) {
        return Result.all(optionalIoTimeSpan(fullKey + ".initial_delay",
                                             org.pragmatica.lang.io.TimeSpan.timeSpan(100).millis()),
                          optionalIoTimeSpan(fullKey + ".max_delay",
                                             org.pragmatica.lang.io.TimeSpan.timeSpan(10).seconds()),
                          optionalDouble(fullKey + ".factor", 2.0),
                          optionalBoolean(fullKey + ".with_jitter", false))
                     .map((initialDelay, maxDelay, factor, withJitter) -> BackoffStrategy.exponential()
                                                                                         .initialDelay(initialDelay)
                                                                                         .maxDelay(maxDelay)
                                                                                         .factor(factor)
                                                                                         .jitter(withJitter));
    }

    private Result<Object> linearBackoffStrategy(String fullKey) {
        return Result.all(requiredIoTimeSpan(fullKey + ".initial_delay"),
                          requiredIoTimeSpan(fullKey + ".increment"),
                          requiredIoTimeSpan(fullKey + ".max_delay")).map((initialDelay, increment, maxDelay) -> BackoffStrategy.linear()
                                                                                                                                .initialDelay(initialDelay)
                                                                                                                                .increment(increment)
                                                                                                                                .maxDelay(maxDelay));
    }

    // #1098: the sub-field fallbacks apply to an ABSENT key only; a present, unparseable one is a
    // TypeMismatch that fails the whole strategy, exactly as a required sub-field does.
    private Result<org.pragmatica.lang.io.TimeSpan> requiredIoTimeSpan(String fullKey) {
        return provider.getString(fullKey)
                       .toResult(ConfigError.sectionNotFound(fullKey))
                       .flatMap(raw -> parseIoTimeSpan(raw).mapError(_ -> toTypeMismatch(fullKey, TimeSpan.class, raw)));
    }

    private Result<org.pragmatica.lang.io.TimeSpan> optionalIoTimeSpan(String fullKey,
                                                                       org.pragmatica.lang.io.TimeSpan fallback) {
        return provider.getString(fullKey)
                       .fold(() -> success(fallback),
                             raw -> parseIoTimeSpan(raw).mapError(_ -> toTypeMismatch(fullKey, TimeSpan.class, raw)));
    }

    private Result<Double> optionalDouble(String fullKey, double fallback) {
        return provider.getDouble(fullKey)
                       .map(value -> value.or(fallback));
    }

    private Result<Boolean> optionalBoolean(String fullKey, boolean fallback) {
        return provider.getBoolean(fullKey)
                       .map(value -> value.or(fallback));
    }

    // --- DEFAULT field lookup ---
    private static Option<Object> lookupDefaultField(Class<?> type) {
        try {
            Field defaultField = type.getField("DEFAULT");

            if (isStaticFinalFieldOfType(defaultField, type)) {
                return option(defaultField.get(type));
            }
        } catch (NoSuchFieldException | IllegalAccessException e) {}

        return none();
    }

    private static boolean isStaticFinalFieldOfType(Field field, Class<?> type) {
        var modifiers = field.getModifiers();
        var isStaticFinal = Modifier.isStatic(modifiers) && Modifier.isFinal(modifiers);

        return isStaticFinal && type.isAssignableFrom(field.getType());
    }

    private static boolean isAbsent(Result<Object> extracted) {
        return extracted.fold(cause -> cause instanceof ConfigError.SectionNotFound, _ -> false);
    }

    /// What may stand in for an absent component, in order: the record's `DEFAULT` instance, then a public
    /// static final `DEFAULT_<COMPONENT>` constant of the component's type. The per-field form exists for
    /// records that must NOT have a whole-record default because some component has none (an `SmtpConfig` with
    /// a `DEFAULT` would silently supply a host); each component that has a default declares it, and one that
    /// does not stays required. Nothing left: [ConfigError.MissingField] naming the key, never "section
    /// not found" (#822).
    private static Result<IndexedValue> getDefaultComponentValue(String section,
                                                                 Class<?> configClass,
                                                                 RecordComponent component,
                                                                 int index) {
        return lookupDefaultField(configClass).flatMap(defaultInstance -> invokeAccessor(defaultInstance, component))
                                 .orElse(() -> lookupFieldDefault(configClass, component))
                                 .map(value -> new IndexedValue(index, value))
                                 .toResult(ConfigError.missingField(section + "." + toSnakeCase(component.getName()),
                                                                    configClass.getSimpleName()
                                                                   + "." + component.getName()));
    }

    private static Option<Object> lookupFieldDefault(Class<?> configClass, RecordComponent component) {
        var constant = "DEFAULT_" + toSnakeCase(component.getName()).toUpperCase(Locale.ROOT);

        try {
            var field = configClass.getField(constant);
            var modifiers = field.getModifiers();

            if (Modifier.isStatic(modifiers) && Modifier.isFinal(modifiers)) {
                return option(field.get(configClass)).filter(value -> wrapperOf(component.getType()).isInstance(value));
            }
        } catch (NoSuchFieldException | IllegalAccessException e) {}

        return none();
    }

    private static Class<?> wrapperOf(Class<?> type) {
        return MethodType.methodType(type)
                         .wrap()
                         .returnType();
    }

    private static Option<Object> invokeAccessor(Object instance, RecordComponent component) {
        try {
            return some(component.getAccessor().invoke(instance));
        } catch (ReflectiveOperationException e) {
            return none();
        }
    }

    // --- Option value extraction ---
    /// #761 — an `Option<X>` this binder cannot bind is a [ConfigError.UnsupportedType], never a
    /// silent `none()` and never a mistyped value. Two arms used to be silent: a raw `Option` or a
    /// nested generic (`Option<List<String>>`) was handed `provider.getString(fullKey)` — an
    /// `Option<String>` in a slot declared as something else, a type error that surfaces at first
    /// use; and an inner class that is neither primitive, enum nor record bound to `none()`,
    /// indistinguishable from an absent key. The enumeration over every record the binder is
    /// handed found no instance of either, so this changes nothing that binds today; it makes the
    /// next unsupported declaration fail at bind time with its key and type named.
    private Result<Object> extractOptionValue(String section, String tomlKey, Type genericType) {
        var fullKey = section + "." + tomlKey;

        if (! (genericType instanceof ParameterizedType paramType)) {
            return unsupportedOptionError(fullKey, genericType);
        }

        var typeArgs = paramType.getActualTypeArguments();

        if (typeArgs.length != 1 || !(typeArgs[0] instanceof Class<?> innerClass)) {
            return unsupportedOptionError(fullKey,
                                          typeArgs.length == 1
                                          ? typeArgs[0]
                                          : genericType);
        }

        return extractOptionalPrimitive(fullKey, innerClass);
    }

    private static Result<Object> unsupportedOptionError(String fullKey, Type innerType) {
        return ConfigError.unsupportedType(fullKey,
                                           "Option<" + innerType.getTypeName() + ">")
                          .result();
    }

    private Result<Object> extractOptionalPrimitive(String fullKey, Class<?> innerClass) {
        return primitiveParser(innerClass).map(parser -> wrapOptionalParse(fullKey, innerClass, parser))
                              .or(() -> handleOptionalEnum(fullKey, innerClass));
    }

    /// #1098 — `Option<T>` means the KEY may be absent, not that a value the parser rejects may
    /// quietly become `none()`: absent → `Success(None)`, malformed → [ConfigError.TypeMismatch].
    private Result<Object> wrapOptionalParse(String fullKey, Class<?> innerClass, Fn1<Result<Object>, String> parser) {
        return provider.getString(fullKey)
                       .fold(() -> success(none()),
                             raw -> parseNamed(fullKey, innerClass, raw, parser).map(Option::option));
    }

    private Result<Object> handleOptionalEnum(String fullKey, Class<?> innerClass) {
        if (!innerClass.isEnum()) {
            return handleOptionalRecord(fullKey, innerClass);
        }

        var stringOpt = provider.getString(fullKey);

        if (Verify.Is.none(stringOpt)) {
            return success(none());
        }

        return safeParseEnum(stringOpt.unwrap(), innerClass, fullKey).map(Option::option);
    }

    /// Binds a record nested inside `Option` — e.g. `NotificationConfig.smtpConfig`, declared
    /// `Option<SmtpConfig>`, reading section `notification.smtp_config`.
    ///
    /// [#lookupByType] dispatches on `component.getType()`, which for an Option-wrapped component is
    /// the erased `Option.class`. [#lookupNestedRecord] therefore rejects it (`Option` is not a
    /// record) and the component falls to the Option path, which before this method ended at
    /// [#handleOptionalEnum] returning `none()` for anything non-enum. So EVERY `Option<record>`
    /// bound to empty regardless of what the TOML held, with no error — silence that reads as "not
    /// configured" rather than "cannot be configured". `NotificationSenderFactory` failed both its
    /// smtp and http branches for exactly this reason: both sub-configs are `Option<record>`.
    ///
    /// An ABSENT section must still yield `Option.empty()` — that is what `Option` means here, and
    /// it is why this deliberately does NOT use `findDefaultOrError`, which [#lookupNestedRecord]
    /// applies to a bare (non-Option) record component to make a missing section an error.
    private Result<Object> handleOptionalRecord(String fullKey, Class<?> innerClass) {
        if (!innerClass.isRecord()) {
            return unsupportedOptionError(fullKey, innerClass);
        }

        if (!hasRecordSection(fullKey)) {
            return scalarWhereTableExpected(fullKey, innerClass).or(() -> success(none()));
        }

        return bindToClass(fullKey, innerClass).map(Option::option);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Result<Object> safeParseEnum(String value, Class<?> type, String fullKey) {
        var upperValue = value.toUpperCase(Locale.ROOT);

        return Text.parseEnum((Class<Enum>) type,
                              upperValue)
                   .map(Object.class::cast)
                   .mapError(_ -> toTypeMismatch(fullKey, type, value));
    }

    private static ConfigError toTypeMismatch(String fullKey, Class<?> type, String value) {
        return ConfigError.malformedText(fullKey, type.getSimpleName(), value);
    }

    static String toSnakeCase(String camelCase) {
        var result = new StringBuilder();

        IntStream.range(0, camelCase.length()).forEach(i -> appendSnakeCaseChar(result, camelCase.charAt(i), i));

        return result.toString();
    }

    private static void appendSnakeCaseChar(StringBuilder result, char c, int index) {
        if (isUpperCaseWithPrefix(c, index)) {
            result.append('_');
        }

        result.append(Character.isUpperCase(c)
                      ? Character.toLowerCase(c)
                      : c);
    }

    private static boolean isUpperCaseWithPrefix(char c, int index) {
        return Character.isUpperCase(c) && Verify.Is.positive(index);
    }
}
