package org.pragmatica.jbct.upgrade;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;

import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.jbct.shared.HttpClients;
import org.pragmatica.jbct.shared.UrlValidation;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Downloads and installs JBCT JAR files.
public final class JarInstaller {
    private static final Logger log = LoggerFactory.getLogger(JarInstaller.class);
    private static final String DEFAULT_INSTALL_DIR = ".jbct";
    private static final String LIB_DIR = "lib";
    private static final String JAR_NAME = "jbct.jar";
    private static final String SUMS_FILE = "SHA256SUMS";
    private static final Duration SUMS_TIMEOUT = Duration.ofMinutes(1);
    private static final Duration JAR_TIMEOUT = Duration.ofMinutes(5);

    private final HttpOperations http;

    private JarInstaller(HttpOperations http) {
        this.http = http;
    }

    /// Create installer with default settings.
    public static JarInstaller jarInstaller() {
        return new JarInstaller(HttpClients.httpOperations());
    }

    /// Create a JAR installer over the given HTTP operations (for testing).
    static JarInstaller jarInstaller(HttpOperations http) {
        return new JarInstaller(http);
    }

    /// Get the default installation path (~/.jbct/lib/jbct.jar).
    public static Path defaultInstallPath() {
        return Option.option(System.getProperty("user.home"))
                     .map(userHome -> Path.of(userHome, DEFAULT_INSTALL_DIR, LIB_DIR, JAR_NAME))
                     .or(() -> Path.of(System.getProperty("java.io.tmpdir"),
                                       DEFAULT_INSTALL_DIR,
                                       LIB_DIR,
                                       JAR_NAME));
    }

    /// Auto-detect the current JAR location.
    /// Returns the path to the running JAR, or default install path if detection fails.
    public static Path detectCurrentJar() {
        try {
            // Try to get the JAR from class path
            var classPath = System.getProperty("java.class.path");

            if (classPath != null && classPath.endsWith(".jar")) {
                var jarPath = Path.of(classPath).toAbsolutePath();

                if (Files.exists(jarPath)) {
                    return jarPath;
                }
            }
            // Try to get from protection domain
            var location = JarInstaller.class.getProtectionDomain().getCodeSource().getLocation();

            if (location != null) {
                var jarPath = Path.of(location.toURI()).toAbsolutePath();

                if (Files.isRegularFile(jarPath) && jarPath.toString().endsWith(".jar")) {
                    return jarPath;
                }
            }
        } catch (Exception e) {
            log.debug("Could not detect current JAR location: {}", e.getMessage());
        }

        return defaultInstallPath();
    }

    /// Download and install a JAR from URL.
    ///
    /// @param downloadUrl URL to download from
    /// @param targetPath  Path to install to
    /// @return Success with installed path, or failure with error
    public Result<Path> install(String downloadUrl, Path targetPath) {
        return download(downloadUrl).flatMap(tempFile -> installFromTemp(tempFile, targetPath));
    }

    /// Download JAR to a temporary file and check it against the release checksums.
    ///
    /// The `SHA256SUMS` published next to the JAR must list it with the hash of the downloaded bytes; otherwise
    /// the download is refused and no file is left behind. The check detects a damaged or substituted JAR, but
    /// the sums come from the same release, so it does not prove who published it.
    public Result<Path> download(String downloadUrl) {
        return UrlValidation.validateDownloadUrl(downloadUrl).flatMap(this::downloadVerified);
    }

    // The sums are read first: a release without them costs no JAR download.
    private Result<Path> downloadVerified(URI uri) {
        var jarName = fileName(uri.getPath());

        return fetchSums(uri.resolve(SUMS_FILE),
                         jarName).flatMap(sums -> expectedHash(sums, jarName))
                        .flatMap(expected -> downloadAndCompare(uri, jarName, expected));
    }

    private Result<String> fetchSums(URI sumsUri, String jarName) {
        return http.sendString(request(sumsUri, SUMS_TIMEOUT))
                   .await()
                   .flatMap(HttpResult::toResult)
                   .mapError(cause -> ChecksumError.SumsUnavailable.sumsUnavailable(jarName, cause));
    }

    private static Result<String> expectedHash(String sums, String jarName) {
        return Option.from(sums.lines()
                               .map(line -> line.strip()
                                                .split("\\s+"))
                               .filter(fields -> isEntryFor(fields, jarName))
                               .map(fields -> fields[0])
                               .findFirst()).toResult(ChecksumError.MissingEntry.missingEntry(jarName));
    }

    // A sums line is "<hash> <name>"; the name may carry a binary-mode '*' or the path it was built at.
    private static boolean isEntryFor(String[] fields, String jarName) {
        return fields.length >= 2 && fileName(fields[1].replaceFirst("^\\*", "")).equals(jarName);
    }

    private static String fileName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private Result<Path> downloadAndCompare(URI uri, String jarName, String expected) {
        return downloadFromUri(uri).flatMap(tempFile -> verified(tempFile, jarName, expected));
    }

    private Result<Path> verified(Path tempFile, String jarName, String expected) {
        return sha256(tempFile).flatMap(actual -> matching(tempFile, jarName, expected, actual))
                     .onFailure(_ -> cleanupTempFile(tempFile));
    }

    private static Result<Path> matching(Path tempFile, String jarName, String expected, String actual) {
        return actual.equalsIgnoreCase(expected)
               ? Result.success(tempFile)
               : ChecksumError.Mismatch.mismatch(jarName, expected, actual).result();
    }

