// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Option;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P8a — `poweredOff` defaults to the conservative `false` everywhere it is not stated.
class InstanceInfoTest {
    private static final InstanceId ID = new InstanceId("i-1");

    @Test
    void poweredOff_fiveArgConstructor_defaultsFalse() {
        var info = new InstanceInfo(ID, InstanceStatus.TERMINATED, List.of(), InstanceType.ON_DEMAND, Map.of());

        assertThat(info.poweredOff()).isFalse();
    }

    @Test
    void poweredOff_sevenArgConstructor_defaultsFalse() {
        var info = new InstanceInfo(ID, InstanceStatus.TERMINATED, List.of(), InstanceType.ON_DEMAND, Map.of(),
                                    Option.none(), Option.none());

        assertThat(info.poweredOff()).isFalse();
    }

    @Test
    void poweredOff_factories_defaultFalse() {
        var shortForm = InstanceInfo.instanceInfo(ID, InstanceStatus.TERMINATED, List.of(), InstanceType.ON_DEMAND).unwrap();
        var tagged = InstanceInfo.instanceInfo(ID, InstanceStatus.TERMINATED, List.of(), InstanceType.ON_DEMAND, Map.of()).unwrap();
        var withNode = InstanceInfo.instanceInfo(ID, InstanceStatus.TERMINATED, List.of(), InstanceType.ON_DEMAND, Map.of(),
                                                 Option.some("n-1")).unwrap();

        assertThat(shortForm.poweredOff()).isFalse();
        assertThat(tagged.poweredOff()).isFalse();
        assertThat(withNode.poweredOff()).isFalse();
    }

    @Test
    void poweredOff_canonicalConstructor_keepsStatedTrue() {
        assertThat(poweredOffInfo().poweredOff()).isTrue();
    }

    @Test
    void poweredOff_withObservedZone_carriesTheObservation() {
        assertThat(poweredOffInfo().withObservedZone(Option.some("eu-1")).poweredOff()).isTrue();
    }

    @Test
    void poweredOff_withStatus_resetsToFalse() {
        assertThat(poweredOffInfo().withStatus(InstanceStatus.RUNNING).poweredOff()).isFalse();
    }

    private static InstanceInfo poweredOffInfo() {
        return new InstanceInfo(ID, InstanceStatus.TERMINATED, List.of(), InstanceType.ON_DEMAND, Map.of(),
                                Option.none(), Option.none(), true);
    }
}
