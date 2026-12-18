/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.consensus.rabia.engine;

import java.util.Objects;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;


/// An immutable electorate: the incarnation it belongs to, its epoch and its roster.
///
/// A final class with a private constructor: the factory is the only way to build one.
public final class VoterConfiguration {
    private final EngineIncarnationId engineIncarnationId;
    private final long epoch;
    private final Roster roster;

    private VoterConfiguration(EngineIncarnationId engineIncarnationId, long epoch, Roster roster) {
        this.engineIncarnationId = engineIncarnationId;
        this.epoch = epoch;
        this.roster = roster;
    }

    public static Result<VoterConfiguration> voterConfiguration(EngineIncarnationId engineIncarnationId,
                                                                long epoch,
                                                                Roster roster) {
        return Verify.ensure(epoch, Verify.Is::nonNegative, Error.NEGATIVE_EPOCH).map(valid -> new VoterConfiguration(engineIncarnationId,
                                                                                                                      valid,
                                                                                                                      roster));
    }

    public EngineIncarnationId engineIncarnationId() {
        return engineIncarnationId;
    }

    public long epoch() {
        return epoch;
    }

    public Roster roster() {
        return roster;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof VoterConfiguration that
               && engineIncarnationId.equals(that.engineIncarnationId)
               && epoch == that.epoch
               && roster.equals(that.roster);
    }

    @Override
    public int hashCode() {
        return Objects.hash(engineIncarnationId, epoch, roster);
    }

    @Override
    public String toString() {
        return "VoterConfiguration[" + engineIncarnationId + ", " + epoch + ", " + roster + "]";
    }

    public enum Error implements Cause {
        NEGATIVE_EPOCH("A voter configuration epoch must not be negative");
        private final String message;
        Error(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }
}
