// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;


public sealed interface CloudCertificateProviderError extends Cause {
    static CertificateFetchFailed certificateFetchFailed(String secretPath, Throwable cause) {
        return new CertificateFetchFailed(secretPath, cause);
    }

    static InvalidCertificateMaterial invalidCertificateMaterial(String detail) {
        return new InvalidCertificateMaterial(detail);
    }

    static CertificateIssueFailed certificateIssueFailed(String nodeId, Throwable cause) {
        return new CertificateIssueFailed(nodeId, cause);
    }

    static GossipKeyFailed gossipKeyFailed(String detail) {
        return new GossipKeyFailed(detail);
    }

    record CertificateFetchFailed(String secretPath, Throwable cause) implements CloudCertificateProviderError {
        @Override
        public String message() {
            return describe(Causes.fromThrowable(cause).message());
        }

        @Override
        public String clientMessage() {
            return describe(Causes.fromThrowable(cause).clientMessage());
        }

        private String describe(String thrown) {
            return "Certificate fetch failed for '" + secretPath + "': " + thrown;
        }
    }

    record InvalidCertificateMaterial(String detail) implements CloudCertificateProviderError {
        @Override
        public String message() {
            return "Invalid certificate material: " + detail;
        }
    }

    record CertificateIssueFailed(String nodeId, Throwable cause) implements CloudCertificateProviderError {
        @Override
        public String message() {
            return describe(Causes.fromThrowable(cause).message());
        }

        @Override
        public String clientMessage() {
            return describe(Causes.fromThrowable(cause).clientMessage());
        }

        private String describe(String thrown) {
            return "Certificate issue failed for node " + nodeId + ": " + thrown;
        }
    }

    record GossipKeyFailed(String detail) implements CloudCertificateProviderError {
        @Override
        public String message() {
            return "Gossip key failed: " + detail;
        }
    }
}
