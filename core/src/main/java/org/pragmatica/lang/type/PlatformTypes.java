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
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;

import static org.pragmatica.lang.Option.option;


/// The one answer to "is this class provided by the JDK platform?": the class is in the JDK image, in a package that
/// a JDK platform module exports without qualification. Build-time tools that must agree with a slice's runtime
/// loader share it: the slice processor leaves such a class out of the manifest it writes, and the packaging gate
/// accepts such a class as resolved, so neither keeps a list of JDK packages.
///
/// The view is the JDK the tool runs on, read from its system module image. Packages a platform module does not export
/// (`jdk.internal.*`, `sun.*`) and qualified exports are not visible to application code, so they are not platform
/// classes here. The answer is by class file: `javax.xml.bind.JAXBContext` is no platform class on a JDK that no
/// longer ships it, and neither is `java.util.Nonexistent`.
///
/// The name may be a canonical (`java.util.Map.Entry`), binary (`java.util.Map$Entry`) or internal
/// (`java/util/Map$Entry`) name. An array type (`java.time.Instant[]`) is not a class name: the caller strips the
/// brackets and asks about the element class.
public sealed interface PlatformTypes {
    /// The packages the JDK exports without qualification, each with the name of the platform module that holds it.
    record Image(Map<String, String> exportedPackages) {
        private static final FileSystem JRT = FileSystems.getFileSystem(URI.create("jrt:/"));

        static Image image() {
            return new Image(ModuleFinder.ofSystem()
                                         .findAll()
                                         .stream()
                                         .map(ModuleReference::descriptor)
                                         .flatMap(Image::unqualifiedExports)
                                         .collect(Collectors.toUnmodifiableMap(Export::packageName,
                                                                               Export::moduleName,
                                                                               (first, second) -> first)));
        }

        boolean provides(String className) {
            var name = className.replace('/', '.');

            return IntStream.range(0,
                                   name.length())
                            .filter(index -> name.charAt(index) == '.')
                            .anyMatch(index -> declares(name.substring(0, index),
                                                        name.substring(index + 1)));
        }

        /// Whether the exported package holds the class; the rest of the name is a class, nested ones joined by `$`.
        private boolean declares(String packageName, String classPath) {
            return option(exportedPackages.get(packageName)).map(moduleName -> hasClassFile(moduleName,
                                                                                            classFile(packageName,
                                                                                                      classPath)))
                         .or(false);
        }

        private static String classFile(String packageName, String classPath) {
            return packageName.replace('.', '/') + "/" + classPath.replace('.', '$') + ".class";
        }

        private static boolean hasClassFile(String moduleName, String resource) {
            return Files.exists(JRT.getPath("/modules", moduleName, resource));
        }

        private static Stream<Export> unqualifiedExports(ModuleDescriptor descriptor) {
            return descriptor.exports()
                             .stream()
                             .filter(export -> !export.isQualified())
                             .map(export -> Export.export(export.source(),
                                                          descriptor.name()));
        }

        private record Export(String packageName, String moduleName) {
            static Export export(String packageName, String moduleName) {
                return new Export(packageName, moduleName);
            }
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
