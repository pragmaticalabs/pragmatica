package org.pragmatica.storage;

import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;


/// Routes a write class to the tiers that hand writes to an [AhseDiskGuard] (#4197, C-STR-Q10). [StorageTier#put] and
/// [StorageTier#putAnchor] are public API and carry no class, so the class travels on package-private methods of the tiers that need it: the local
/// disk tier, and the encrypting wrapper that may sit over it. Every other tier takes the plain put or anchor put --
/// its writes do not land on the guarded volume.
final class TierWrites {
    private TierWrites() {}

    static Promise<Unit> put(StorageTier tier, BlockId id, byte[] content, AhseDiskGuard.WriteClass writeClass) {
        return switch (tier) {
            case LocalDiskTier disk -> disk.put(id, content, writeClass);
            case EncryptingStorageTier encrypting -> encrypting.put(id, content, writeClass);
            default -> tier.put(id, content);
        };
    }

    static Promise<Unit> putAnchor(StorageTier tier,
                                   AnchorName name,
                                   long version,
                                   byte[] value,
                                   AhseDiskGuard.WriteClass writeClass) {
        return switch (tier) {
            case LocalDiskTier disk -> disk.putAnchor(name, version, value, writeClass);
            case EncryptingStorageTier encrypting -> encrypting.putAnchor(name, version, value, writeClass);
            default -> tier.putAnchor(name, version, value);
        };
    }
}
