package org.pragmatica.aether.example.urlshortener.shortener;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;

import org.pragmatica.aether.example.urlshortener.shortener.UrlPersistence.UrlRow;
import org.pragmatica.aether.slice.Publisher;
import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;


/// URL shortener slice, artifact version 1.0.1 reporting API version 2.0 -- the upgraded half of the
/// rolling-update pair.
///
/// Demonstrates: everything url-shortener (1.0.0) does, plus a `version` field on every response so
/// a rolling update can be observed request by request, and the shared `Topics.CLICK_EVENTS`
/// constant that types publisher and subscriber from a single declaration (#396).
///
/// Does NOT demonstrate: data migration between versions -- both versions read and write the same
/// `urls` table unchanged. No auth, no rate limiting, no short-code expiry.
@Slice
public interface UrlShortener {
    String BASE62_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    String VERSION = "2.0";

    record ShortenRequest(String url) {
        private static final Pattern URL_PATTERN = Pattern.compile("^https?://[^\\s/$.?#].[^\\s]*$");
        private static final Cause EMPTY_URL = UrlError.invalidUrl("URL cannot be empty");
        private static final Cause INVALID_URL_FORMAT = UrlError.invalidUrl("Invalid URL format");

        public static Result<ShortenRequest> shortenRequest(String url) {
            return Verify.ensure(url, Verify.Is::notNull, EMPTY_URL)
                         .filter(u -> EMPTY_URL, Verify.Is::notBlank)
                         .map(String::trim)
                         .filter(u -> INVALID_URL_FORMAT,
                                 URL_PATTERN.asMatchPredicate())
                         .map(ShortenRequest::new);
        }
    }

    record ResolveRequest(String shortCode) {
        private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Za-z0-9]{6,8}$");
        private static final Cause EMPTY_CODE = UrlError.invalidCode("Short code cannot be empty");
        private static final Cause INVALID_CODE_FORMAT = UrlError.invalidCode("Invalid short code format");

        public static Result<ResolveRequest> resolveRequest(String shortCode) {
            return Verify.ensure(shortCode, Verify.Is::notNull, EMPTY_CODE)
                         .filter(c -> EMPTY_CODE, Verify.Is::notBlank)
                         .map(String::trim)
                         .filter(c -> INVALID_CODE_FORMAT,
                                 CODE_PATTERN.asMatchPredicate())
                         .map(ResolveRequest::new);
        }
    }

    record ShortenResponse(String shortCode, String originalUrl, String version) {
        public static ShortenResponse shortenResponse(String shortCode, String originalUrl) {
            return new ShortenResponse(shortCode, originalUrl, VERSION);
        }
    }

    record ResolveResponse(String shortCode, String originalUrl, String version) {
        public static ResolveResponse resolveResponse(String shortCode, String originalUrl) {
            return new ResolveResponse(shortCode, originalUrl, VERSION);
        }
    }

    record ClickEvent(String shortCode) {}

    sealed interface UrlError extends Cause {
        record InvalidUrl(String reason) implements UrlError {
            @Override
            public String message() {
                return "Invalid URL: " + reason;
            }
        }

        record InvalidCode(String reason) implements UrlError {
            @Override
            public String message() {
                return "Invalid short code: " + reason;
            }
        }

        enum NotFound implements UrlError {
            INSTANCE;
            @Override
            public String message() {
                return "Short URL not found";
            }
        }

        record StorageError(String operation, Throwable cause) implements UrlError {
            @Override
            public String clientMessage() {
                return "Storage error";
            }

            @Override
            public String message() {
                return "Storage error during " + operation + ": " + cause.getMessage();
            }
        }

        static InvalidUrl invalidUrl(String reason) {
            return new InvalidUrl(reason);
        }

        static InvalidCode invalidCode(String reason) {
            return new InvalidCode(reason);
        }
    }

    Promise<ShortenResponse> shorten(ShortenRequest request);
    Promise<ResolveResponse> resolve(ResolveRequest request);

    /// The I/O-code step behind short codes: the SHA-256 digest is acquired with `lift`, which belongs in I/O code.
    @FunctionalInterface
    interface ShortCodes {
        Result<String> shortCode(String url);

        static ShortCodes shortCodes() {
            return url -> getSha256Digest().map(digest -> digest.digest(url.getBytes(StandardCharsets.UTF_8)))
                             .map(ShortCodes::formatHashBytes)
                             .map(ShortCodes::sevenBytesToBase62);
        }

        private static String sevenBytesToBase62(String hexHash) {
            return toBase62(hexHash, 7);
        }

        private static Result<MessageDigest> getSha256Digest() {
            return Result.lift(() -> MessageDigest.getInstance("SHA-256"));
        }

        private static String formatHashBytes(byte[] hashBytes) {
            var sb = new StringBuilder();

            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", hashBytes[i]));
            }

            return sb.toString();
        }

        private static String toBase62(String hexHash, int length) {
            var value = Long.parseUnsignedLong(hexHash.substring(0, 12), 16);
            var sb = new StringBuilder();

            while (value > 0 && sb.length() < length) {
                sb.insert(0, BASE62_CHARS.charAt((int)(value % 62)));
                value /= 62;
            }

            while (sb.length() < length) {
                sb.insert(0, '0');
            }

            return sb.toString();
        }
    }

    static UrlShortener urlShortener(UrlPersistence persistence,
                                     @ClickEventPublisher Publisher<ClickEvent> clickPublisher,
                                     ShortCodes shortCodes) {
        record urlShortener(UrlPersistence persistence,
                            Publisher<ClickEvent> clickPublisher,
                            ShortCodes shortCodes) implements UrlShortener {
            @Override
            public Promise<ShortenResponse> shorten(ShortenRequest request) {
                var url = request.url();

                return persistence.findByOriginalUrl(url)
                                  .flatMap(existing -> existing.map(row -> Promise.success(ShortenResponse.shortenResponse(row.shortCode(),
                                                                                                                           url)))
                                                               .or(() -> createNewShortUrl(url)));
            }

            @Override
            public Promise<ResolveResponse> resolve(ResolveRequest request) {
                var shortCode = request.shortCode();

                return persistence.findByShortCode(shortCode)
                                  .flatMap(maybeUrl -> maybeUrl.map(row -> publishClickAndRespond(shortCode,
                                                                                                  row.originalUrl()))
                                                               .or(UrlError.NotFound.INSTANCE::promise));
            }

            private Promise<ResolveResponse> publishClickAndRespond(String shortCode, String url) {
                return clickPublisher.publish(new ClickEvent(shortCode))
                                     .map(_ -> ResolveResponse.resolveResponse(shortCode, url));
            }

            private Promise<ShortenResponse> createNewShortUrl(String url) {
                return shortCodes.shortCode(url).async()
                                       .flatMap(shortCode -> insertNewUrl(url, shortCode));
            }

            private Promise<ShortenResponse> insertNewUrl(String url, String shortCode) {
                return persistence.insertUrl(shortCode, url)
                                  .map(_ -> ShortenResponse.shortenResponse(shortCode, url));
            }
        }

        return new urlShortener(persistence, clickPublisher, shortCodes);
    }

    static UrlShortener urlShortener(UrlPersistence persistence) {
        return urlShortener(persistence,
                            _ -> Promise.success(Unit.unit()),
                            ShortCodes.shortCodes());
    }
}
