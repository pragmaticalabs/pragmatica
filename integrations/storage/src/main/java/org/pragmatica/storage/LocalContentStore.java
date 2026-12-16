package org.pragmatica.storage;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.storage.ContentStoreError.General.CONTENT_NOT_FOUND;
import static org.pragmatica.storage.ContentStoreError.General.MANIFEST_PARSE_FAILED;


/// [ContentStore] over one [StorageInstance] on one node. The store keeps the bytes; which objects exist and what they
/// are named is its [Catalog]'s ([LocalCatalog] here: the instance's ref table).
///
/// Credits, which delete gives back exactly once: each chunk block and the manifest block hold the credit their `put`
/// took; the entry and the name binding hold the credit of the ref that names them. The chunks' and the manifest's
/// credits are released with the object, so two objects with identical content share blocks and each frees only its own.
final class LocalContentStore implements ContentStore {
    private static final Logger log = LoggerFactory.getLogger(LocalContentStore.class);
    private static final int MAX_PAGE = 1000;

    private final StorageInstance storage;
    private final ContentStoreConfig config;
    private final Namespace namespace;
    private final ChunkFraming framing;
    private final Catalog catalog;

    LocalContentStore(StorageInstance storage, ContentStoreConfig config, Namespace namespace) {
        this.storage = storage;
        this.config = config;
        this.namespace = namespace;
        this.framing = ChunkFraming.chunkFraming(config.compression());
        this.catalog = LocalCatalog.localCatalog(storage, namespace);
    }

    /// The owner stamped on every object: the namespace the store is bound to, the only identity a local store has. The
    /// principal behind an upload arrives with the ingress that calls this store.
    String owner() {
        return namespace.value();
    }

    String entryRef(ObjectId id) {
        return LocalCatalog.entryRef(namespace, id);
    }

    /// Records a written object's entry: the writer's last step.
    Promise<ObjectInfo> insert(ObjectId id, ObjectEntry entry) {
        return catalog.insert(id, entry);
    }

    // --- Write ---
    @Override
    public Promise<ObjectWriter> create(ObjectSpec spec) {
        return Promise.success(new LocalObjectWriter(this, storage, config, framing, spec, ObjectId.objectId()));
    }

    @Override
    public Promise<ObjectWriter> resume(WriteSessionId id) {
        return ContentStoreError.NotSupported.notSupported("resume").promise();
    }

    /// Linking another namespace's object at zero byte cost needs the shared blocks to stay alive after their first owner is
    /// deleted. A local instance counts references per block and has no mark to say so; crediting every chunk of the
    /// foreign object for the new entry would need a named ref per chunk. The clustered catalog's mark does it, so local
    /// mode refuses.
    @Override
    public Promise<ObjectInfo> link(ObjectRef foreign) {
        return ContentStoreError.NotSupported.notSupported("link").promise();
    }

    // --- Read ---
    @Override
    public Promise<ChunkStream> open(ObjectRef ref, ByteRange range) {
        return readBlock(ref.manifest()).flatMap(bytes -> ContentManifest.fromBytes(bytes).async(MANIFEST_PARSE_FAILED))
                        .flatMap(manifest -> LocalChunkStream.chunkStream(storage,
                                                                          framing,
                                                                          manifest,
                                                                          range,
                                                                          config.readAhead())
                                                             .async());
    }

    @Override
    public Promise<Option<ObjectInfo>> stat(ObjectId id) {
        return catalog.stat(id);
    }

    @Override
    public Promise<Option<ObjectInfo>> lookup(ObjectName name, Option<Long> minVersion) {
        return catalog.lookup(name, minVersion);
    }

    private Promise<byte[]> readBlock(BlockId blockId) {
        return storage.get(blockId)
                      .flatMap(block -> block.async(CONTENT_NOT_FOUND));
    }

    // --- Names and metadata ---
    @Override
    public Promise<ObjectInfo> bind(ObjectName name, ObjectId id, Precondition precondition) {
        return catalog.bind(name, id, precondition);
    }

    @Override
    public Promise<ObjectInfo> update(ObjectId id, MetaPatch patch) {
        return catalog.update(id, patch);
    }

    // --- Delete ---
    /// Releases, never deletes: the object is removed from the catalog (its entry and name give back their own credits),
    /// then the credits the object's chunks and manifest took at write time are released. Everything that can fail to be read
    /// is read before anything changes: the manifest here, the entry and the name bindings in [Catalog#remove]. A read that
    /// fails for any reason but corruption (see [ReadFailure]) fails the delete untouched, so the retry finds the object whole
    /// and releases every credit once. Corruption is what delete removes rather than consults: an entry that is corrupt is
    /// dropped and releases nothing (nothing else records which blocks it named), and a manifest that is corrupt releases its
    /// own credit only, the chunks it credited staying credited; both are logged. The catalog reports a removed object
    /// exactly once ([Catalog#remove]), so two deletes of one object release its blocks once.
    @Override
    public Promise<Unit> delete(ObjectId id) {
        return creditsOf(id).flatMap(credits -> removeAndRelease(id, credits));
    }

    /// The blocks whose credits the object holds, read before the object is touched: its manifest and chunks, or its manifest
    /// alone when the manifest is corrupt. None when there is nothing to read them from: no such object, or a corrupt entry
    /// (the catalog drops it, and nothing records what it named).
    private Promise<Option<List<BlockId>>> creditsOf(ObjectId id) {
        return ReadFailure.whenCorrupt(catalog.manifestOf(id),
                                       _ -> Promise.success(Option.<BlockId> none()))
                          .flatMap(manifest -> manifest.fold(() -> Promise.success(Option.<List<BlockId>> none()),
                                                             manifestId -> creditsOfManifest(id, manifestId)));
    }

