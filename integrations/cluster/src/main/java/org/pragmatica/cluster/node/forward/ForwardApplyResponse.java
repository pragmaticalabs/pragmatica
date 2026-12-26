package org.pragmatica.cluster.node.forward;

import java.util.List;

import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.consensus.rabia.SubmissionOutcome;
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
/// `outcome` is the typed part of a failure (#4333, #4334): present only when the core reports the submission as already
/// committed or as refused by the state machine, and then it alone decides the cause the caller gets. `batchId` names the
/// batch of a committed one, for the message only. Every
/// other failure travels as its text in `error` and arrives untyped, so it never confirms a write.
@Codec
public record ForwardApplyResponse<R>(NodeId sender,
                                      long correlationId,
                                      List<R> results,
                                      Option<String> error,
                                      Option<SubmissionOutcome> outcome,
                                      Option<String> batchId) implements ProtocolMessage {
    private static final String UNNAMED_BATCH = "(not named)";

    /// The core applied the commands for this request; `results` are theirs.
    public static <R> ForwardApplyResponse<R> forwardApplyResponse(NodeId sender, long correlationId, List<R> results) {
        return new ForwardApplyResponse<>(sender, correlationId, results, none(), none(), none());
    }

    /// The core answered with `cause`.
    public static <R> ForwardApplyResponse<R> forwardApplyResponse(NodeId sender, long correlationId, Cause cause) {
        return switch (cause) {
            case SubmissionRefusal refusal -> decidedResponse(sender,
                                                              correlationId,
                                                              cause,
                                                              SubmissionOutcome.refused(refusal),
                                                              none());
            case ConsensusError.AlreadyCommitted committed -> decidedResponse(sender,
                                                                              correlationId,
                                                                              cause,
                                                                              reported(committed.outcome()),
                                                                              some(committed.batchId()));
            case ConsensusError.CommittedOutcomeUnknown unknown -> decidedResponse(sender,
                                                                                   correlationId,
                                                                                   cause,
                                                                                   SubmissionOutcome.unknown(),
                                                                                   some(unknown.batchId()));
            default -> new ForwardApplyResponse<>(sender,
                                                  correlationId,
                                                  List.of(),
                                                  some(cause.message()),
                                                  none(),
                                                  none());
        };
    }

    /// An [ConsensusError.AlreadyCommitted] confirms the write only as "applied"; any other outcome in it is passed on as unknown.
    private static SubmissionOutcome reported(CommittedOutcome outcome) {
        return outcome == CommittedOutcome.APPLIED
               ? SubmissionOutcome.applied()
               : SubmissionOutcome.unknown();
    }

    private static <R> ForwardApplyResponse<R> decidedResponse(NodeId sender,
                                                               long correlationId,
                                                               Cause cause,
                                                               SubmissionOutcome outcome,
                                                               Option<String> batchId) {
        return new ForwardApplyResponse<>(sender,
                                          correlationId,
                                          List.of(),
                                          some(cause.message()),
                                          some(outcome),
                                          batchId);
    }

    /// What the waiting caller is told: the results only when the response carries neither an outcome nor an error.
    public Result<List<R>> answer() {
        return failure().fold(() -> success(results), Cause::result);
    }

    private Option<Cause> failure() {
        return outcome.map(decided -> decided.cause(sender,
                                                    batchId.or(UNNAMED_BATCH)))
                      .orElse(() -> error.map(Causes::cause));
    }

    @Override
    public StreamType streamType() {
        return StreamType.CONSENSUS;
    }
}
