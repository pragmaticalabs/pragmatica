package org.pragmatica.jbct.lint;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.pragmatica.jbct.config.JbctConfig;
import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.layer.LayerClassifier;
import org.pragmatica.jbct.lint.layer.LayerConfig;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.jbct.shared.PackageGlob;
import org.pragmatica.lang.Option;


/// Context for lint analysis providing configuration.
///
/// `excludePackages` entries are [PackageGlob] globs: `*` matches one package segment, `**` matches
/// zero or more, so `com.example.generated.**` excludes `com.example.generated` itself along with
/// everything beneath it.
///
/// `mode` and `basePackage` are the source root's `[lint] mode` and `[project] basePackage` (#2525); the rules read
/// them once they declare the modes they run in.
///
/// `tree` is the source root's package tree (#2526): `[project] basePackage` with the `[lint.tree]` excludes, present
/// exactly when the TREE rules may judge this root's files. [#fromConfig] builds it from any declared root; the run's
/// resolver takes it away from a test root and from a root whose tree it refused.
public record LintContext(List<Pattern> excludedPackagePatterns,
                          LintConfig config,
                          String fileName,
                          LayerClassifier layers,
                          JbctMode mode,
                          Option<String> basePackage,
                          Option<PackageTree> tree,
                          Set<String> resourceQualifiers,
                          Set<String> declaredAnnotations) {
    public LintContext {
        excludedPackagePatterns = List.copyOf(excludedPackagePatterns);
        resourceQualifiers = Set.copyOf(resourceQualifiers);
        declaredAnnotations = Set.copyOf(declaredAnnotations);
    }

    /// Check if a package should be linted (not in excluded list).
    public boolean shouldLint(String packageName) {
        if (excludedPackagePatterns.isEmpty()) {
            return true;
        }

        return excludedPackagePatterns.stream()
                                      .noneMatch(pattern -> pattern.matcher(packageName)
                                                                   .matches());
    }

    /// Get the configured severity for a rule.
    public DiagnosticSeverity severityFor(String ruleId) {
        return config.ruleSeverities()
                     .getOrDefault(ruleId, DiagnosticSeverity.WARNING);
    }

    /// Check if a rule is enabled.
    public boolean isRuleEnabled(String ruleId) {
        return ! config.disabledRules()
                       .contains(ruleId);
    }

    /// Factory method with default configuration.
    public static LintContext defaultContext() {
        return new LintContext(List.of(),
                               LintConfig.defaultConfig(),
                               "Unknown.java",
                               LayerClassifier.conventionsOnly(),
                               JbctMode.DEFAULT,
                               Option.none(),
                               Option.none(),
                               Set.of(),
                               Set.of());
    }

    /// Factory method with custom excluded package patterns.
    public static LintContext lintContext(List<String> excludePackages) {
        var patterns = excludePackages.stream().map(PackageGlob::compile).toList();

        return new LintContext(patterns,
                               LintConfig.defaultConfig(),
                               "Unknown.java",
                               LayerClassifier.conventionsOnly(),
                               JbctMode.DEFAULT,
                               Option.none(),
                               Option.none(),
                               Set.of(),
                               Set.of());
    }

    /// Builder-style method to set config.
    public LintContext withConfig(LintConfig config) {
        return new LintContext(excludedPackagePatterns,
                               config,
                               fileName,
                               layers,
                               mode,
                               basePackage,
                               tree,
                               resourceQualifiers,
                               declaredAnnotations);
    }

    /// Builder-style method to set file name.
    public LintContext withFileName(String fileName) {
        return new LintContext(excludedPackagePatterns,
                               config,
                               fileName,
                               layers,
                               mode,
                               basePackage,
                               tree,
                               resourceQualifiers,
                               declaredAnnotations);
    }

    /// Builder-style method to set excluded package patterns from glob strings.
    public LintContext withExcludePackages(List<String> patterns) {
        var compiledPatterns = patterns.stream().map(PackageGlob::compile).toList();

        return new LintContext(compiledPatterns,
                               config,
                               fileName,
                               layers,
                               mode,
                               basePackage,
                               tree,
                               resourceQualifiers,
                               declaredAnnotations);
    }

    /// Builder-style method to set the package-classification engine from layer config.
    public LintContext withLayers(LayerConfig layerConfig) {
        return new LintContext(excludedPackagePatterns,
                               config,
                               fileName,
                               LayerClassifier.from(layerConfig),
                               mode,
                               basePackage,
                               tree,
                               resourceQualifiers,
                               declaredAnnotations);
    }

    /// Builder-style method to set the source root's mode and project root package from its configuration.
    public LintContext withProject(JbctMode mode, Option<String> basePackage) {
        return new LintContext(excludedPackagePatterns,
                               config,
                               fileName,
                               layers,
                               mode,
                               basePackage,
                               tree,
                               resourceQualifiers,
                               declaredAnnotations);
    }

    /// Builder-style method to set the package tree the TREE rules judge against; none silences them.
    public LintContext withTree(Option<PackageTree> tree) {
        return new LintContext(excludedPackagePatterns,
                               config,
                               fileName,
                               layers,
                               mode,
                               basePackage,
                               tree,
                               resourceQualifiers,
                               declaredAnnotations);
    }

    /// The `@ResourceQualifier` annotations the run's own main sources declare.
    public LintContext withResourceQualifiers(Set<String> declared) {
        return new LintContext(excludedPackagePatterns,
                               config,
                               fileName,
                               layers,
                               mode,
                               basePackage,
                               tree,
                               declared,
                               declaredAnnotations);
    }

    /// The annotation types the run's own main sources declare.
    public LintContext withDeclaredAnnotations(Set<String> declared) {
        return new LintContext(excludedPackagePatterns,
                               config,
                               fileName,
                               layers,
                               mode,
                               basePackage,
                               tree,
                               resourceQualifiers,
                               declared);
    }

    /// Factory method from JbctConfig.
    public static LintContext fromConfig(JbctConfig jbctConfig) {
        return lintContext(jbctConfig.excludePackages()).withConfig(jbctConfig.lint())
                          .withLayers(jbctConfig.layers())
                          .withProject(jbctConfig.mode(),
                                       jbctConfig.basePackage())
                          .withTree(jbctConfig.basePackage()
                                              .map(root -> PackageTree.packageTree(root,
                                                                                   jbctConfig.tree())));
    }
}
