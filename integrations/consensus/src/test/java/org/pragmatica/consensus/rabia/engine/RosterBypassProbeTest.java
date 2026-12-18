package org.pragmatica.consensus.rabia.engine;

import java.util.AbstractCollection;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.seat;

/// Verifier probe v4116a: R-I8 must hold even when the argument collection changes between the check and the copy.
class RosterBypassProbeTest {
    private static Collection<VoterId> shifting() {
        var before = List.of(seat("n1", 7).unwrap(), seat("n2", 8).unwrap());
        var after = List.of(seat("n1", 7).unwrap(), seat("n1", 9).unwrap());
        var reads = new AtomicInteger();
        return new AbstractCollection<>() {
            @Override
            public Iterator<VoterId> iterator() {
                return (reads.getAndIncrement() == 0 ? before : after).iterator();
            }

            @Override
            public int size() {
                return 2;
            }
        };
    }

    private static long duplicateSeats(Result<Roster> result) {
        return result.fold(_ -> 0L, r -> r.seats().size() - r.seats().stream().map(VoterId::nodeId).distinct().count());
    }

    @Test
    void roster_fromACollectionThatChangesBetweenCheckAndCopy_neverHoldsTwoTokensForOneNode() {
        var result = Roster.roster(shifting());
        assertThat(duplicateSeats(result)).as("outcome %s", result.fold(Cause::message, Roster::toString)).isZero();
    }

    @Test
    void control_copyFirstClosesIt() {
        var result = Roster.roster(List.copyOf(shifting()));
        assertThat(duplicateSeats(result)).as("outcome %s", result.fold(Cause::message, Roster::toString)).isZero();
    }
}
