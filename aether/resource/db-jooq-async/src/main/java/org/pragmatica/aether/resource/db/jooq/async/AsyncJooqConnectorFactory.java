// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.async;

import java.util.function.Function;

import org.pragmatica.aether.resource.ResourceFactory;
import org.pragmatica.aether.resource.ResourceHealth;
import org.pragmatica.aether.resource.db.ConnectionHealth;
import org.pragmatica.aether.resource.db.jooq.JooqSharedPoolSupport;
import org.pragmatica.aether.resource.db.jooq.JooqConnectorView;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.aether.resource.db.SharedPoolSupport;
import org.pragmatica.aether.resource.db.DbShareKey;
import org.pragmatica.aether.resource.NodeShareable;
import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseConnectorError;
import org.pragmatica.aether.resource.db.jooq.JooqConnector;
import org.pragmatica.postgres.net.Connectible;
import org.pragmatica.postgres.net.netty.ConnectionProbe;
import org.pragmatica.postgres.net.netty.NettyConnectibleBuilder;
import org.pragmatica.aether.resource.db.jooq.async.internal.postgres.PgAsyncConnectionFactory;
import org.pragmatica.lang.Promise;

import static org.pragmatica.postgres.net.ReleaseChain.releasingOnFailure;


/// A [NodeShareable] factory (#2973): slices on one node whose datasource resolves to the same connection settings share
/// one pool, and each receives its own view of it.
public final class AsyncJooqConnectorFactory implements ResourceFactory<JooqConnector, DatabaseConnectorConfig>, NodeShareable<JooqConnector, DatabaseConnectorConfig> {
    @Override
    public Class<JooqConnector> resourceType() {
        return JooqConnector.class;
    }

    @Override
    public Class<DatabaseConnectorConfig> configType() {
        return DatabaseConnectorConfig.class;
    }

    @Override
    public int priority() {
        return 20;
    }

    @Override
    public boolean supports(DatabaseConnectorConfig config) {
        return config.asyncUrl()
                     .isPresent();
    }

    @Override
    public Promise<JooqConnector> provision(DatabaseConnectorConfig config) {
        // D2.8 (#2973): the driver and the pool's event-loop threads are created under this factory's class loader, never a
        // slice's, because the pool may be shared by every slice on the node and outlive the slice that opened it.
        return Promise.lift(DatabaseConnectorError::databaseFailure,
                            () -> SharedPoolSupport.underClassLoaderOf(getClass(),
                                                                       () -> connector(config,
                                                                                       new NettyConnectibleBuilder(),
                                                                                       pool -> over(config, pool))))
                      .flatMap(connecting -> connecting);
    }

    /// #2973: the effective endpoint, credentials, pool settings, properties and application name of the ASYNC transport (this connector sends no application name; the configured value is keyed all the same).
    @Override
    public Option<Object> shareKey(DatabaseConnectorConfig config) {
        return DbShareKey.dbShareKey(getClass(), JooqConnector.class, config, DatabaseConnectorConfig.Transport.ASYNC);
    }

    @Override
    public JooqConnector view(JooqConnector pool, Fn0<Promise<Unit>> release) {
        return JooqConnectorView.jooqConnectorView(pool, release);
    }

    /// The warm-up is the transport's real one: this connector builds its pg-async pool without a warm-up, so it opens nothing at provisioning.
    @Override
    public PoolDemand demand(DatabaseConnectorConfig config) {
        return SharedPoolSupport.poolDemand(config, DatabaseConnectorConfig.Transport.ASYNC, 0);
    }

    @Override
    public Option<Promise<ServerProbe>> probe(JooqConnector pool) {
        return JooqSharedPoolSupport.probe(pool);
    }

    /// Asks the server over a connection of its own, with the settings the pool connects with.
    @Override
    public Promise<ResourceHealth> health(JooqConnector connector) {
        return ConnectionHealth.health(() -> ConnectionProbe.probe(configured(new NettyConnectibleBuilder(),
                                                                              connector.config()),
                                                                   ConnectionHealth.LIMIT));
    }

    /// BER (#3635): `builder.pool()` holds a lease from the moment it returns, so a failure of the connector built over it
    /// closes that pool before the failure is reported. Guarantee earned: no pool lease outlives a failed assembly; the
    /// close outcome is dropped, the assembly failure is the result. `over` is the construction of the connector over the pool
    /// (the test seam for its failure).
    static Promise<JooqConnector> connector(DatabaseConnectorConfig config,
                                            NettyConnectibleBuilder builder,
                                            Function<Connectible, JooqConnector> over) {
        var connectible = configured(builder, config).pool();

        return releasingOnFailure(Promise.lift(DatabaseConnectorError::databaseFailure, () -> over.apply(connectible)),
                                  connectible::close);
    }

    /// The settings the pool and the health check share. The validation query is one of them: a server that fails it hands
    /// out no pool connection either.
    private static NettyConnectibleBuilder configured(NettyConnectibleBuilder builder, DatabaseConnectorConfig config) {
        builder.hostname(config.effectiveHost(DatabaseConnectorConfig.Transport.ASYNC))
               .port(config.effectivePort(DatabaseConnectorConfig.Transport.ASYNC))
               .database(config.effectiveDatabase(DatabaseConnectorConfig.Transport.ASYNC));
        config.effectiveUsername(DatabaseConnectorConfig.Transport.ASYNC).onPresent(builder::username);
        config.effectivePassword(DatabaseConnectorConfig.Transport.ASYNC).onPresent(builder::password);
        builder.maxConnections(config.poolConfig().maxConnections());
        config.poolConfig().validationQuery().onPresent(builder::validationQuery);

        return builder;
    }

    private static JooqConnector over(DatabaseConnectorConfig config, Connectible connectible) {
        return AsyncJooqConnector.asyncJooqConnector(config,
                                                     PgAsyncConnectionFactory.pgAsyncConnectionFactory(connectible));
    }
}
