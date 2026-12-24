package org.pragmatica.jbct.init;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.io.FileOps;


/// Where the slices of an existing project live, and where their shared I/O code goes.
///
/// A slice is a main source file that imports the `@Slice` annotation (by name or by wildcard) and carries it. The `io`
/// package of the JBCT package model sits in the use case package of the slice that uses it, and at the lowest common
/// ancestor of the slice packages when several slices do; a project with no slice yet gets it at the base package.
public sealed interface SlicePackages permits SlicePackages.Sealed {
    Pattern SLICE_IMPORT = Pattern.compile("(?m)^import\\s+org\\.pragmatica\\.aether\\.slice\\.annotation\\.(Slice|\\*)\\s*;");

    Pattern SLICE_ANNOTATION = Pattern.compile("(?m)^\\s*@Slice\\b");

    Pattern PACKAGE_DECLARATION = Pattern.compile("(?m)^package\\s+([\\w.]+)\\s*;");

    /// The distinct packages of the project's slices, sorted.
    static Result<List<String>> slicePackages(Path projectDir) {
        var sources = projectDir.resolve("src/main/java");

        return Files.isDirectory(sources)
               ? FileOps.walk(sources, SlicePackages::isJavaFile).flatMap(SlicePackages::slicePackagesOf)
               : Result.success(List.of());
    }

    private static Result<List<String>> slicePackagesOf(List<Path> files) {
        return Result.allOf(files.stream().map(FileOps::readString).toList()).map(SlicePackages::distinctSlicePackages);
    }

    private static List<String> distinctSlicePackages(List<String> sources) {
        return sources.stream()
                      .flatMap(source -> slicePackage(source).stream())
                      .distinct()
                      .sorted()
                      .toList();
    }

    /// The `io` package for the given slice packages: under their lowest common ancestor, else under the base package.
    static String ioPackage(String basePackage, List<String> slicePackages) {
        return Option.option(commonAncestor(slicePackages))
                     .filter(Verify.Is::notBlank)
                     .or(basePackage) + ".io";
    }

    private static String commonAncestor(List<String> packages) {
        return packages.isEmpty()
               ? ""
               : String.join(".",
                             packages.stream()
                                     .skip(1)
                                     .map(SlicePackages::segments)
                                     .reduce(segments(packages.getFirst()),
                                             SlicePackages::commonPrefix));
    }

    /// The package of a source that declares a slice, empty for any other source.
    static Option<String> slicePackage(String source) {
        return SLICE_IMPORT.matcher(source).find() && SLICE_ANNOTATION.matcher(source).find()
               ? packageOf(source)
               : Option.none();
    }

    private static Option<String> packageOf(String source) {
        var declaration = PACKAGE_DECLARATION.matcher(source);

        return declaration.find()
               ? Option.some(declaration.group(1))
               : Option.none();
    }

    private static boolean isJavaFile(Path path) {
        return Files.isRegularFile(path) && path.getFileName()
                                                .toString()
                                                .endsWith(".java");
    }

    private static String[] segments(String packageName) {
        return packageName.split("\\.");
    }

    private static String[] commonPrefix(String[] first, String[] second) {
        var shared = IntStream.range(0,
                                     Math.min(first.length, second.length))
                              .takeWhile(index -> first[index].equals(second[index]))
                              .count();

        return Arrays.copyOf(first, (int) shared);
    }

    final class Sealed implements SlicePackages {
        private Sealed() {}
    }
}
