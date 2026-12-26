// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import java.util.List;
import java.util.Properties;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.io.IOException;
import java.net.URL;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import org.pragmatica.serialization.MessageFormat;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Option.option;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-LAM-01", "JBCT-LAM-02", "JBCT-NEST-01", "JBCT-UTIL-02", "JBCT-ZONE-03"})
public interface SliceManifest {
    String SLICE_ARTIFACT_ATTR = "Slice-Artifact";
    String SLICE_CLASS_ATTR = "Slice-Class";
    String ENVELOPE_VERSION_ATTR = "Envelope-Version";
    Set<Integer> SUPPORTED_ENVELOPE_VERSIONS = Set.of(1000, 1001, 1002, 1003, 1004, 1005, 1006, 1007);

    static Result<SliceManifestInfo> read(URL jarUrl) {
        return readManifest(jarUrl).flatMap(SliceManifest::parseManifest);
    }

    private static Result<Manifest> readManifest(URL jarUrl) {
        var path = jarUrl.getPath();

        if (path.startsWith("file:")) {
            path = path.substring(5);
        }

        if (path.contains("!")) {
            path = path.substring(0, path.indexOf("!"));
        }

        var jarPath = path;

        return Result.lift(Causes::fromThrowable, () -> new JarFile(jarPath)).flatMap(jarFile -> extractManifest(jarFile,
                                                                                                                 jarUrl));
    }

    private static Result<Manifest> extractManifest(JarFile jarFile, URL jarUrl) {
        return Result.lift(Causes::fromThrowable, () -> extractManifestFromJar(jarFile)).flatMap(opt -> opt.toResult(MANIFEST_NOT_FOUND_FN.apply(jarUrl.toString())));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Option<Manifest> extractManifestFromJar(JarFile jarFile) throws IOException {
        try (jarFile) {
            return option(jarFile.getManifest());
        }
    }

    private static Result<SliceManifestInfo> parseManifest(Manifest manifest) {
        var mainAttrs = manifest.getMainAttributes();
        var envelopeVersion = option(mainAttrs.getValue(ENVELOPE_VERSION_ATTR)).filter(s -> !s.isBlank());

        return option(mainAttrs.getValue(SLICE_ARTIFACT_ATTR)).filter(s -> !s.isBlank())
                     .toResult(MISSING_ARTIFACT_ATTR)
                     .flatMap(artifactStr -> option(mainAttrs.getValue(SLICE_CLASS_ATTR)).filter(s -> !s.isBlank())
                                                   .toResult(MISSING_CLASS_ATTR)
                                                   .flatMap(sliceClass -> Artifact.artifact(artifactStr).map(artifact -> new SliceManifestInfo(artifact,
                                                                                                                                               sliceClass,
                                                                                                                                               envelopeVersion))));
    }

    record SliceManifestInfo(Artifact artifact, String sliceClassName, Option<String> envelopeVersion) {}

    /// The written format of the message type of a topic (or, with `stream`, of a stream), as the slice build recorded it.
    record DeclaredFormat(boolean stream, String config, String messageType, MessageFormat format) {}

    /// The formats a slice's `META-INF/slice/<name>.manifest` declares. A binding without one was built by a version that
    /// did not record it, and is left out.
    static List<DeclaredFormat> declaredFormats(Properties sliceManifest) {
        return Stream.of(indexedPrefixes(sliceManifest, "publish.topics.count", "publish.topic."),
                         indexedPrefixes(sliceManifest, "stream.publishers.count", "stream.publisher."),
                         indexedPrefixes(sliceManifest, "stream.access.count", "stream.access."),
                         indexedPrefixes(sliceManifest, "reactive.count", "reactive."))
                     .flatMap(prefixes -> prefixes)
                     .flatMap(prefix -> declaredFormat(sliceManifest, prefix).stream())
                     .toList();
    }

    private static Stream<String> indexedPrefixes(Properties props, String countKey, String prefix) {
        var count = Result.lift1(Integer::parseInt, props.getProperty(countKey, "0")).or(0);

        return IntStream.range(0, count).mapToObj(index -> prefix + index + ".");
    }

    private static Option<DeclaredFormat> declaredFormat(Properties props, String prefix) {
        var eventType = props.getProperty(prefix + "eventType", "");

        return MessageFormat.storedFormat(props.getProperty(prefix + "format.fingerprint"),
                                          props.getProperty(prefix + "format.lines"))
                            .map(format -> new DeclaredFormat(!eventType.isEmpty(),
                                                              props.getProperty(prefix + "config", ""),
                                                              eventType + props.getProperty(prefix + "messageType", ""),
                                                              format));
    }

    static Result<Unit> checkEnvelopeCompatibility(Option<String> envelopeVersion) {
        return envelopeVersion.map(SliceManifest::validateEnvelopeVersion)
                              .or(Result::unitResult);
    }

    private static Result<Unit> validateEnvelopeVersion(String version) {
        if ("dev".equals(version)) {
            return Result.unitResult();
        }

        return Result.lift1(Integer::parseInt, version).flatMap(v -> SUPPORTED_ENVELOPE_VERSIONS.contains(v)
                                                                     ? Result.unitResult()
                                                                     : UNSUPPORTED_ENVELOPE_VERSION.apply(version).result());
    }

    Fn1<Cause, String> MANIFEST_NOT_FOUND_FN = Causes.forOneValue("Manifest not found in JAR: %s");

    Fn1<Cause, String> UNSUPPORTED_ENVELOPE_VERSION = Causes.forOneValue("Envelope format version %s not supported by this runtime (supported: " + SUPPORTED_ENVELOPE_VERSIONS
                                                                        + ")");

    Cause MISSING_ARTIFACT_ATTR = Causes.cause("Missing required manifest attribute: " + SLICE_ARTIFACT_ATTR
                                              + ". Slice JARs must declare artifact coordinates in manifest.");

    Cause MISSING_CLASS_ATTR = Causes.cause("Missing required manifest attribute: " + SLICE_CLASS_ATTR
                                           + ". Slice JARs must declare the main slice class in manifest.");
}
