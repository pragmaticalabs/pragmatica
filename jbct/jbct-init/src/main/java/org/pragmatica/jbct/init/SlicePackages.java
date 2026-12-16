package org.pragmatica.jbct.init;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;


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

        if (!Files.isDirectory(sources)) {
            return Result.success(List.of());
        }

        try (var files = Files.walk(sources)) {
            var packages = new TreeSet<String>();

            for (var file : files.filter(SlicePackages::isJavaFile).toList()) {
                slicePackage(Files.readString(file)).onPresent(packages::add);
            }

            return Result.success(List.copyOf(packages));
        } catch (IOException e) {
            return Causes.cause("Failed to scan " + sources + " for slices: " + e.getMessage()).result();
        }
    }

    /// The `io` package for the given slice packages: under their lowest common ancestor, else under the base package.
    static String ioPackage(String basePackage, List<String> slicePackages) {
        return Option.option(commonAncestor(slicePackages))
                     .filter(Verify.Is::notBlank)
                     .or(basePackage) + ".io";
    }

    private static String commonAncestor(List<String> packages) {
        var prefix = packages.isEmpty()
                     ? new String[0]
                     : segments(packages.getFirst());

        for (var packageName : packages) {
            prefix = commonPrefix(prefix, segments(packageName));
        }

        return String.join(".", prefix);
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
        return Files.isRegularFile(path) && path.getFileName().toString().endsWith(".java");
    }

    private static String[] segments(String packageName) {
        return packageName.split("\\.");
    }

    private static String[] commonPrefix(String[] first, String[] second) {
        var length = 0;

        while (length < first.length && length < second.length && first[length].equals(second[length])) {
            length++;
        }

        return Arrays.copyOf(first, length);
    }

    final class Sealed implements SlicePackages {
        private Sealed() {}
    }
}
