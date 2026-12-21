package org.pragmatica.postgres;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.pragmatica.postgres.net.Connectible;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// #4261 (C-4265-POOL): a connection whose socket is already shut down is dropped on release, not queued idle, so that
/// `close()` never shuts a dead connection down a second time. A live connection still queues for the next borrower.
@Tag("Slow")
public class PgConnectionPoolReleaseTest {
    @RegisterExtension
    static final DatabaseExtension dbr = DatabaseExtension.defaultConfiguration();

    @Test
    public void release_ofShutDownConnection_dropsIt_andCloseSucceeds() {
        var pool = dbr.builder.pool();
        var connection = (PgConnection) DatabaseExtension.block(pool.getConnection());

        DatabaseExtension.block(connection.shutdown());
        DatabaseExtension.block(connection.close());

        assertTrue(closed(pool), "pool close after releasing a shut-down connection");
    }

    @Test
    public void release_ofLiveConnection_queuesItForTheNextBorrower() {
        var pool = dbr.builder.pool();
        var connection = DatabaseExtension.block(pool.getConnection());

        DatabaseExtension.block(connection.close());

        assertSame(connection, DatabaseExtension.block(pool.getConnection()));
        DatabaseExtension.block(connection.close());
        assertTrue(closed(pool), "pool close after releasing a live connection");
    }

    @Test
    public void close_ofIdleConnectionThatDiedAfterQueued_succeeds() {
        var pool = dbr.builder.pool();
        var connection = (PgConnection) DatabaseExtension.block(pool.getConnection());

        DatabaseExtension.block(connection.close());
        DatabaseExtension.block(connection.shutdown());

        assertTrue(closed(pool), "pool close with an idle connection that died after it was queued");
    }

    private static boolean closed(Connectible pool) {
        return pool.close().await().isSuccess();
    }
}
