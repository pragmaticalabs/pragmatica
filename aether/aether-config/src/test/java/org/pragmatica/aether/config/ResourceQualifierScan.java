// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import org.pragmatica.testlogging.SourceWalk;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;


/// The sections the repository's resource qualifiers bind, read from the main sources: every
/// `@ResourceQualifier(type = T.class, config = "name")`, a `Topic` constant name resolved to its topic, together with
/// the keys of the config records the factories of `T` bind. An empty record names no key: the section is loaded
/// bare. A type no factory serves gets [#PROBE_KEY] alone, which only an open section accepts.
final class ResourceQualifierScan {
    /// A key no node section registers.
    static final String PROBE_KEY = "resource_probe_key";

    /// String literals, character literals and trailing comments match first and leave group 1 empty, so an annotation
    /// is found anywhere on its line but never inside one of them. The literal loops are possessive: a plain
    /// alternation under `*` overflows the stack on a long literal.
    private static final Pattern ANNOTATION = Pattern.compile("\"[^\"\\\\\\n]*+(?:\\\\.[^\"\\\\\\n]*+)*+\""
                                                              + "|'(?:\\\\.[^'\\n]*+|[^'\\\\\\n])'|//[^\\n]*"
                                                              + "|@ResourceQualifier\\s*\\(([^)]*)\\)");
    private static final Pattern TYPE = Pattern.compile("\\btype\\s*=\\s*([\\w.]+)\\.class");
    private static final Pattern CONFIG = Pattern.compile("\\bconfig\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern CONSTANT = Pattern.compile("[A-Z][A-Za-z0-9_]*");
    private static final Pattern FACTORY = Pattern.compile("implements\\s+ResourceFactory<\\s*(\\w+)\\s*,\\s*(\\w+)\\s*>");

    /// A section name a qualifier binds and the keys its config type reads.
    record Qualifier(String section, Set<String> keys) {
        static Qualifier qualifier(String section, Set<String> keys) {
            return new Qualifier(section, keys);
        }

        String document() {
            return "[" + section + "]\n" + keys.stream()
                                              .map(key -> key + " = \"x\"\n")
                                              .collect(Collectors.joining());
        }
    }

    /// The qualifiers, the number of annotations they were read from (one without a section counts too), and the
    /// top-level directories under the scan root that bind at least one section.
    record Report(List<Qualifier> qualifiers, int annotations, Set<String> sectionRoots) {
        static Report report(List<Qualifier> qualifiers, int annotations, Set<String> sectionRoots) {
            return new Report(qualifiers, annotations, sectionRoots);
        }
    }

    /// One annotation: the source that writes it and its attributes.
    private record Annotation(Path source, String attributes) {
        static Annotation annotation(Path source, String attributes) {
            return new Annotation(source, attributes);
        }
    }

    private final Map<Path, String> sources;

    private ResourceQualifierScan(Map<Path, String> sources) {
        this.sources = sources;
    }

    static Report report(Path root) {
        return new ResourceQualifierScan(mainSources(root)).scan(root);
    }

    private Report scan(Path root) {
        var annotations = sources.entrySet()
                                 .stream()
                                 .flatMap(source -> annotations(source.getKey(), source.getValue()))
                                 .toList();
        var qualifiers = annotations.stream()
                                    .flatMap(annotation -> boundSections(annotation.attributes()))
                                    .distinct()
                                    .toList();
        var sectionRoots = annotations.stream()
                                      .filter(annotation -> boundSections(annotation.attributes()).findAny()
                                                                                                  .isPresent())
                                      .map(annotation -> topDirectory(root, annotation.source()))
                                      .collect(Collectors.toCollection(LinkedHashSet::new));

        return Report.report(qualifiers, annotations.size(), sectionRoots);
    }

    private static Stream<Annotation> annotations(Path file, String source) {
        return ANNOTATION.matcher(withoutComments(source))
                         .results()
                         .filter(match -> match.group(1) != null)
                         .map(match -> Annotation.annotation(file, match.group(1)));
    }

    private static String topDirectory(Path root, Path source) {
        return root.relativize(source)
                   .getName(0)
                   .toString();
    }

    private Stream<Qualifier> boundSections(String attributes) {
        if (!attributes.contains("config")) {
            return Stream.empty();
        }

        var config = required(CONFIG, attributes).group(1);

        // a generator template placeholder, not a section name
        if (config.contains("{")) {
            return Stream.empty();
        }

        var type = simpleName(required(TYPE, attributes).group(1));

        return sectionNames(config).map(name -> Qualifier.qualifier(name, configKeys(type)));
    }

    private Stream<String> sectionNames(String config) {
        if (!CONSTANT.matcher(config).matches()) {
            return Stream.of(config);
        }

        var constant = Pattern.compile("\\b" + config + "\\s*=\\s*Topic\\.topic\\(\\s*\"([^\"]+)\"");
        var topics = sources.values()
                            .stream()
                            .flatMap(source -> constant.matcher(source).results())
                            .map(match -> match.group(1))
                            .distinct()
                            .toList();

        if (topics.isEmpty()) {
            throw new AssertionError("no Topic constant resolves qualifier config " + config);
        }

        return topics.stream();
    }

    private Set<String> configKeys(String type) {
        var records = sources.entrySet()
                             .stream()
                             .flatMap(source -> FACTORY.matcher(source.getValue())
                                                       .results()
                                                       .filter(match -> match.group(1).equals(type))
                                                       .map(match -> recordKeys(source.getKey(), match.group(2)).toList()))
                             .toList();

        return records.isEmpty()
               ? Set.of(PROBE_KEY)
               : records.stream()
                        .flatMap(List::stream)
                        .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private Stream<String> recordKeys(Path factory, String config) {
        var file = configFile(factory, config);
        var source = withoutComments(sources.get(file));
        var header = Pattern.compile("\\brecord\\s+" + config + "\\s*\\(").matcher(source);

        if (!header.find()) {
            throw new AssertionError("the keys of " + config + " cannot be named: no record header in " + file);
        }

        return components(source, header.end()).stream()
                                               .filter(name -> !name.isEmpty())
                                               .map(ResourceQualifierScan::snakeCase);
    }

    /// The source declaring the factory's config type: the imported one, else the one of the factory's package,
    /// which may sit in another module.
    private Path configFile(Path factory, String config) {
        var imported = Pattern.compile("(?m)^import\\s+([\\w.]+\\." + config + ");").matcher(sources.get(factory));
        var suffix = imported.find()
                     ? Path.of(imported.group(1).replace('.', '/') + ".java")
                     : Path.of(packagePath(factory), config + ".java");

        return sources.keySet()
                      .stream()
                      .filter(path -> path.endsWith(suffix))
                      .findFirst()
                      .orElseThrow(() -> new AssertionError("no source " + suffix + " for a config of " + factory));
    }

    private static String packagePath(Path source) {
        var directory = source.getParent().toString().replace('\\', '/');
        var marker = "/src/main/java/";

        return directory.substring(directory.indexOf(marker) + marker.length());
    }

    /// The component names of a record header, from the position after its opening parenthesis.
    private static List<String> components(String source, int from) {
        var names = new ArrayList<String>();
        var component = new StringBuilder();
        var depth = 0;

        for (var i = from; depth >= 0; i++) {
            var c = source.charAt(i);

            depth += "(<[".indexOf(c) >= 0 ? 1 : ")>]".indexOf(c) >= 0 ? -1 : 0;

            if (depth < 0 || (depth == 0 && c == ',')) {
                var words = component.toString().strip().split("\\s+");

                names.add(words[words.length - 1]);
                component.setLength(0);
            } else {
                component.append(c);
            }
        }

        return names;
    }

    private static String snakeCase(String camelCase) {
        return camelCase.replaceAll("(?<=.)(\\p{Lu})", "_$1")
                        .toLowerCase();
    }

    private static String simpleName(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static MatchResult required(Pattern pattern, String attributes) {
        return pattern.matcher(attributes)
                      .results()
                      .findFirst()
                      .orElseThrow(() -> new AssertionError("unreadable @ResourceQualifier(" + attributes + ")"));
    }

    private static String withoutComments(String source) {
        return source.lines()
                     .filter(line -> !line.strip().startsWith("//") && !line.strip().startsWith("*")
                                     && !line.strip().startsWith("/*"))
                     .collect(Collectors.joining("\n"));
    }

    private static Map<Path, String> mainSources(Path root) {
        var found = new LinkedHashMap<Path, String>();

        try {
            for (var file : SourceWalk.files(root)) {
                var path = file.toString().replace('\\', '/');

                if (path.contains("/src/main/java/") && path.endsWith(".java")) {
                    found.put(file, Files.readString(file));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        return found;
    }
}
