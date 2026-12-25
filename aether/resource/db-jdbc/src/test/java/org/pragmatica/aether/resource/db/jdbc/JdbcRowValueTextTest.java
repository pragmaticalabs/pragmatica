package org.pragmatica.aether.resource.db.jdbc;

import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.RowMapper;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.resource.db.DatabaseConnectorConfig.databaseConnectorConfigBuilder;

/// A stored value must not appear in what a failed row conversion or column read says about itself.
class JdbcRowValueTextTest {
    private static final String STORED = "s3cr3t-value";
    private static final String SELECT = "SELECT name FROM row_values";
    private static final RowMapper<String> REJECTING = row -> row.getString("name")
                                                                 .flatMap(value -> Causes.cause("rejected: " + value)
                                                                                         .<String> result());
    private static final RowMapper<Integer> MISTYPED = row -> row.getInt("name");

    private SqlConnector connector;

    @BeforeEach
    void freshTable() {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:row_values;DB_CLOSE_DELAY=-1");
        var config = databaseConnectorConfigBuilder().withName("row-values")
                                                     .withHost("localhost")
                                                     .withDatabase("row_values")
                                                     .withType(DatabaseType.H2)
                                                     .build()
                                                     .unwrap();
        connector = JdbcSqlConnector.jdbcSqlConnector(config, dataSource);
        connector.update("DROP TABLE IF EXISTS row_values").await().unwrap();
        connector.update("CREATE TABLE row_values(name VARCHAR)").await().unwrap();
        connector.update("INSERT INTO row_values(name) VALUES (?)", STORED).await().unwrap();
    }

    @Test
    void queryOne_rejectedRow_doesNotQuoteTheValue() {
        assertRejected(failureOf(connector.queryOne(SELECT, REJECTING)));
    }

    @Test
    void queryOptional_rejectedRow_doesNotQuoteTheValue() {
        assertRejected(failureOf(connector.queryOptional(SELECT, REJECTING)));
    }

    @Test
    void queryList_rejectedRow_doesNotQuoteTheValue() {
        assertRejected(failureOf(connector.queryList(SELECT, REJECTING)));
    }

    @Test
    void queryList_failedColumnRead_doesNotQuoteTheValue() {
        var cause = failureOf(connector.queryList(SELECT, MISTYPED));

        assertThat(cause.message()).contains("getInt(name)")
                                   .doesNotContain(STORED);
        assertThat(cause.toString()).doesNotContain(STORED);
    }

    private static void assertRejected(Cause cause) {
        for (var text : List.of(cause.message(), cause.toString(), cause.clientMessage())) {
            assertThat(text).doesNotContain(STORED);
        }
        assertThat(cause.clientMessage()).isEqualTo("Database query failed");
    }

    private static <T> Cause failureOf(Promise<T> promise) {
        return promise.await()
                      .fold(cause -> cause, value -> fail("Expected a failure, got " + value));
    }
}
