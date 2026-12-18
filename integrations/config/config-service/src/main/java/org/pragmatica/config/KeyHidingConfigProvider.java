// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Option.none;


/// Decorator that makes the keys a predicate names absent from a delegate `ConfigurationProvider`.
///
/// A hidden key is absent from [#getString], [#keys], [#staticKeys] and [#asMap] alike, so no read path answers
/// it. The delegate's own [ConfigSource]s are not handed out either: [#sources()] is this view as the single
/// source, because a caller that could reach the underlying sources could read the hidden key there.
///
/// The view tracks the delegate (a delegate that changes is read live); [#reload()] reloads the delegate and
/// hides the same keys from the result.
///
/// Thread safety mirrors the delegate.
public final class KeyHidingConfigProvider implements ConfigurationProvider {
    private final Predicate<String> hidden;
    private final ConfigurationProvider delegate;

    private KeyHidingConfigProvider(Predicate<String> hidden, ConfigurationProvider delegate) {
        this.hidden = hidden;
        this.delegate = delegate;
    }

    /// Hide every key the predicate accepts from a provider.
    ///
    /// @param hidden   Accepts the keys that must be absent
    /// @param delegate Backing provider
    /// @return View of `delegate` without the hidden keys
    public static KeyHidingConfigProvider keyHidingConfigProvider(Predicate<String> hidden,
                                                                  ConfigurationProvider delegate) {
        return new KeyHidingConfigProvider(hidden, delegate);
    }

    @Override
    public Option<String> getString(String key) {
        return hidden.test(key)
               ? none()
               : delegate.getString(key);
    }

    @Override
    public Set<String> keys() {
        return visible(delegate.keys());
    }

    @Override
    public Set<String> staticKeys() {
        return visible(delegate.staticKeys());
    }

    @Override
    public Map<String, String> asMap() {
        return delegate.asMap()
                       .entrySet()
                       .stream()
                       .filter(this::shownEntry)
                       .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    @Override
    public List<ConfigSource> sources() {
        return List.of(this);
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public String displayName() {
        return delegate.displayName();
    }

    @Override
    public Result<ConfigSource> reload() {
        return delegate.reload()
                       .map(this::hiding);
    }

    private ConfigSource hiding(ConfigSource reloaded) {
        return keyHidingConfigProvider(hidden,
                                       reloaded instanceof ConfigurationProvider provider
                                       ? provider
                                       : ConfigurationProvider.configurationProvider(reloaded));
    }

    private boolean shownEntry(Map.Entry<String, String> entry) {
        return shown(entry.getKey());
    }

    private boolean shown(String key) {
        return ! hidden.test(key);
    }

    private Set<String> visible(Set<String> keys) {
        return keys.stream()
                   .filter(this::shown)
                   .collect(Collectors.toUnmodifiableSet());
    }
}
