package org.pragmatica.storage;

import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;


/// Routes a write class to the tiers that hand writes to an [AhseDiskGuard] (#4197, C-STR-Q10). [StorageTier#put] is
/// public API and carries no class, so the class travels on package-private methods of the tiers that need it: the local
/// disk tier, and the encrypting wrapper that may sit over it. Every other tier takes the plain put -- its writes do not
/// land on the guarded volume.
final class TierWrites {
    private TierWrites() {}

    static Promise<Unit> put(StorageTier tier, BlockId id, byte[] content, AhseDiskGuard.WriteClass writeClass) {
        return switch (tier) {
            case LocalDiskTier disk -> disk.put(id, content, writeClass);
            case EncryptingStorageTier encrypting -> encrypting.put(id, content, writeClass);
            default -> tier.put(id, content);
        };
    }
}