    private static Result<String> sha256(Path file) {
        return Result.lift(Causes::fromThrowable,
                           () -> HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
    }

    private static HttpRequest request(URI uri, Duration timeout) {
        return HttpRequest.newBuilder()
                          .uri(uri)
                          .header("User-Agent", "jbct-cli")
                          .timeout(timeout)
                          .GET()
                          .build();
    }

    private Result<Path> downloadFromUri(URI uri) {
        try {
            var tempFile = Files.createTempFile("jbct-download-", ".jar");

            return http.send(request(uri, JAR_TIMEOUT),
                             HttpResponse.BodyHandlers.ofFile(tempFile))
                       .await()
                       .flatMap(response -> handleDownloadResponse(response, tempFile));
        } catch (Exception e) {
            return Causes.cause("Download failed: " + e.getMessage()).result();
        }
    }

    private Result<Path> handleDownloadResponse(HttpResult<Path> response, Path tempFile) {
        if (response.isSuccess()) {
            return Result.success(response.body());
        }

        cleanupTempFile(tempFile);

        return response.toResult();
    }

    private void cleanupTempFile(Path tempFile) {
        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException cleanupError) {
            log.debug("Failed to cleanup temp file {}: {}", tempFile, cleanupError.getMessage());
        }
    }

    /// Install from a temporary file to target path.
    /// Creates parent directories if needed.
    /// The target is replaced by one atomic rename or left as it was; a failed install deletes the temporary file.
    public Result<Path> installFromTemp(Path tempFile, Path targetPath) {
        try {
            // Create parent directories
            var parent = targetPath.getParent();

            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            // Backup existing file
            var backup = backupExisting(targetPath);

            try {
                // Try atomic move first
                Files.move(tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                // The temp directory may be on another file system, where a rename cannot reach the target. The copy
                // is completed next to the target first: a copy onto the target itself could leave it half written.
                var staged = targetPath.resolveSibling(targetPath.getFileName() + ".new");

                try {
                    Files.copy(tempFile, staged, StandardCopyOption.REPLACE_EXISTING);
                    Files.move(staged, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    Files.deleteIfExists(tempFile);
                } finally {
                    cleanupTempFile(staged);
                }
            }
            // Remove backup on success - best effort cleanup
            backup.onPresent(backupPath -> {
                try {
                    Files.deleteIfExists(backupPath);
                } catch (IOException cleanupError) {
                    log.debug("Failed to cleanup backup file {}: {}", backupPath, cleanupError.getMessage());
                }
            });

            return Result.success(targetPath);
        } catch (Exception e) {
            cleanupTempFile(tempFile);

            return Causes.cause("Installation failed: " + e.getMessage()).result();
        }
    }

    private Option<Path> backupExisting(Path targetPath) {
        if (!Files.exists(targetPath)) {
            return Option.none();
        }

        try {
            var backupPath = targetPath.resolveSibling(targetPath.getFileName() + ".bak");

            Files.copy(targetPath, backupPath, StandardCopyOption.REPLACE_EXISTING);

            return Option.option(backupPath);
        } catch (IOException e) {
            return Option.none();
        }
    }

    /// Why a downloaded JAR was refused.
    public sealed interface ChecksumError extends Cause {
        record SumsUnavailable(String jarName, Cause origin) implements ChecksumError, Cause.Wrapped {
            public static SumsUnavailable sumsUnavailable(String jarName, Cause origin) {
                return new SumsUnavailable(jarName, origin);
            }

            @Override
            public String message() {
                return jarName + " refused: could not download " + SUMS_FILE + " (" + origin.message() + ")";
            }
        }

        record MissingEntry(String jarName) implements ChecksumError {
            public static MissingEntry missingEntry(String jarName) {
                return new MissingEntry(jarName);
            }

            @Override
            public String message() {
                return jarName + " refused: " + SUMS_FILE + " has no entry for " + jarName;
            }
        }

        record Mismatch(String jarName, String expected, String actual) implements ChecksumError {
            public static Mismatch mismatch(String jarName, String expected, String actual) {
                return new Mismatch(jarName, expected, actual);
            }

            @Override
            public String message() {
                return jarName
                     + " refused: checksum mismatch for " + jarName
                     + " (expected " + expected
                     + ", got " + actual
                     + ")";
            }
        }
    }

    /// Create initial installation directory structure.
    ///
    /// @return Path to the installation directory
    public static Result<Path> createInstallDir() {
        try {
            var installDir = defaultInstallPath().getParent().getParent();
            // ~/.jbct
            var binDir = installDir.resolve("bin");
            var libDir = installDir.resolve("lib");

            Files.createDirectories(binDir);
            Files.createDirectories(libDir);

            return Result.success(installDir);
        } catch (Exception e) {
            return Causes.cause("Failed to create install directory: " + e.getMessage()).result();
        }
    }

    /// Copy shell wrapper scripts to installation directory.
    /// Scripts are loaded from classpath resources.
    public static Result<Path> installWrapperScripts(Path installDir) {
        var binDir = installDir.resolve("bin");

        return copyResource("/dist/bin/jbct",
                            binDir.resolve("jbct"),
                            true).flatMap(_ -> copyResource("/dist/bin/jbct.bat",
                                                            binDir.resolve("jbct.bat"),
                                                            false))
                           .map(_ -> installDir);
    }

    private static Result<Path> copyResource(String resourcePath, Path targetPath, boolean executable) {
        try (var in = JarInstaller.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                return Causes.cause("Resource not found: " + resourcePath).result();
            }

            Files.copy(in, targetPath, StandardCopyOption.REPLACE_EXISTING);
            if (executable) {
                targetPath.toFile().setExecutable(true);
            }

            return Result.success(targetPath);
        } catch (Exception e) {
            return Causes.cause("Failed to copy " + resourcePath + ": " + e.getMessage()).result();
        }
    }
}
