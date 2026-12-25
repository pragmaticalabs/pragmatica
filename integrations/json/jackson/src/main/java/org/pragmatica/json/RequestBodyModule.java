/*
 *  Copyright (c) 2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */
package org.pragmatica.json;

import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Patch;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import tools.jackson.core.JsonParser;
import tools.jackson.core.Version;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.deser.std.StdScalarDeserializer;
import tools.jackson.databind.deser.std.DelegatingDeserializer;
import tools.jackson.databind.introspect.Annotated;
import tools.jackson.databind.introspect.AnnotatedMember;
import tools.jackson.databind.introspect.AnnotatedParameter;
import tools.jackson.databind.introspect.NopAnnotationIntrospector;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.type.ArrayType;
import tools.jackson.databind.type.CollectionType;
import tools.jackson.databind.type.MapType;


/// Jackson module for a mapper that reads a route request body (#4613), giving the verdicts the generated codecs give.
/// Registered by `JsonMapper.requestReading()` only: vendor responses, stored documents and every other read keep the
/// general mapper's leniency.
///
/// A record component that is neither an `Option` nor a `Patch` refuses both an explicit `null` and an absent member;
/// primitives are already refused by [StrictPrimitivesModule]. A component's own `@JsonSetter(nulls = ...)` overrides the
/// refusal. A `null` element of a collection or array, or a `null` map value, is refused at any depth, except where the
/// element type reads `null` as its own empty value (`Option`). A document that is the literal `null` is not covered
/// here: the caller refuses it.
///
/// Text that Jackson reads as no value for a non-text scalar (`""`, a blank, `"null"` for a number, a boolean or a
/// time) is refused wherever it stands, so that it never becomes `Some(null)`, a `Null` patch or a value object over
/// `null`. For a `String` it is a value.
public class RequestBodyModule extends SimpleModule {
    public RequestBodyModule() {
        super("pragmatica-request-body", Version.unknownVersion());
    }

    @Contract
    @Override
    public void setupModule(SetupContext context) {
        super.setupModule(context);
        context.addDeserializerModifier(new ContainersOnly());
        context.addDeserializerModifier(new ScalarsOnly());
        // Appended, so that an explicit annotation on a component wins.
        context.appendAnnotationIntrospector(new RequiredComponents());
    }

    /// Declares `Nulls.FAIL` for the record components that have no empty state. Jackson applies it to an explicit
    /// `null` and to an absent creator property alike.
    private static final class RequiredComponents extends NopAnnotationIntrospector {
        @Override
        public JsonSetter.Value findSetterInfo(MapperConfig<?> config, Annotated annotated) {
            return isRequiredComponent(annotated)
                   ? JsonSetter.Value.forValueNulls(Nulls.FAIL)
                   : JsonSetter.Value.empty();
        }

        private static boolean isRequiredComponent(Annotated annotated) {
            var type = annotated.getRawType();

            return declaringClass(annotated).isRecord()
                   && !type.isPrimitive()
                   && !Option.class.isAssignableFrom(type)
                   && !Patch.class.isAssignableFrom(type);
        }

        private static Class<?> declaringClass(Annotated annotated) {
            return switch (annotated) {
                case AnnotatedParameter parameter -> parameter.getOwner().getDeclaringClass();
                case AnnotatedMember member -> member.getDeclaringClass();
                default -> Object.class;
            };
        }
    }

    // Where the check belongs: the scalar is what turns text into `null`, whatever wraps it. A `String` deserializer is
    // left alone: it reads every text as itself.
    private static final class ScalarsOnly extends ValueDeserializerModifier {
        @Override
        public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
                                                       BeanDescription.Supplier description,
                                                       ValueDeserializer<?> deserializer) {
            return deserializer instanceof StdScalarDeserializer<?> && description.getBeanClass() != String.class
                   ? new NoNullFromText(deserializer)
                   : deserializer;
        }
    }

    /// Jackson asks a deserializer to read only what is not the `null` token, so a `null` it answers came from text.
    private static final class NoNullFromText extends DelegatingDeserializer {
        NoNullFromText(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> newDelegatee) {
            return new NoNullFromText(newDelegatee);
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) {
            var value = super.deserialize(parser, context);

            return value == null
                   ? context.reportInputMismatch(handledType(), "text that stands for no value is not accepted")
                   : value;
        }
    }

    private static final class ContainersOnly extends ValueDeserializerModifier {
        @Override
        public ValueDeserializer<?> modifyCollectionDeserializer(DeserializationConfig config,
                                                                 CollectionType type,
                                                                 BeanDescription.Supplier description,
                                                                 ValueDeserializer<?> deserializer) {
            return new NoNullElements(deserializer);
        }

        @Override
        public ValueDeserializer<?> modifyMapDeserializer(DeserializationConfig config,
                                                          MapType type,
                                                          BeanDescription.Supplier description,
                                                          ValueDeserializer<?> deserializer) {
            return new NoNullElements(deserializer);
        }

        @Override
        public ValueDeserializer<?> modifyArrayDeserializer(DeserializationConfig config,
                                                            ArrayType type,
                                                            BeanDescription.Supplier description,
                                                            ValueDeserializer<?> deserializer) {
            return new NoNullElements(deserializer);
        }
    }

    /// Checks the container that was read: an element type with an empty value of its own has already turned `null` into
    /// it, so a remaining Java `null` is one nothing accepted.
    private static final class NoNullElements extends DelegatingDeserializer {
        NoNullElements(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> newDelegatee) {
            return new NoNullElements(newDelegatee);
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) {
            var container = super.deserialize(parser, context);

            return holdsNull(container)
                   ? context.reportInputMismatch(handledType(), "null is not accepted as an element or map value")
                   : container;
        }

        private static boolean holdsNull(Object container) {
            return switch (container) {
                case Collection<?> elements -> elements.stream().anyMatch(Objects::isNull);
                case Map<?, ?> entries -> entries.values().stream().anyMatch(Objects::isNull);
                case Object[] elements -> Arrays.stream(elements).anyMatch(Objects::isNull);
                default -> false;
            };
        }
    }
}
