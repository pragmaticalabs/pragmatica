package org.pragmatica.cluster.node.forward;

import java.util.List;

import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.serialization.Codec;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


/// Response from a core node after applying forwarded commands via consensus.
/// `@Codec` is load-bearing (#634 boot guard catch) — see [ForwardApplyRequest].
///
/// `outcome` is the typed part of a failure (#4333): present only when the core reports the submission as already
/// committed, and then it alone decides the cause the caller gets. `batchId` names that batch, for the message only. Every
/// other failure travels as its text in `error` and arrives untyped, so it never confirms a write.
@Codec
public record ForwardApplyResponse<R>(NodeId sender,
                                      long correlationId,
                                      List<R> results,
                                      Option<String> error,
                                      Option<CommittedOutcome> outcome,
                                      Option<String> batchId) implements ProtocolMessage {
    private static final String UNNAMED_BATCH = "(not named)";

    /// The core applied the commands for this request; `results` are theirs.
    public static <R> ForwardApplyResponse<R> forwardApplyResponse(NodeId sender, long correlationId, List<R> results) {
        return new ForwardApplyResponse<>(sender, correlationId, results, none(), none(), none());
    }

    /// The core answered with `cause`.
    public static <R> ForwardApplyResponse<R> forwardApplyResponse(NodeId sender, long correlationId, Cause cause) {
        return switch (cause) {
            case ConsensusError.AlreadyCommitted committed -> committedResponse(sender,
                                                                                correlationId,
                                                                                cause,
                                                                                committed.outcome(),
                                                                                committed.batchId());
            case ConsensusError.CommittedOutcomeUnknown unknown -> committedResponse(sender,
                                                                                     correlationId,
                                                                                     cause,
                                                                                     CommittedOutcome.UNKNOWN,
                                                                                     unknown.batchId());
            default -> new ForwardApplyResponse<>(sender,
                                                  correlationId,
                                                  List.of(),
                                                  some(cause.message()),
                                                  none(),
                                                  none());
        };
    }

    private static <R> ForwardApplyResponse<R> committedResponse(NodeId sender,
                                                                 long correlationId,
                                                                 Cause cause,
                                                                 CommittedOutcome outcome,
                                                                 String batchId) {
        return new ForwardApplyResponse<>(sender,
                                          correlationId,
                                          List.of(),
                                          some(cause.message()),
                                          some(outcome),
                                          some(batchId));
    }

    /// What the waiting caller is told: the results only when the response carries neither an outcome nor an error.
    public Result<List<R>> answer() {
        return failure().fold(() -> success(results), Cause::result);
    }

    private Option<Cause> failure() {
        return outcome.map(this::committedCause)
                      .orElse(() -> error.map(Causes::cause));
    }

    private Cause committedCause(CommittedOutcome committed) {
        var batch = batchId.or(UNNAMED_BATCH);

        return switch (committed) {
            case APPLIED -> new ConsensusError.AlreadyCommitted(sender, batch, committed);
            case UNKNOWN -> new ConsensusError.CommittedOutcomeUnknown(sender, batch);
        };
    }

    @Override
    public StreamType streamType() {
        return StreamType.CONSENSUS;
    }
}
