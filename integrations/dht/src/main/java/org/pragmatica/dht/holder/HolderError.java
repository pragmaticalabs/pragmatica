// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.dht.api.RingVersion;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.dht.holder.StorageMutation.IncarnationClose;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.BlockId;


/// Why a [GlobalHolder] refused a step. Each refusal leaves the holder's state and its block store unchanged; the model
/// action it stands for is not enabled (DhtDataPlane.tla), except [PutStaleGcEpoch], which is the model's reply.
public sealed interface HolderError extends Cause {
    enum General implements HolderError {
        HOLDER_DOWN("Holder is down"),
        HOLDER_UP("Holder is already up"),
        JOURNAL_WITHOUT_VIEW("Holder journal does not begin with a VIEW record, so there is no state to replay");
        private final String message;
        General(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// D-I4: a put addressed to another ring version, or to a holder outside its own write view (DP:373-374).
    record WrongEpoch(RingView localView, String message) implements HolderError {
        public static final Fn1<WrongEpoch, RingView> FACTORY = Causes.forOneValue("Put does not match the holder's view %s",
                                                                                   WrongEpoch::new);

        public static WrongEpoch wrongEpoch(RingView localView) {
            return FACTORY.apply(localView);
        }
    }

    /// D-I8: the payload does not hash to the block id (DP:375).
    record ContentHashMismatch(BlockId blockId, String message) implements HolderError {
        public static final Fn1<ContentHashMismatch, BlockId> FACTORY = Causes.forOneValue("Payload does not hash to block %s",
                                                                                           ContentHashMismatch::new);

        public static ContentHashMismatch contentHashMismatch(BlockId blockId) {
            return FACTORY.apply(blockId);
        }
    }

    /// D-I2b: the put's effective stamp is at or below the collected stamp or the block's tombstone (DP:376-385).
    record PutStaleGcEpoch(BlockId blockId, GcStamp reqGcStamp, RingView localView, String message) implements HolderError {
        public static final Fn3<PutStaleGcEpoch, BlockId, GcStamp, RingView> FACTORY = Causes.forThreeValues("Put of block %s at %s is stale under view %s",
                                                                                                             PutStaleGcEpoch::new);

        public static PutStaleGcEpoch putStaleGcEpoch(BlockId blockId, GcStamp reqGcStamp, RingView localView) {
            return FACTORY.apply(blockId, reqGcStamp, localView);
        }
    }

    /// The holder is not in its own write view, so it neither digests, repairs nor collects (DP:428, :443, :475).
    record NotInWriteView(NodeId self, RingView localView, String message) implements HolderError {
        public static final Fn2<NotInWriteView, NodeId, RingView> FACTORY = Causes.forTwoValues("Holder %s is not in its write view %s",
                                                                                                NotInWriteView::new);

        public static NotInWriteView notInWriteView(NodeId self, RingView localView) {
            return FACTORY.apply(self, localView);
        }
    }

    /// The delete is not the next one of the gap-free order (DP:409-410).
    record DeleteOutOfOrder(DelSeq applied, DelSeq offered, String message) implements HolderError {
        public static final Fn2<DeleteOutOfOrder, DelSeq, DelSeq> FACTORY = Causes.forTwoValues("Delete is not next after the applied prefix %s: offered %s",
                                                                                                DeleteOutOfOrder::new);

        public static DeleteOutOfOrder deleteOutOfOrder(DelSeq applied, DelSeq offered) {
            return FACTORY.apply(applied, offered);
        }
    }

    /// The close is not for the applied incarnation, or not every retained delete of it is applied yet (DP:358-359).
    record IncarnationNotClosable(DelSeq applied, IncarnationClose close, String message) implements HolderError {
        public static final Fn2<IncarnationNotClosable, DelSeq, IncarnationClose> FACTORY = Causes.forTwoValues("Applied prefix %s cannot cross %s",
                                                                                                                IncarnationNotClosable::new);

        public static IncarnationNotClosable incarnationNotClosable(DelSeq applied, IncarnationClose close) {
            return FACTORY.apply(applied, close);
        }
    }

    /// The digest is from this holder, from outside its write view, or of another ring version (DP:446-448).
    record DigestRefused(NodeId from, RingVersion offered, RingView localView, String message) implements HolderError {
        public static final Fn3<DigestRefused, NodeId, RingVersion, RingView> FACTORY = Causes.forThreeValues("Digest from %s at %s does not match the holder's view %s",
                                                                                                              DigestRefused::new);

        public static DigestRefused digestRefused(NodeId from, RingVersion offered, RingView localView) {
            return FACTORY.apply(from, offered, localView);
        }
    }

    /// Applying the digest would change neither the sender's recorded prefix nor any live block (DP:463).
    record RepairChangedNothing(NodeId from, String message) implements HolderError {
        public static final Fn1<RepairChangedNothing, NodeId> FACTORY = Causes.forOneValue("Digest from %s changes nothing",
                                                                                           RepairChangedNothing::new);

        public static RepairChangedNothing repairChangedNothing(NodeId from) {
            return FACTORY.apply(from);
        }
    }

    /// The collection to `target` is not enabled (DP:476-481): `target` is not a delete of the applied incarnation above
    /// the floor and applied here, a write-view member has not reported it, or a delete up to it is not of an earlier
    /// sweep than the current one.
    record CollectNotEnabled(DelSeq target, DelSeq gcFloor, DelSeq applied, String message) implements HolderError {
        public static final Fn3<CollectNotEnabled, DelSeq, DelSeq, DelSeq> FACTORY = Causes.forThreeValues("Collection to %s is not enabled (floor %s, applied %s)",
                                                                                                           CollectNotEnabled::new);

        public static CollectNotEnabled collectNotEnabled(DelSeq target, DelSeq gcFloor, DelSeq applied) {
            return FACTORY.apply(target, gcFloor, applied);
        }
    }

    /// The view is of another ring than the one this holder holds.
    record WrongRing(RingId holderRing, RingId offered, String message) implements HolderError {
        public static final Fn2<WrongRing, RingId, RingId> FACTORY = Causes.forTwoValues("Holder of ring %s was offered a view of ring %s",
                                                                                         WrongRing::new);

        public static WrongRing wrongRing(RingId holderRing, RingId offered) {
            return FACTORY.apply(holderRing, offered);
        }
    }

    /// The block store holds no block with this id.
    record BlockMissing(BlockId blockId, String message) implements HolderError {
        public static final Fn1<BlockMissing, BlockId> FACTORY = Causes.forOneValue("Block %s is not stored",
                                                                                    BlockMissing::new);

        public static BlockMissing blockMissing(BlockId blockId) {
            return FACTORY.apply(blockId);
        }
    }

    /// A block store call that may or may not have taken effect: its failure is not on the tier contract's list of
    /// all-or-nothing failures (C-D9B-UNLINK.am2): a timeout, an interrupt, a cancellation, an executor rejection or any
    /// unlisted exception. The holder goes DOWN and leaves it only through a replay from the disk (C-D9-PORT-1).
    /// `subject` is the block, or the journal record, the call was about.
    record OutcomeUnknown(String operation, String subject, String reason, String message) implements HolderError {
        public static final Fn3<OutcomeUnknown, String, String, String> FACTORY = Causes.forThreeValues("Store %s of %s has an unknown outcome: %s",
                                                                                                        OutcomeUnknown::new);

        public static OutcomeUnknown outcomeUnknown(String operation, String subject, String reason) {
            return FACTORY.apply(operation, subject, reason);
        }
    }

    /// A holder journal with an invalid frame that is not a crash's torn tail (an invalid frame ending at the end of the
    /// file within the largest frame, C-D9B-MECH): opening it is refused and the file is left as it is, with every record
    /// after the damage.
    record JournalDamaged(String journal, long validEnd, long size, String message) implements HolderError {
        public static final Fn3<JournalDamaged, String, Long, Long> FACTORY = Causes.forThreeValues("Stamp journal %s is damaged: its records are valid up to byte %s, but the file has %s bytes",
                                                                                                    JournalDamaged::new);

        public static JournalDamaged journalDamaged(String journal, long validEnd, long size) {
            return FACTORY.apply(journal, validEnd, size);
        }
    }

    /// A holder journal written in the frame layout that had no header checksum (#4200). It is not damaged and it is not
    /// read: opening it is refused and the file is left as it is.
    record JournalOlderFormat(String journal, String message) implements HolderError {
        public static final Fn1<JournalOlderFormat, String> FACTORY = Causes.forOneValue("Stamp journal %s is in an older frame format that this version does not read",
                                                                                         JournalOlderFormat::new);

        public static JournalOlderFormat journalOlderFormat(String journal) {
            return FACTORY.apply(journal);
        }
    }

    /// A partition whose checkpoint cannot be trusted (C-D9B-2 G2, G9; dht.md section 5): the newest anchor does not
    /// decode, the anchor's generation file is missing, the generation's snapshot is shorter than the anchor says, a
    /// snapshot-only record sits after the snapshot, or no anchor exists while only later generations do. Opening is
    /// refused and every file is left as it is; no older anchor version is read in its place.
    record CheckpointDamaged(String subject, String reason, String message) implements HolderError {
        public static final Fn2<CheckpointDamaged, String, String> FACTORY = Causes.forTwoValues("Checkpoint of %s is damaged: %s",
                                                                                                 CheckpointDamaged::new);

        public static CheckpointDamaged checkpointDamaged(String subject, String reason) {
            return FACTORY.apply(subject, reason);
        }
    }

    /// A block store call that failed on an all-or-nothing operation: it committed nothing, and the holder stays up.
    record StoreFailed(String operation, String subject, String reason, String message) implements HolderError {
        public static final Fn3<StoreFailed, String, String, String> FACTORY = Causes.forThreeValues("Store %s of %s failed and changed nothing: %s",
                                                                                                     StoreFailed::new);

        public static StoreFailed storeFailed(String operation, String subject, String reason) {
            return FACTORY.apply(operation, subject, reason);
        }
    }

    /// Replay found a journal entry whose block file is missing (C-D9-LAYOUT-1): the partition is damaged and the holder
    /// stays down. Never dropped silently: a journal-first drop (#4188) never leaves an entry without its file.
    record BlockFileMissing(BlockId blockId, String message) implements HolderError {
        public static final Fn1<BlockFileMissing, BlockId> FACTORY = Causes.forOneValue("Journal lists block %s, but its file is missing",
                                                                                        BlockFileMissing::new);

        public static BlockFileMissing blockFileMissing(BlockId blockId) {
            return FACTORY.apply(blockId);
        }
    }

    /// C-D9B-UNLINK.am1: a restart found tier calls of the old store still in flight after the restart bound, so it did not
    /// replay (a late unlink could remove a re-put's file after the replay). Retryable: the holder stays awaiting replay
    /// and a later restart replays once the calls settled.
    record StoreNotQuiesced(Integer inFlight, String message) implements HolderError, Cause.Transient {
        public static final Fn1<StoreNotQuiesced, Integer> FACTORY = Causes.forOneValue("Store still has %s tier call(s) in flight after the restart bound; restart again later",
                                                                                        StoreNotQuiesced::new);

        public static StoreNotQuiesced storeNotQuiesced(int inFlight) {
            return FACTORY.apply(inFlight);
        }
    }

    /// A block store call issued from the tier's own executor: refused, because awaiting the tier there can deadlock.
    record StoreCalledOnTierExecutor(String operation, String message) implements HolderError {
        public static final Fn1<StoreCalledOnTierExecutor, String> FACTORY = Causes.forOneValue("Store %s was called on the tier's executor and is refused",
                                                                                                StoreCalledOnTierExecutor::new);

        public static StoreCalledOnTierExecutor storeCalledOnTierExecutor(String operation) {
            return FACTORY.apply(operation);
        }
    }

    /// The tier list of a `dht-global` store is not the allowed one: only [org.pragmatica.storage.MemoryTier],
    /// [org.pragmatica.storage.LocalDiskTier] and [org.pragmatica.storage.RemoteTier], with exactly one disk tier.
    record TierListRefused(String reason, String message) implements HolderError {
        public static final Fn1<TierListRefused, String> FACTORY = Causes.forOneValue("Tier list refused: %s",
                                                                                      TierListRefused::new);

        public static TierListRefused tierListRefused(String reason) {
            return FACTORY.apply(reason);
        }
    }
}
