package org.pragmatica.dht;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.version.WriteVersion;
import org.pragmatica.hlc.HlcTimestamp;

/// Test versions: the HLC reading a test names, written by one fixed test writer, so versions made here order and compare
/// by their readings alone.
public final class TestVersions {
    private static final NodeId WRITER = new NodeId("test-writer");

    private TestVersions() {}

    /// The version of a write at `reading`; `0` is the unstamped version.
    public static WriteVersion writeVersionAt(long reading) {
        return reading == 0L
               ? WriteVersion.UNSTAMPED
               : WriteVersion.writeVersion(new HlcTimestamp(reading, WRITER), WRITER);
    }

    /// The packed HLC reading of `version`, read from its `millis/counter@writer` text.
    public static long readingOf(WriteVersion version) {
        var text = version.toString();
        var slash = text.indexOf('/');

        return HlcTimestamp.pack(Long.parseLong(text.substring(0, slash)),
                                 Integer.parseInt(text.substring(slash + 1, text.indexOf('@', slash))));
    }
}
