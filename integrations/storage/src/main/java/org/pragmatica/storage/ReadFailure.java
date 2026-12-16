package org.pragmatica.storage;

import java.util.function.Function;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;


/// What a failed read of a record says about the record. Corrupt: the record is definitively damaged (its bytes do not parse,
/// do not hash to its id, it names a chunk that is no block id, or its block is missing), so no retry will read it. Anything else (a tier that failed, was not
/// admitted, has gone, or any cause this classification does not name) says nothing about the record: it may be whole, so
/// nothing that depends on its content may be removed or released on its account. A cause is corrupt only when named here;
/// a new kind of failure is therefore not corrupt until someone decides it is.
sealed interface ReadFailure {
    record unused() implements ReadFailure {}

    static boolean isCorrupt(Cause cause) {
        return switch (cause) {
            case ContentStoreError.General general -> isCorrupt(general);
            case StorageError.BlockNotFound _, StorageError.IntegrityError _, ContentStoreError.ChunkIdUnparseable _ -> true;
            default -> false;
        };
    }

    private static boolean isCorrupt(ContentStoreError.General general) {
        return switch (general) {
            case ENTRY_PARSE_FAILED, MANIFEST_PARSE_FAILED, CATALOG_PAGE_PARSE_FAILED, CATALOG_ROOT_PARSE_FAILED, CONTENT_NOT_FOUND, CHUNK_MISSING -> true;
            case WRITER_CLOSED -> false;
        };
    }

    /// `read`, except that a corrupt failure is answered by `whenCorrupt`; any other failure stays the failure of the result.
    ///
    /// The corrupt failure is absorbed forward (FER): the caller removes the record it cannot read and carries on, which earns
    /// "a catalogued object can always be removed", paid for by the credits the record alone could name staying held. Each
    /// caller logs what stays held; the delete tests of the corrupt and not-corrupt causes pin where the line falls.
    static <T> Promise<T> whenCorrupt(Promise<T> read, Function<Cause, Promise<T>> whenCorrupt) {
        return read.fold(result -> result.fold(cause -> isCorrupt(cause)
                                                        ? whenCorrupt.apply(cause)
                                                        : cause.<T> promise(),
                                               Promise::success));
    }
}
