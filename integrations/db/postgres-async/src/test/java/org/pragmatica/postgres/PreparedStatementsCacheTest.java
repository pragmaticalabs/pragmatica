package org.pragmatica.postgres;

import org.pragmatica.postgres.net.Connectible;
import org.pragmatica.postgres.net.Connection;
import org.pragmatica.postgres.net.PreparedStatement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.pragmatica.postgres.DatabaseExtension.block;

/**
 * @author Marat Gainullin
 */
@Tag("Slow")
public class PreparedStatementsCacheTest {

    private static final String SELECT_52 = "select 52";
    private static final String SELECT_32 = "select 32";

    @RegisterExtension
    static final DatabaseExtension dbr = DatabaseExtension.withMaxConnections(5);

    private Connectible pool;

    @BeforeEach
    public void setup() {
        pool = dbr.builder
                .maxConnections(1)
                .maxStatements(1)
                .pool();
    }

    /// Statements the server still holds for this session: the invariant is that it equals what the cache still owns,
    /// so a statement whose server-side CLOSE was skipped is a leak that shows up here. The count is a script (simple
    /// protocol), so asking does not itself prepare a named statement.
    private static long statementsHeldByServer(Connection conn) {
        return block(conn.completeScript("select count(*) from pg_prepared_statements")).iterator()
                                                                                        .next()
                                                                                        .iterator()
                                                                                        .next()
                                                                                        .getLong(0);
    }

    @AfterEach
    public void shutdown() {
        block(pool.close());
    }

    @Test
    public void shouldEvictedStatementBeReallyClosed() {
        Connection conn = block(pool.getConnection());
        try {
            PreparedStatement evictor = block(conn.prepareStatement(SELECT_52));
            try {
                PreparedStatement evicted = block(conn.prepareStatement(SELECT_32));
                block(evicted.close());
            } finally {
                block(evictor.close());
            }
            assertEquals(1, statementsHeldByServer(conn), "only the cached statement is left on the server");
        } finally {
            block(conn.close());
        }
    }

    @Test
    public void shouldDuplicatedStatementBeReallyClosed() {
        Connection conn = block(pool.getConnection());
        try {
            PreparedStatement stmt = block(conn.prepareStatement(SELECT_52));
            try {
                PreparedStatement duplicated = block(conn.prepareStatement(SELECT_52));
                block(duplicated.close());
            } finally {
                block(stmt.close());
            }
            assertEquals(1, statementsHeldByServer(conn), "only the cached statement is left on the server");
        } finally {
            block(conn.close());
        }
    }

    @Test
    public void shouldDuplicatedAndEvictedStatementsBeReallyClosed() {
        Connection conn = block(pool.getConnection());
        try {
            PreparedStatement stmt = block(conn.prepareStatement(SELECT_52));
            try {
                PreparedStatement duplicated = block(conn.prepareStatement(SELECT_52));
                try {
                    PreparedStatement evicted = block(conn.prepareStatement(SELECT_32));
                    block(evicted.close());
                } finally {
                    block(duplicated.close());
                }
            } finally {
                block(stmt.close());
            }
            assertEquals(1, statementsHeldByServer(conn), "only the cached statement is left on the server");
        } finally {
            block(conn.close());
        }
    }

}
