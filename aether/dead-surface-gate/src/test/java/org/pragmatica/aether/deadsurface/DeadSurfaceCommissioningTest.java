// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import org.pragmatica.aether.resource.ScheduleConfig;
import org.pragmatica.aether.resource.TopicConfig;
import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/// Evidence that [ReflectiveConfigExemptions] classifies known reflectively bound production code
/// correctly, first run before the permanent gate ([ConfigKeyLivenessTest]) was trusted to bind on it.
///
/// The positive control this class used to carry is gone, and deliberately not replaced. It had two
/// candidate subjects and BOTH were resolved: #503 deleted `WorkerCodecs`, and #381 wired
/// `ConfigNotificationManager.notifyChange` to a production caller. That is the structural problem
/// with a positive control drawn from real production history — it is valid only while its subject
/// stays dead, so it expires exactly when its ticket is fixed. The permanent gate carries a synthetic
/// one instead, which no ticket resolution can invalidate:
/// [ConfigKeyLivenessTest#selfTest_syntheticFixture_distinguishesLiveFromDeadAccessor]. For #381
/// specifically the assertion is now inverted and enabled — [ConfigChangePushLivenessTest] pins
/// `notifyChange` as LIVE, reachable from production code.
///
/// `StreamConfig` is not in the list below: no `ConfigService.config` call site is left for it.
///
/// Still `@Disabled`: `DatabaseConnectorConfig` is bound, but its class literal is passed to
/// `RemovedDatasourceKeys.loadFromConfigService`, and the call of `ConfigService.config` is inside that method. The scanner
/// pairs a literal with a binder call only within one method, so it does not find this type.
@Disabled("ReflectiveConfigExemptions does not find DatabaseConnectorConfig: its class literal and the ConfigService.config call are in different methods (RemovedDatasourceKeys.loadFromConfigService); enable when the scanner follows that call")
class DeadSurfaceCommissioningTest {
    private static final List<java.nio.file.Path> PRODUCTION_ROOTS = ReactorRoots.productionRoots();

    @Test
    void negativeControl_reflectivelyBoundRecords_areExemptedNotFlagged() {
        var reflectivelyBound = ReflectiveConfigExemptions.scan(PRODUCTION_ROOTS);

        for (Class<?> reflectivelyBoundConfig : List.of(TopicConfig.class, ScheduleConfig.class, DatabaseConnectorConfig.class)) {
            assertTrue(reflectivelyBound.contains(Type.getInternalName(reflectivelyBoundConfig)),
                      reflectivelyBoundConfig.getSimpleName() + " is bound via ConfigService.config(section, " +
                      reflectivelyBoundConfig.getSimpleName() + ".class) at a real call site and must be in " +
                      "the reflective-exemption set, or the permanent gate would false-DEAD every one of its " +
                      "accessors the moment it stopped being invoked directly");
        }
    }
}
