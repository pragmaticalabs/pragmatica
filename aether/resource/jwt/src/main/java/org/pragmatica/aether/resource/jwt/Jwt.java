// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.jwt;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.pragmatica.aether.http.security.JwtSigner;
import org.pragmatica.aether.slice.annotation.ResourceQualifier;


/// #3800 lane A SKELETON: qualifier of the application's [JwtSigner]. The signer is provisioned by [JwtSignerFactory]
/// from an extension the runtime stamps; the application never receives the signing key.
@ResourceQualifier(type = JwtSigner.class, config = "jwt")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
public @interface Jwt {}
