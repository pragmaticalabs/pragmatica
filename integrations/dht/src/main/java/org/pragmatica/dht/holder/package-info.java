// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

/// The DHT redesign's global holder data plane (DHT Wave 1 D4): one partition's holder state, the one mutation entry
/// point over it, and the block store port it writes through. The spec of this package is the model
/// `DhtDataPlane.tla` (its nine `Holder*` actions); each action is one atomic region of [GlobalHolder].
package org.pragmatica.dht.holder;
