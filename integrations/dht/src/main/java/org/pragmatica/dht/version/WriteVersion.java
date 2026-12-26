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
package org.pragmatica.dht.version;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.serialization.Codec;


/// The version of one DHT write (#4617): the writer's HLC reading and the writer itself, ordered as one value.
///
/// Two writers can read equal HLC values, so a reading alone does not tell their writes apart: each replica would keep
/// whichever it met first, and the failed writer's rollback would delete the other writer's entry. With the writer in
/// the order, writes of different writers never have equal versions and every replica orders them the same way. One
/// writer's own versions differ because the node stamps every write from one clock, which never answers the same
/// reading twice while the process runs.
///
/// The reading is an opaque [Reading] with no public accessor for its number, so code outside this package does not
/// order or match writes by the number alone by accident. The number is not hidden: [#toString] prints it and
/// [#digestBytes] contains it. The answers a caller may need (expiry, digest input, wire size, text) are methods here.
@Codec
public record WriteVersion(Reading reading, NodeId writer) implements Comparable<WriteVersion> {
    /// The version of an entry or an answer no writer stamped: older than every stamped one.
    public static final WriteVersion UNSTAMPED = writeVersion(HlcTimestamp.ZERO, HlcTimestamp.ZERO.nodeId());

    /// The packed HLC value. Package-private on purpose, see [WriteVersion].
    @Codec
    record Reading(long packed) {
        private static Reading reading(HlcTimestamp time) {
            return new Reading(time.packed());
        }
    }

    /// The version of a write `writer` makes at `time`. The writer is the node, whatever id its clock reports.
    public static WriteVersion writeVersion(HlcTimestamp time, NodeId writer) {
        return new WriteVersion(Reading.reading(time), writer);
    }

    /// The HLC reading first, then the writer's id.
    @Override
    public int compareTo(WriteVersion other) {
        return timestamp().compareTo(other.timestamp());
    }

    /// Whether the write was made at or before `epochMillis`, by the physical part of its reading: what tombstone expiry
    /// asks.
    public boolean writtenAtOrBefore(long epochMillis) {
        return timestamp().physicalMillis() <= epochMillis;
    }

    /// The bytes a digest covers: equal exactly when the versions are equal.
    public byte[] digestBytes() {
        var id = writerBytes();

        return ByteBuffer.allocate(Long.BYTES + id.length)
                         .putLong(reading.packed())
                         .put(id)
                         .array();
    }

    /// The bytes the writer's id adds to an entry on the wire; the reading is part of an entry's fixed cost.
    public int writerLength() {
        return writerBytes().length;
    }

    /// `millis/counter@writer`: distinct for distinct versions.
    @Override
    public String toString() {
        return timestamp().toString();
    }

    private HlcTimestamp timestamp() {
        return new HlcTimestamp(reading.packed(), writer);
    }

    private byte[] writerBytes() {
        return writer.id()
                     .getBytes(StandardCharsets.UTF_8);
    }
}
