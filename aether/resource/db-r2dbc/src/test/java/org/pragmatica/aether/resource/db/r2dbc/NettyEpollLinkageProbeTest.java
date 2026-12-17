package org.pragmatica.aether.resource.db.r2dbc;

import io.netty.channel.epoll.Epoll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NettyEpollLinkageProbeTest {
    @Test
    void epollNativeLinksAgainstUnixCommon() throws Exception {
        var linux = System.getProperty("os.name").toLowerCase().contains("linux");
        org.junit.jupiter.api.Assumptions.assumeTrue(linux);
        assertNull(Epoll.unavailabilityCause());
        assertTrue(Class.forName("io.netty.channel.unix.Errors").getName().endsWith("Errors"));
    }
}
