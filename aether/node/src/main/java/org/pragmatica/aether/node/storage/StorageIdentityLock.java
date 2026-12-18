// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.storage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.MountClaim;

import static org.pragmatica.aether.node.storage.StorageIdentityError.DataWithoutIdentity.dataWithoutIdentity;
import static org.pragmatica.aether.node.storage.StorageIdentityError.Malformed.malformed;


/// The one stable id of a storage volume (I-2): every stream replica, owner and in-sync set is keyed by it, so a re-minted
/// or shared id is silent and irreversible. [#acquire] is the only place an id is read or minted.
///
/// **What earns the guarantee.** The volume is held through a [MountClaim], an exclusive operating-system lock the kernel
/// releases when the holding process ends, however it ends. A new holder therefore proves the old process is gone (honest
/// nodes); no pid or age is consulted. With the claim held, `<volume>/storage-id` is read, or, on a volume that holds
/// nothing, minted once as a random UUID and made durable ([FileOps#writeBytesDurable]) before the lock is returned.
///
/// **Refusals, each leaving the volume as found.**
/// - Another holder has the volume: `MountClaim.Held`.
/// - The id file is not exactly one canonical UUID (not a UUID, empty, trailing garbage, a torn mint): [Malformed]. The
///   file is never re-minted or overwritten; an operator repairs it.
/// - The id file is a symbolic link, dangling or not: [Malformed]. File-type decisions here are about the entry itself, never
///   a link target; a link named `lost+found` is data, not the filesystem's own directory.
/// - There is no id file but the volume holds an entry other than the two claim files and a root-level `lost+found`
///   directory (a fresh ext4 mount root is empty): [DataWithoutIdentity]. A fresh id
///   would give existing data a second identity.
///
/// **The mint writes in place.** `writeBytesDurable` is durable, not atomic: a crash between open and force can leave a
/// truncated `storage-id`. That is a refusal on the next acquire ([Malformed]), refused forever and visible, never a
/// silently different id. Writing a sibling and publishing it would avoid the tear but leave a stray entry that this
/// volume's own data predicate would then count as data.
///
/// **Claim file kept distinct.** [MountClaim] names its file `.mount-claim` in the directory it claims, and a same-holder
/// takeover closes the earlier claim on the same file. A tier that claims the volume directory under the same holder
/// would therefore drop this lock's claim. The lock claims the subdirectory [#CLAIM_DIR] instead, so the two never share a file.
///
/// **What it does not establish.** Advisory and per-host-kernel, exactly as [MountClaim]. The same holder acquiring a volume
/// it already holds takes over (the earlier lock is closed), as a node restarted inside one JVM does. Choosing which
/// directory is the volume is the caller's job.
public final class StorageIdentityLock {
    /// Name of the id file inside the volume.
    public static final String ID_FILE = "storage-id";
    /// Subdirectory of the volume whose `.mount-claim` file is this lock's claim.
    public static final String CLAIM_DIR = ".storage-identity";
    /// Entries a volume may hold and still count as empty: the claim file of a tier mounted on the volume itself, and this
    /// lock's claim directory.
    private static final Set<String> NOT_DATA = Set.of(MountClaim.CLAIM_FILE, CLAIM_DIR);
    /// The directory a filesystem such as ext4 creates at its root when it is made. A volume mounted exactly at the data
    /// directory holds nothing else when fresh (ruling of mgr-str1), so a directory of this name does not make it data.
    private static final String FILESYSTEM_RECOVERY_DIR = "lost+found";

    private final StorageId storageId;
    private final MountClaim claim;

    private StorageIdentityLock(StorageId storageId, MountClaim claim) {
        this.storageId = storageId;
        this.claim = claim;
    }

    /// Takes `volume` for `holder` and returns its id, minting one on an empty volume. Creates the directory when it is missing.
    public static Result<StorageIdentityLock> acquire(Path volume, String holder) {
        return MountClaim.claim(volume.resolve(CLAIM_DIR),
                                holder)
                         .flatMap(claim -> identify(volume, claim));
    }

    /// The volume's id.
    public StorageId storageId() {
        return storageId;
    }

    /// Gives the volume up. A lock already superseded by the same holder acquiring again is left alone.
    public Unit release() {
        return claim.release();
    }

    // BER: the claim taken above is released again when the identity is refused, so a refused acquire holds nothing.
    private static Result<StorageIdentityLock> identify(Path volume, MountClaim claim) {
        return identityOf(volume).map(id -> new StorageIdentityLock(id, claim))
                         .onFailure(_ -> claim.release());
    }

    private static Result<StorageId> identityOf(Path volume) {
        var file = volume.resolve(ID_FILE);

        return Files.exists(file, LinkOption.NOFOLLOW_LINKS)
               ? read(file)
               : mint(volume, file);
    }

    // Link-following is refused on the entry itself: a link, dangling or not, is neither read through nor minted through.
    private static Result<StorageId> read(Path file) {
        return Files.isSymbolicLink(file)
               ? malformed(file, Causes.cause("it is a symbolic link")).<StorageId> result()
               : FileOps.readBytes(file).flatMap(bytes -> parse(file, bytes));
    }

    private static Result<StorageId> parse(Path file, byte[] bytes) {
        return StorageId.storageId(new String(bytes, StandardCharsets.UTF_8)).mapError(reason -> malformed(file, reason));
    }

    private static Result<StorageId> mint(Path volume, Path file) {
        return FileOps.list(volume)
                      .flatMap(entries -> refuseData(volume, entries))
                      .flatMap(_ -> writeFresh(file));
    }

    private static Result<Unit> refuseData(Path volume, List<Path> entries) {
        return firstData(entries).fold(Result::unitResult, entry -> dataWithoutIdentity(volume, entry).<Unit> result());
    }

    private static Option<String> firstData(List<Path> entries) {
        return Option.from(entries.stream()
                                  .filter(StorageIdentityLock::isData)
                                  .map(StorageIdentityLock::nameOf)
                                  .sorted()
                                  .findFirst());
    }

    private static String nameOf(Path entry) {
        return entry.getFileName()
                    .toString();
    }

    private static boolean isData(Path entry) {
        return ! NOT_DATA.contains(nameOf(entry)) && !isFilesystemRecoveryDirectory(entry);
    }

    private static boolean isFilesystemRecoveryDirectory(Path entry) {
        return FILESYSTEM_RECOVERY_DIR.equals(nameOf(entry)) && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS);
    }

    private static Result<StorageId> writeFresh(Path file) {
        return StorageId.storageId(UUID.randomUUID().toString()).flatMap(id -> persist(file, id));
    }

    private static Result<StorageId> persist(Path file, StorageId id) {
        return FileOps.writeBytesDurable(file,
                                         id.value().getBytes(StandardCharsets.UTF_8))
                      .map(_ -> id);
    }
}