    private Promise<Option<List<BlockId>>> creditsOfManifest(ObjectId id, BlockId manifestId) {
        return ReadFailure.whenCorrupt(readManifest(manifestId).flatMap(manifest -> chunkIds(manifest).async())
                                                   .map(chunks -> withManifest(manifestId, chunks)),
                                       cause -> unreadableManifest(id, manifestId, cause))
                          .map(Option::some);
    }

    private Promise<ContentManifest> readManifest(BlockId manifestId) {
        return readBlock(manifestId).flatMap(bytes -> ContentManifest.fromBytes(bytes).async(MANIFEST_PARSE_FAILED));
    }

    private Promise<List<BlockId>> unreadableManifest(ObjectId id, BlockId manifestId, Cause cause) {
        return Promise.success(List.of(manifestId)).withSuccess(_ -> log.warn("Namespace '{}': the manifest {} of object {} cannot be read ({}); deleting the object "
                                                                             + "releases the manifest's own credit only. The credits of its chunks (their ids are "
                                                                             + "known only to the manifest) stay held",
                                                                              namespace.value(),
                                                                              manifestId.hexString(),
                                                                              id.asString(),
                                                                              cause.message()));
    }

    /// The catalog's removal is the commit point; the credits are released only for the caller it reports the object to. Credits
    /// that could not be read beforehand (a corrupt entry that read whole the second time) fall back to the manifest's own.
    private Promise<Unit> removeAndRelease(ObjectId id, Option<List<BlockId>> credits) {
        return catalog.remove(id)
                      .flatMap(removed -> removed.fold(() -> Promise.success(unit()),
                                                       info -> releaseAll(credits.or(List.of(info.ref().manifest())))));
    }

    /// The credits of a manifest: its chunks and itself. A chunk id that is not a block id fails the manifest as corrupt
    /// ([ContentStoreError.ChunkIdUnparseable]), never skipped: a skipped id would stay credited without a word. The first
    /// such id is the cause, unchanged: [Result#allOf] would wrap it in a composite that [ReadFailure] does not recognise.
    static Result<List<BlockId>> chunkIds(ContentManifest manifest) {
        var parsed = manifest.chunkBlockIds().stream().map(LocalContentStore::chunkId).toList();

        return parsed.stream()
                     .filter(Result::isFailure)
                     .findFirst()
                     .map(failed -> failed.<List<BlockId>> map(_ -> List.of()))
                     .orElseGet(() -> Result.allOf(parsed));
    }

    private static Result<BlockId> chunkId(String text) {
        return BlockId.fromHex(text).mapError(_ -> ContentStoreError.ChunkIdUnparseable.chunkIdUnparseable(text));
    }

    private static List<BlockId> withManifest(BlockId manifestId, List<BlockId> chunks) {
        var ids = new ArrayList<>(chunks);

        ids.add(manifestId);

        return ids;
    }

    /// The releases are independent, so they are started together: no chain deeper than the object has blocks.
    private Promise<Unit> releaseAll(List<BlockId> ids) {
        return gather(ids.stream().map(storage::release).toList()).map(_ -> unit());
    }

    /// All of `promises`, in order, without chaining them: a namespace or an object of any size resolves in constant stack.
    static <T> Promise<List<T>> gather(List<Promise<T>> promises) {
        return gather(promises, Promise::onResult);
    }

    /// `subscribe` registers a handler on an input; the seam lets a test run the handlers in an order a real promise never
    /// produces on demand (a handler registered while its input is being resolved runs before the ones registered earlier).
    static <T> Promise<List<T>> gather(List<Promise<T>> promises,
                                       BiConsumer<Promise<T>, Consumer<Result<T>>> subscribe) {
        if (promises.isEmpty()) {
            return Promise.success(List.of());
        }

        var all = Promise.<List<T>> promise();
        var results = new java.util.concurrent.atomic.AtomicReferenceArray<T>(promises.size());
        var remaining = new java.util.concurrent.atomic.AtomicInteger(promises.size());
        var failed = new java.util.concurrent.atomic.AtomicBoolean();

        for (var i = 0; i < promises.size(); i++) {
            var index = i;
            // detached: `all` is what callers wait on and it resolves inside the last callback; nothing chains on one promise
            subscribe.accept(promises.get(index),
                             result -> {
                                 result.onSuccess(value -> results.set(index, value))
                                       .onFailure(cause -> {
                                     if (failed.compareAndSet(false, true)) {
                                         all.fail(cause);
                                     }
                                 });
                                 if (remaining.decrementAndGet() == 0 && !failed.get()) {
                                     var values = new ArrayList<T>(results.length());

                                     for (var j = 0; j < results.length(); j++) {
                                         values.add(results.get(j));
                                     }

                                     all.succeed(values);
                                 }
                             });
        }

        return all;
    }

    // --- List ---
    @Override
    public Promise<Page<ObjectInfo>> list(Option<String> namePrefix, Option<Cursor> after, int limit) {
        if (limit < 1 || limit > MAX_PAGE) {
            return ContentStoreError.InvalidRange.invalidRange("limit " + limit + " is not between 1 and " + MAX_PAGE).promise();
        }

        return catalog.list(namePrefix, after, limit);
    }
}
