// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.failedload;

import org.pragmatica.aether.resource.ResourceFactory;
import org.pragmatica.aether.testkit.trackedresource.TrackedConfig;
import org.pragmatica.lang.Promise;


/// The slice's own factory. Packaged into the throw-away slice jar with its `META-INF/services` descriptor, never on the
/// test classpath's service list.
public final class OwnResourceFactory implements ResourceFactory<OwnResource, TrackedConfig> {
    @Override
    public Class<OwnResource> resourceType() {
        return OwnResource.class;
    }

    @Override
    public Class<TrackedConfig> configType() {
        return TrackedConfig.class;
    }

    @Override
    public Promise<OwnResource> provision(TrackedConfig config) {
        FailedLoadProbe.opened();

        return Promise.success(FailedLoadProbe::closed);
    }
}
