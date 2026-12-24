package org.pragmatica.jbct.config;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.lang.model.SourceVersion;

import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.jbct.format.FormatterConfig;
import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintConfig;
import org.pragmatica.jbct.lint.TechnicalWords;
import org.pragmatica.jbct.lint.layer.LayerConfig;
import org.pragmatica.jbct.lint.tree.TreeConfig;
import org.pragmatica.jbct.score.RuleCategoryMapping;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;


/// One configuration layer, parsed but not yet materialised (issue #532).
///
/// Every key is an [Option], so "this layer says nothing about the key" is distinct from "this
/// layer explicitly sets the key to the value that happens to be the built-in default". That
/// distinction is what makes layering work at all:
///
/// 1. [#partialConfig] captures only the keys physically present in a document;
/// 2. [#mergeWith] folds layers key by key, nearest wins;
/// 3. [#materialize] applies the built-in defaults exactly once, at the end.
///
/// The previous section-level merge replaced whole records whenever a layer's section differed
/// from its default, discarding every sibling key a lower layer had set — which silently reverted
/// `failOnWarning = true` from `~/.jbct/config.toml` as soon as a project `jbct.toml` named a
/// single rule severity. Per-key folding removes that failure mode by construction rather than by
/// special case, and makes an explicit empty list (`excludes = []`) a real override.
record PartialConfig(PartialFormatter formatter,
                     PartialLint lint,
                     PartialFiles files,
                     PartialBlueprint blueprint,
                     Option<List<String>> sourceDirectories,
                     Option<List<String>> excludePackages,
                     PartialLayers layers,
                     PartialTree tree,
                     Option<JbctMode> mode,
                     Option<String> basePackage) {
    private static final String BASE_PACKAGE_EXPECTED = "a Java package name, e.g. \"com.example.orders\"";

    /// A layer that sets nothing — the identity of [#mergeWith].
    static final PartialConfig EMPTY = new PartialConfig(PartialFormatter.EMPTY,
                                                         PartialLint.EMPTY,
                                                         PartialFiles.EMPTY,
                                                         PartialBlueprint.EMPTY,
                                                         none(),
                                                         none(),
                                                         PartialLayers.EMPTY,
                                                         PartialTree.EMPTY,
                                                         none(),
                                                         none());

    /// Parse a single layer from a TOML document.
    ///
    /// A key present with the wrong TOML type (`maxLineLength = "120"`) is refused naming section, key
    /// and value (#1455): the typed reads below answer an empty `Option` for it, which this layer
    /// would otherwise capture as "key not set" and let a lower layer or the built-in default win.
    ///
    /// An unknown `[lint] mode` is refused the same way, naming the allowed tokens (#2525).
    static Result<PartialConfig> partialConfig(TomlDocument toml) {
        var layer = new PartialConfig(PartialFormatter.partialFormatter(toml),
                                      PartialLint.partialLint(toml),
                                      PartialFiles.partialFiles(toml),
                                      PartialBlueprint.partialBlueprint(toml),
                                      toml.getStringList("project", "sourceDirectories"),
                                      toml.getStringList("lint", "excludePackages"),
                                      PartialLayers.partialLayers(toml),
                                      PartialTree.partialTree(toml),
                                      toml.getParsed("lint", "mode", JbctMode.ALLOWED, JbctMode::fromToken),
                                      basePackage(toml));

        return toml.requireNoTypeMismatches()
                   .map(_ -> layer);
    }

    /// The explicit mode override (`--mode`, `-Djbct.mode`) as a layer of its own, folded after every file layer.
    static PartialConfig modeOverride(JbctMode mode) {
        return new PartialConfig(PartialFormatter.EMPTY,
                                 PartialLint.EMPTY,
                                 PartialFiles.EMPTY,
                                 PartialBlueprint.EMPTY,
                                 none(),
                                 none(),
                                 PartialLayers.EMPTY,
                                 PartialTree.EMPTY,
                                 some(mode),
                                 none());
    }

    /// `[project] basePackage`: a TOML string holding a dotted Java package name, none of whose segments is a keyword
    /// or literal. Anything else, a non-string value included (`basePackage = true`), is recorded as a mismatch and
    /// refused with the file, key and value named.
    private static Option<String> basePackage(TomlDocument toml) {
        var isString = toml.rawValue("project", "basePackage").map(String.class::isInstance).or(true);

        return toml.getParsed("project", "basePackage", BASE_PACKAGE_EXPECTED, raw -> packageName(isString, raw));
    }

    private static Option<String> packageName(boolean isString, String raw) {
        return isString && SourceVersion.isName(raw)
               ? some(raw)
               : none();
    }

    /// Fold a nearer (higher priority) layer onto this one — every key it sets wins, key by key.
    PartialConfig mergeWith(PartialConfig nearer) {
        return new PartialConfig(formatter.mergeWith(nearer.formatter),
                                 lint.mergeWith(nearer.lint),
                                 files.mergeWith(nearer.files),
                                 blueprint.mergeWith(nearer.blueprint),
                                 nearer.sourceDirectories.orElse(sourceDirectories),
                                 nearer.excludePackages.orElse(excludePackages),
                                 layers.mergeWith(nearer.layers),
                                 tree.mergeWith(nearer.tree),
                                 nearer.mode.orElse(mode),
                                 nearer.basePackage.orElse(basePackage));
    }

    /// Apply the built-in defaults to every key still absent after folding.
    JbctConfig materialize() {
        return JbctConfig.jbctConfig(formatter.materialize(),
                                     lint.materialize(),
                                     files.materialize(),
                                     blueprint.materialize(),
                                     sourceDirectories.or(JbctConfig.DEFAULT.sourceDirectories()),
                                     excludePackages.or(JbctConfig.DEFAULT.excludePackages()),
                                     layers.materialize(),
                                     tree.materialize(),
                                     mode.or(JbctConfig.DEFAULT.mode()),
                                     basePackage);
    }

    /// `[format]` section of one layer.
    record PartialFormatter(Option<Integer> maxLineLength,
                            Option<Integer> indentSize,
                            Option<Boolean> useTabs,
                            Option<Boolean> organizeImports) {
        static final PartialFormatter EMPTY = new PartialFormatter(none(), none(), none(), none());

        static PartialFormatter partialFormatter(TomlDocument toml) {
            return new PartialFormatter(toml.getInt("format", "maxLineLength"),
                                        toml.getInt("format", "indentSize"),
                                        toml.getBoolean("format", "useTabs"),
                                        toml.getBoolean("format", "organizeImports"));
        }

        PartialFormatter mergeWith(PartialFormatter nearer) {
            return new PartialFormatter(nearer.maxLineLength.orElse(maxLineLength),
                                        nearer.indentSize.orElse(indentSize),
                                        nearer.useTabs.orElse(useTabs),
                                        nearer.organizeImports.orElse(organizeImports));
        }

        FormatterConfig materialize() {
            return FormatterConfig.formatterConfig(maxLineLength.or(FormatterConfig.DEFAULT.maxLineLength()),
                                                   indentSize.or(FormatterConfig.DEFAULT.indentSize()),
                                                   useTabs.or(FormatterConfig.DEFAULT.useTabs()),
                                                   organizeImports.or(FormatterConfig.DEFAULT.organizeImports()));
        }
    }

    /// `[lint]` scalars plus the per-rule settings written in `[lint.rules]` by one layer.
    ///
    /// Rule settings are held as a per-rule map rather than as the linter's severity map plus
    /// disabled set, because only a single value per rule can be folded unambiguously: a nearer
    /// layer writing `JBCT-STY-01 = "error"` must both raise the severity and lift an inherited
    /// `"off"`.
    ///
    /// `[lint.naming] add / remove` (#2529) are two more per-key lists: each folds nearest-wins like every other list
    /// key, so a parent layer's `add` and a child layer's `remove` both reach the resolved word lists.
    record PartialLint(Option<Boolean> failOnWarning,
                       Map<String, RuleSetting> rules,
                       Option<List<String>> namingAdd,
                       Option<List<String>> namingRemove) {
        static final PartialLint EMPTY = new PartialLint(none(), Map.of(), none(), none());

        /// Rules retired from the registry, each with the sentence naming what replaces it (C8).
        private static final Map<String, String> RETIRED_RULES = Map.of("JBCT-ARCH-04",
                                                                        "use JBCT-TREE-01, which judges sideways imports from [project] basePackage",
                                                                        "JBCT-SEAL-02",
                                                                        "use JBCT-CAUSE-01, which absorbed it",
                                                                        "JBCT-MIX-01",
                                                                        "use JBCT-IO-01, which allows I/O references only in I/O code",
                                                                        "JBCT-ARCH-02",
                                                                        "use JBCT-IO-02, which allows lift(...) only in I/O code");

        private static final String NAMING = "lint.naming";
        private static final Set<String> NAMING_KEYS = Set.of("add", "remove");
        private static final String NAMING_KEYS_EXPECTED = "one of the keys: add, remove";
        private static final String NAMING_WORDS_EXPECTED = "an array of words made of letters and digits, e.g. [\"Saga\"]";

        PartialLint {
            rules = Map.copyOf(rules);
        }

        static PartialLint partialLint(TomlDocument toml) {
            return refusingUnknownNamingKeys(toml,
                                             new PartialLint(toml.getBoolean("lint", "failOnWarning"),
                                                             ruleSettings(toml),
                                                             namingWords(toml, "add"),
                                                             namingWords(toml, "remove")));
        }

        PartialLint mergeWith(PartialLint nearer) {
            return new PartialLint(nearer.failOnWarning.orElse(failOnWarning),
                                   mergedRules(nearer.rules),
                                   nearer.namingAdd.orElse(namingAdd),
                                   nearer.namingRemove.orElse(namingRemove));
        }

        LintConfig materialize() {
            return LintConfig.lintConfig(materializedSeverities(),
                                         materializedDisabledRules(),
                                         failOnWarning.or(LintConfig.DEFAULT.failOnWarning()),
                                         TechnicalWords.technicalWords(namingAdd.or(List.of()),
                                                                       namingRemove.or(List.of())));
        }

        /// A word list holding a word [TechnicalWords#problem(String)] refuses (not letters and digits) is recorded on the document and refused by [PartialConfig#partialConfig] naming the key,
        /// the value and each such word with its reason; a wrong TOML type is recorded by the typed read.
        private static Option<List<String>> namingWords(TomlDocument toml, String key) {
            return toml.getStringList(NAMING, key)
                       .flatMap(words -> namingProblems(words).isEmpty()
                                         ? some(words)
                                         : toml.getParsed(NAMING,
                                                          key,
                                                          NAMING_WORDS_EXPECTED + "; " + namingProblems(words),
                                                          _ -> none()));
        }

        private static String namingProblems(List<String> words) {
            return words.stream()
                        .flatMap(word -> TechnicalWords.problem(word).stream())
                        .collect(Collectors.joining("; "));
        }

        /// A key under `[lint.naming]` other than `add` and `remove` is a typo that would otherwise change nothing:
        /// the read is recorded so the load refuses it naming the key, the value and the allowed keys.
        private static PartialLint refusingUnknownNamingKeys(TomlDocument toml, PartialLint layer) {
            toml.keys(NAMING)
                .stream()
                .filter(key -> !NAMING_KEYS.contains(key))
                .forEach(key -> toml.getParsed(NAMING,
                                               key,
                                               NAMING_KEYS_EXPECTED,
                                               _ -> none()));

            return layer;
        }

        /// A severity token no rule setting accepts (`JBCT-STY-01 = "eror"`) is recorded on the document and
        /// refused by [PartialConfig#partialConfig] naming the key, the value and the allowed tokens (#1455);
        /// it used to leave the layer silent about that rule.
        private static Map<String, RuleSetting> ruleSettings(TomlDocument toml) {
            return toml.keys("lint.rules")
                       .stream()
                       .filter(rule -> isRegistered(toml, rule))
                       .flatMap(rule -> parsedSetting(toml, rule))
                       .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
        }

        /// A `[lint.rules]` key that is no registry ID (#2526, C8) is a typo or a retired rule that would otherwise
        /// change nothing: the read is recorded so the load refuses it naming the key, the value and either the
        /// replacement of a retired rule or the registry-ID shape; the key then reaches no setting.
        private static boolean isRegistered(TomlDocument toml, String rule) {
            return RuleCategoryMapping.isKnown(rule) || refusedUnregistered(toml, rule);
        }

        private static boolean refusedUnregistered(TomlDocument toml, String rule) {
            return toml.getParsed("lint.rules",
                                  rule,
                                  unregisteredExpectation(rule),
                                  _ -> none())
                       .isPresent();
        }

        private static String unregisteredExpectation(String rule) {
            return RETIRED_RULES.containsKey(rule)
                   ? "a registered rule ID (this one is retired); " + RETIRED_RULES.get(rule)
                   : "a rule ID of the registry, e.g. JBCT-RET-01";
        }

        private static Stream<Map.Entry<String, RuleSetting>> parsedSetting(TomlDocument toml, String rule) {
            return toml.getParsed("lint.rules", rule, RuleSetting.ALLOWED, RuleSetting::ruleSetting)
                       .map(setting -> Map.entry(rule, setting))
                       .stream();
        }

        private Map<String, RuleSetting> mergedRules(Map<String, RuleSetting> nearer) {
            return Stream.concat(rules.entrySet().stream(),
                                 nearer.entrySet().stream())
                         .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                               Map.Entry::getValue,
                                                               (inherited, nearest) -> nearest));
        }

        private Map<String, DiagnosticSeverity> materializedSeverities() {
            return Stream.concat(LintConfig.DEFAULT.ruleSeverities().entrySet().stream(),
                                 rules.entrySet()
                                      .stream()
                                      .flatMap(entry -> severityEntry(entry.getKey(),
                                                                      entry.getValue())))
                         .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                               Map.Entry::getValue,
                                                               (builtIn, configured) -> configured));
        }

        private static Stream<Map.Entry<String, DiagnosticSeverity>> severityEntry(String ruleId, RuleSetting setting) {
            return setting.severity()
                          .map(severity -> Map.entry(ruleId, severity))
                          .stream();
        }

        private Set<String> materializedDisabledRules() {
            return Stream.concat(LintConfig.DEFAULT.disabledRules().stream().filter(this::staysDisabled),
                                 rules.entrySet().stream().filter(PartialLint::isOff).map(Map.Entry::getKey))
                         .collect(Collectors.toUnmodifiableSet());
        }

        /// A rule disabled by default stays disabled unless some layer explicitly re-enabled it.
        private boolean staysDisabled(String ruleId) {
            return option(rules.get(ruleId)).map(RuleSetting::isOff)
                         .or(true);
        }

        private static boolean isOff(Map.Entry<String, RuleSetting> entry) {
            return entry.getValue()
                        .isOff();
        }
    }

    /// `[files]` section of one layer.
    record PartialFiles(Option<Long> maxFileSize, Option<List<String>> excludes) {
        static final PartialFiles EMPTY = new PartialFiles(none(), none());

        static PartialFiles partialFiles(TomlDocument toml) {
            return new PartialFiles(toml.getLong("files", "maxFileSize"), toml.getStringList("files", "excludes"));
        }

        PartialFiles mergeWith(PartialFiles nearer) {
            return new PartialFiles(nearer.maxFileSize.orElse(maxFileSize), nearer.excludes.orElse(excludes));
        }

        FilesConfig materialize() {
            return new FilesConfig(maxFileSize.or(FilesConfig.DEFAULT.maxFileSize()),
                                   excludes.or(FilesConfig.DEFAULT.excludes()));
        }
    }

    /// `[blueprint]` section of one layer.
    record PartialBlueprint(Option<BlueprintConfig.SchemaMode> schema) {
        static final PartialBlueprint EMPTY = new PartialBlueprint(none());

        static PartialBlueprint partialBlueprint(TomlDocument toml) {
            return new PartialBlueprint(toml.getParsed("blueprint",
                                                       "schema",
                                                       BlueprintConfig.SchemaMode.ALLOWED,
                                                       BlueprintConfig.SchemaMode::schemaMode));
        }

        PartialBlueprint mergeWith(PartialBlueprint nearer) {
            return new PartialBlueprint(nearer.schema.orElse(schema));
        }

        BlueprintConfig materialize() {
            return new BlueprintConfig(schema.or(BlueprintConfig.DEFAULT.schema()));
        }
    }

    /// `[lint.layers]` section of one layer.
    record PartialLayers(Option<List<String>> domainGlobs,
                         Option<List<String>> applicationGlobs,
                         Option<List<String>> adapterGlobs,
                         Option<List<String>> bootstrapGlobs,
                         Option<List<String>> sliceGlobs) {
        static final PartialLayers EMPTY = new PartialLayers(none(), none(), none(), none(), none());

        static PartialLayers partialLayers(TomlDocument toml) {
            return new PartialLayers(toml.getStringList("lint.layers", "domain"),
                                     toml.getStringList("lint.layers", "application"),
                                     toml.getStringList("lint.layers", "adapter"),
                                     toml.getStringList("lint.layers", "bootstrap"),
                                     toml.getStringList("lint.layers", "slices"));
        }

        PartialLayers mergeWith(PartialLayers nearer) {
            return new PartialLayers(nearer.domainGlobs.orElse(domainGlobs),
                                     nearer.applicationGlobs.orElse(applicationGlobs),
                                     nearer.adapterGlobs.orElse(adapterGlobs),
                                     nearer.bootstrapGlobs.orElse(bootstrapGlobs),
                                     nearer.sliceGlobs.orElse(sliceGlobs));
        }

        LayerConfig materialize() {
            return LayerConfig.layerConfig(domainGlobs.or(LayerConfig.DEFAULT.domainGlobs()),
                                           applicationGlobs.or(LayerConfig.DEFAULT.applicationGlobs()),
                                           adapterGlobs.or(LayerConfig.DEFAULT.adapterGlobs()),
                                           bootstrapGlobs.or(LayerConfig.DEFAULT.bootstrapGlobs()),
                                           sliceGlobs.or(LayerConfig.DEFAULT.sliceGlobs()));
        }
    }

    /// `[lint.tree]` section of one layer (#2526).
    record PartialTree(Option<List<String>> excludeGlobs) {
        static final PartialTree EMPTY = new PartialTree(none());

        static PartialTree partialTree(TomlDocument toml) {
            return new PartialTree(toml.getStringList("lint.tree", "exclude"));
        }

        PartialTree mergeWith(PartialTree nearer) {
            return new PartialTree(nearer.excludeGlobs.orElse(excludeGlobs));
        }

        TreeConfig materialize() {
            return TreeConfig.treeConfig(excludeGlobs.or(TreeConfig.DEFAULT.excludeGlobs()));
        }
    }

    /// A single `[lint.rules]` entry as written in one layer: a severity, or `off`.
    ///
    /// Modelled as one value per rule so that folding is a plain per-key override; the linter's
    /// two-collection shape (severities + disabled set) is reconstructed in [PartialLint#materialize].
    enum RuleSetting {
        ERROR(some(DiagnosticSeverity.ERROR)),
        WARNING(some(DiagnosticSeverity.WARNING)),
        INFO(some(DiagnosticSeverity.INFO)),
        OFF(none());
        static final String ALLOWED = "one of: error, warning (warn), info, off (disabled)";
        private final Option<DiagnosticSeverity> severity;
        RuleSetting(Option<DiagnosticSeverity> severity) {
            this.severity = severity;
        }
        /// Parse a TOML severity token. An unrecognised token yields [Option#none()]; the layer parser
        /// refuses it (see [PartialLint]) rather than treating the rule as unset.
        static Option<RuleSetting> ruleSetting(String raw) {
            return switch (raw.toLowerCase(Locale.ROOT)) {
                case "off", "disabled" -> some(OFF);
                case "error" -> some(ERROR);
                case "warning", "warn" -> some(WARNING);
                case "info" -> some(INFO);
                default -> none();
            };
        }
        Option<DiagnosticSeverity> severity() {
            return severity;
        }
        boolean isOff() {
            return this == OFF;
        }
    }
}
