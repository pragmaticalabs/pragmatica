// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;


/// What a stream is the stream OF: a declared stream, a topic, the dead letters of either, or a durable entity keyspace.
///
/// | case | text |
/// |---|---|
/// | [Source.Plain] | `<namespace>:<name>:<version>` |
/// | [Source.Topic] | `topic:<namespace>:<name>:<version>` |
/// | [DeadLetter] | the text of its source, then `.dlq` |
/// | [Entity] | `entity:<keyspace>` |
///
/// Two different addresses never have the same text, and [#streamAddress] reads every text [#asString] renders back to the address it came from.
/// Three rules earn that: a plain address may not begin with the prefix of another kind; `entity:` is looked at first and takes the whole
/// rest, so a keyspace may contain `:` or end in `.dlq`; and a text that is not the rendering of what it parses to is refused.
@Codec
public sealed interface StreamAddress {
    String TOPIC_PREFIX = "topic:";
    String ENTITY_PREFIX = "entity:";
    String DEAD_LETTER_SUFFIX = ".dlq";
    Fn1<Cause, String> NOT_A_STREAM_ADDRESS = Causes.forOneValue("Not a canonical stream address: '%s'");

    Fn1<Cause, ResourceAddress> KIND_PREFIX_RESERVED = Causes.forOneValue("A plain stream address must not begin with 'topic:' or 'entity:': '%s'");

    /// The one text form of the address; [#streamAddress] is its inverse.
    String asString();

    static Result<StreamAddress> streamAddress(String text) {
        var error = NOT_A_STREAM_ADDRESS.apply(text);

        return Verify.ensure(text, Verify.Is::present, error)
                     .flatMap(StreamAddress::parsed)
                     .filter(error,
                             address -> address.asString()
                                               .equals(text));
    }

    private static Result<StreamAddress> parsed(String text) {
        if (text.startsWith(ENTITY_PREFIX)) {
            return Keyspace.keyspace(text.substring(ENTITY_PREFIX.length())).map(Entity::entity);
        }

        if (text.endsWith(DEAD_LETTER_SUFFIX)) {
            return Source.source(text.substring(0,
                                                text.length() - DEAD_LETTER_SUFFIX.length())).map(DeadLetter::deadLetter);
        }

        return Source.source(text).map(StreamAddress.class::cast);
    }

    /// An address that can have dead letters. A dead-letter stream and an entity stream are not sources, so neither can have any.
    @Codec
    sealed interface Source extends StreamAddress {
        private static Result<Source> source(String text) {
            return text.startsWith(TOPIC_PREFIX)
                   ? ResourceAddress.resourceAddress(text.substring(TOPIC_PREFIX.length())).map(Topic::topic)
                   : ResourceAddress.resourceAddress(text)
                                    .flatMap(Plain::plain)
                                    .map(Source.class::cast);
        }

        /// A stream a blueprint declares, or one of the framework's own in the `system` namespace.
        record Plain(ResourceAddress address) implements Source {
            /// Refuses the namespaces `topic` and `entity`: their addresses would read as another kind.
            public static Result<Plain> plain(ResourceAddress address) {
                return Verify.ensure(address, Plain::hasNoKindPrefix, KIND_PREFIX_RESERVED).map(Plain::new);
            }

            private static boolean hasNoKindPrefix(ResourceAddress address) {
                var text = address.asString();

                return ! text.startsWith(TOPIC_PREFIX) && !text.startsWith(ENTITY_PREFIX);
            }

            @Override
            public String asString() {
                return address.asString();
            }

            @Override
            public String toString() {
                return asString();
            }
        }

        /// The stream behind a durable topic.
        record Topic(ResourceAddress address) implements Source {
            public static Topic topic(ResourceAddress address) {
                return new Topic(address);
            }

            @Override
            public String asString() {
                return TOPIC_PREFIX + address.asString();
            }

            @Override
            public String toString() {
                return asString();
            }
        }
    }

    /// The records the consumers of `source` gave up on.
    record DeadLetter(Source source) implements StreamAddress {
        public static DeadLetter deadLetter(Source source) {
            return new DeadLetter(source);
        }

        @Override
        public String asString() {
            return source.asString() + DEAD_LETTER_SUFFIX;
        }

        @Override
        public String toString() {
            return asString();
        }
    }

    /// The log of a durable entity keyspace.
    record Entity(Keyspace keyspace) implements StreamAddress {
        public static Entity entity(Keyspace keyspace) {
            return new Entity(keyspace);
        }

        @Override
        public String asString() {
            return ENTITY_PREFIX + keyspace.value();
        }

        @Override
        public String toString() {
            return asString();
        }
    }
}
