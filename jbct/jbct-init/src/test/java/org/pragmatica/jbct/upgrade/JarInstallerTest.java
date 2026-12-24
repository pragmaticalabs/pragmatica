package org.pragmatica.jbct.upgrade;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// #4344 — no release JAR is installed unless `SHA256SUMS` of the same release has a line for it and the hash matches.
class JarInstallerTest {
    private static final String RELEASE = "https://github.com/pragmaticalabs/pragmatica/releases/download/v1.0.0/";
    private static final String JAR_URL = RELEASE + "jbct.jar";
    private static final String JAR = "release jar bytes";
    private static final String INSTALLED = "installed before";
    private static final String NEW_JAR = "new jar bytes\n".repeat(4096);
    private static final String ARCHIVE = "other.zip";
    private static final String DOWNLOADED = "download.jar";
    private static final int CENTRAL_HEADER = 0x02014b50;
    private static final int COMPRESSED_SIZE_OFFSET = 20;

    @TempDir
    Path workDir;

    private final Map<String, String> served = new ConcurrentHashMap<>();
    private final List<Path> downloadedFiles = new ArrayList<>();
    private Path target;
    private String brokenUrl = "";

    @BeforeEach
    void installAnOlderJar() throws IOException {
        target = workDir.resolve("jbct.jar");
        Files.writeString(target, INSTALLED);
        served.put(JAR_URL, JAR);
    }

    @Test
    void install_matchingSums_installsJar() {
        serveSums(sha256(JAR) + "  jbct.jar\n");
        install().onFailure(cause -> assertThat(cause.message()).isNull());
        assertThat(target).hasContent(JAR);
    }

    /// Releases published before #2235 list build paths: only the last path segment of the listed name counts.
    @Test
    void install_sumsListingBuildPath_installsJar() {
        serveSums(sha256(JAR) + " *jbct/jbct-cli/target/jbct.jar\n");
        install().onFailure(cause -> assertThat(cause.message()).isNull());
        assertThat(target).hasContent(JAR);
    }

    @Test
    void install_missingSumsFile_isRefused() {
        assertRefused("could not download SHA256SUMS");
    }

    @Test
    void install_noLineForTheJar_isRefused() {
        serveSums(sha256(JAR) + "  old-jbct.jar\n" + sha256(JAR) + "  jbct.jar.asc\n");
        assertRefused("SHA256SUMS has no entry for jbct.jar");
    }

    @Test
    void install_wrongHash_isRefused() {
        serveSums(sha256("another build") + "  jbct.jar\n");
        assertRefused("checksum mismatch for jbct.jar");
    }

    @Test
    void install_jarRequestFails_leavesNoTempFile() {
        serveSums(sha256(JAR) + "  jbct.jar\n");
        brokenUrl = JAR_URL;
        assertRefused("connection reset");
        assertThat(downloadedFiles).isNotEmpty();
    }

    /// A temp directory on another file system cannot be renamed into place; a zip file system stands in for it.
    @Test
    void installFromTemp_fromAnotherFileSystem_installsJar() throws IOException {
        try (var other = otherFileSystem()) {
            var result = installFromTemp(other.getPath(DOWNLOADED));

            assertThat(result.isSuccess()).as(result.toString()).isTrue();
            assertThat(other.getPath(DOWNLOADED)).doesNotExist();
        }

        assertThat(target).hasContent(NEW_JAR);
        assertThat(workDir.resolve("jbct.jar.new")).doesNotExist();
    }

    @Test
    void installFromTemp_copyFailsHalfway_keepsInstalledJar() throws IOException {
        truncateEntry(otherArchive());
        try (var other = FileSystems.newFileSystem(workDir.resolve(ARCHIVE))) {
            assertThat(installFromTemp(other.getPath(DOWNLOADED)).isFailure()).isTrue();
            assertThat(target).hasContent(INSTALLED);
            assertThat(other.getPath(DOWNLOADED)).doesNotExist();
        }

        assertThat(workDir.resolve("jbct.jar.new")).doesNotExist();
    }

    private org.pragmatica.lang.Result<Path> installFromTemp(Path downloaded) {
        return JarInstaller.jarInstaller(new ReleaseStub()).installFromTemp(downloaded, target);
    }

    private FileSystem otherFileSystem() throws IOException {
        return FileSystems.newFileSystem(otherArchive());
    }

    private Path otherArchive() throws IOException {
        var archive = workDir.resolve(ARCHIVE);

        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry(DOWNLOADED));
            zip.write(NEW_JAR.getBytes(StandardCharsets.UTF_8));
        }

        return archive;
    }

    // Halves the compressed size in the central directory, so reading the entry fails after its first bytes.
    private static void truncateEntry(Path archive) throws IOException {
        var bytes = Files.readAllBytes(archive);
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        var header = IntStream.range(0, bytes.length - 4)
                              .filter(index -> buffer.getInt(index) == CENTRAL_HEADER)
                              .findFirst()
                              .orElseThrow();

        buffer.putInt(header + COMPRESSED_SIZE_OFFSET, buffer.getInt(header + COMPRESSED_SIZE_OFFSET) / 2);
        Files.write(archive, bytes);
    }

    private void assertRefused(String reason) {
        var result = install();

        assertThat(result.isFailure()).as("install must be refused").isTrue();
        result.onFailure(cause -> assertThat(cause.message()).contains(reason));
        assertThat(target).hasContent(INSTALLED);
        downloadedFiles.forEach(file -> assertThat(file).doesNotExist());
    }

    private org.pragmatica.lang.Result<Path> install() {
        return JarInstaller.jarInstaller(new ReleaseStub()).install(JAR_URL, target);
    }

    private void serveSums(String content) {
        served.put(RELEASE + "SHA256SUMS", content);
    }

    private static String sha256(String content) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));

            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /// Serves the files of one release through the caller's own body handler; anything not served is a 404.
    private final class ReleaseStub implements HttpOperations {
        @Override
        public <T> Promise<HttpResult<T>> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            var content = served.get(request.uri().toString());
            var status = content == null
                         ? 404
                         : 200;
            var body = deliver(handler,
                               status,
                               content == null
                               ? "Not Found"
                               : content);

            if (body instanceof Path file) {
                downloadedFiles.add(file);
            }

            if (request.uri().toString().equals(brokenUrl)) {
                return Causes.cause("connection reset").promise();
            }

            return Promise.success(new HttpResult<>(status, request.headers(), body));
        }

        private <T> T deliver(HttpResponse.BodyHandler<T> handler, int status, String content) {
            var subscriber = handler.apply(responseInfo(status));

            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long count) {}

                @Override
                public void cancel() {}
            });
            subscriber.onNext(List.of(ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8))));
            subscriber.onComplete();

            return subscriber.getBody()
                             .toCompletableFuture()
                             .join();
        }

        private HttpResponse.ResponseInfo responseInfo(int status) {
            return new HttpResponse.ResponseInfo() {
                @Override
                public int statusCode() {
                    return status;
                }

                @Override
                public HttpHeaders headers() {
                    return HttpHeaders.of(Map.of(), (_, _) -> true);
                }

                @Override
                public java.net.http.HttpClient.Version version() {
                    return java.net.http.HttpClient.Version.HTTP_1_1;
                }
            };
        }
    }
}
