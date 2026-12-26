package org.pragmatica.cluster.node.forward;

import java.util.List;

import org.pragmatica.cluster.node.ForwardingError;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.serialization.Codec;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


/// Response from a core node after applying forwarded commands via consensus.
/// `@Codec` is load-bearing (#634 boot guard catch) — see [ForwardApplyRequest].
///
/// `verdict` says what the core reports about this attempt (C-RHA2-L2 am1), and `error` is the core's wording of a failure, for people only.
/// `outcome` (#4333) is present only when the core reports the submission as already committed, and then it alone decides the cause the
/// caller gets. `batchId` names that batch, for the message only.
@Codec
public record ForwardApplyResponse<R>(NodeId sender,
                                      long correlationId,
                                      List<R> results,
                                      ForwardOutcome verdict,
                                      Option<String> error,
                                      Option<CommittedOutcome> outcome,
                                      Option<String> batchId) implements ProtocolMessage {
    private static final String UNNAMED_BATCH = "(not named)";
    private static final String NO_REASON = "(no reason given)";

    /// The core applied the commands for this request; `results` are theirs.
    public static <R> ForwardApplyResponse<R> forwardApplyResponse(NodeId sender, long correlationId, List<R> results) {
        return new ForwardApplyResponse<>(sender, correlationId, results, ForwardOutcome.APPLIED, none(), none(), none());
    }

    /// The core answered with `cause`.
    public static <R> ForwardApplyResponse<R> forwardApplyResponse(NodeId sender, long correlationId, Cause cause) {
        return switch (cause) {
            case ConsensusError.AlreadyCommitted committed -> failedResponse(sender,
                                                                             correlationId,
                                                                             cause,
                                                                             some(committed.outcome()),
                                                                             some(committed.batchId()));
            case ConsensusError.CommittedOutcomeUnknown unknown -> failedResponse(sender,
                                                                                  correlationId,
                                                                                  cause,
                                                                                  some(CommittedOutcome.UNKNOWN),
                                                                                  some(unknown.batchId()));
            default -> failedResponse(sender, correlationId, cause, none(), none());
        };
    }

    private static <R> ForwardApplyResponse<R> failedResponse(NodeId sender,
                                                              long correlationId,
                                                              Cause cause,
                                                              Option<CommittedOutcome> outcome,
                                                              Option<String> batchId) {
        return new ForwardApplyResponse<>(sender,
                                          correlationId,
                                          List.of(),
                                          ForwardOutcome.forwardOutcome(cause),
                                          some(cause.message()),
                                          outcome,
                                          batchId);
    }

    /// What the waiting caller is told: the results only when the verdict is "applied" and no earlier commit is reported.
    public Result<List<R>> answer() {
        return outcome.map(this::committedCause)
                      .fold(this::verdictAnswer, Cause::result);
    }

    private Result<List<R>> verdictAnswer() {
        return switch (verdict) {
            case APPLIED -> success(results);
            case NOT_APPLIED -> ForwardingError.NotApplied.notApplied(sender, reason()).result();
            case UNKNOWN -> ForwardingError.OutcomeUnknown.outcomeUnknown(sender, reason()).result();
        };
    }

    private String reason() {
        return error.or(NO_REASON);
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
