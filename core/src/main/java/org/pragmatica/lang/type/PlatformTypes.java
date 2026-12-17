/*
 *  Copyright (c) 2026 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */
package org.pragmatica.lang.type;

import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;


/// The one answer to "is this class provided by the JDK platform?": the class lies in a package that a JDK platform
/// module exports without qualification. Build-time tools that must agree with a slice's runtime loader share it: the
/// slice processor leaves such a class out of the manifest it writes, and the packaging gate accepts such a class as
/// resolved, so neither keeps a list of JDK packages.
///
/// The view is the JDK the tool runs on, read from its system module image. Packages a platform module does not export
/// (`jdk.internal.*`, `sun.*`) and qualified exports are not visible to application code, so they are not platform
/// classes here. The answer is by package, not by class file: a name in an exported platform package counts, whether or
/// not that exact class exists.
///
/// The name may be a canonical (`java.util.Map.Entry`), binary (`java.util.Map$Entry`) or internal
/// (`java/util/Map$Entry`) name, with array brackets (`java.math.BigDecimal[]`); the package is the longest dotted
/// prefix that is a platform package.
public sealed interface PlatformTypes {
    /// The packages of the JDK system image, and those among them exported to everyone.
    record Image(Set<String> packages, Set<String> exported) {
        private static final String ARRAY_SUFFIX = "[]";

        static Image image() {
            var descriptors = ModuleFinder.ofSystem().findAll().stream().map(ModuleReference::descriptor).toList();

            return new Image(collect(descriptors.stream().flatMap(d -> d.packages()
                                                                        .stream())),
                             collect(descriptors.stream().flatMap(Image::unqualifiedExports)));
        }

        boolean provides(String className) {
            return inExportedPackage(className.replace('/', '.').replace(ARRAY_SUFFIX, ""));
        }

        private boolean inExportedPackage(String name) {
            var dot = name.lastIndexOf('.');
            var prefix = name.substring(0, Math.max(dot, 0));

            return dot > 0 && (packages.contains(prefix)
                               ? exported.contains(prefix)
                               : inExportedPackage(prefix));
        }

        private static Stream<String> unqualifiedExports(ModuleDescriptor descriptor) {
            return descriptor.exports()
                             .stream()
                             .filter(export -> !export.isQualified())
                             .map(ModuleDescriptor.Exports::source);
        }

        private static Set<String> collect(Stream<String> names) {
            return names.collect(Collectors.toUnmodifiableSet());
        }
    }

    /// The JDK image of this JVM, read once.
    Image PLATFORM = Image.image();

    /// Whether the class is in an exported package of a JDK platform module.
    static boolean isPlatformClass(String className) {
        return PLATFORM.provides(className);
    }

    record unused() implements PlatformTypes {}
}
