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

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Patch;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import tools.jackson.core.Version;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.deser.std.DelegatingDeserializer;
import tools.jackson.databind.introspect.Annotated;
import tools.jackson.databind.introspect.AnnotatedMember;
import tools.jackson.databind.introspect.AnnotatedParameter;
import tools.jackson.databind.introspect.NopAnnotationIntrospector;
import tools.jackson.databind.module.SimpleModule;


/// Jackson module that keeps an ABSENT primitive creator property a refusal (#3752). Through Jackson 3.1 a record
/// component of primitive type (`long expectedVersion`) that the body left out failed under
/// `DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES` (on by default), the same refusal an explicit `null` gets. From
/// 3.2 Jackson reads an absent primitive as its zero (`0`, `false`) and the feature no longer reaches it, so a body that
/// omits `expectedVersion` decoded as the `0` fence wildcard. No mapper feature restores the refusal:
/// `FAIL_ON_MISSING_CREATOR_PROPERTIES` also refuses every absent `Option`, `String` and wrapper component.
///
/// Each primitive deserializer is wrapped so an absent value is read as a `null` is: the delegate's own null value, which
/// throws while `FAIL_ON_NULL_FOR_PRIMITIVES` is on and is the zero when it is off.
///
/// Every other record component that is neither an `Option` nor a `Patch` refuses both an explicit `null` and an absent
/// member (#4613), as the generated codecs do; wrapper types, `String`, value objects, records and collections included.
/// The refusal names the component and its type. `Option` reads both as empty, `Patch` reads them as `Null` and
/// `Absent`. A component's own `@JsonSetter(nulls = ...)` overrides the refusal. Elements of a collection, map values
/// and classes that are not records are not covered. Added by `JsonMapper`'s builder to every mapper it builds.
public class StrictPrimitivesModule extends SimpleModule {
    public StrictPrimitivesModule() {
        super("pragmatica-strict-primitives", Version.unknownVersion());
    }

    @Contract
    @Override
    public void setupModule(SetupContext context) {
        super.setupModule(context);
        context.addDeserializerModifier(new PrimitivesOnly());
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

            return declaringClass(annotated).isRecord() && !type.isPrimitive() && !Option.class.isAssignableFrom(type) && !Patch.class.isAssignableFrom(type);
        }

        private static Class<?> declaringClass(Annotated annotated) {
            return switch (annotated) {
                case AnnotatedParameter parameter -> parameter.getOwner()
                                                              .getDeclaringClass();
                case AnnotatedMember member -> member.getDeclaringClass();
                default -> Object.class;
            };
        }
    }

    private static final class PrimitivesOnly extends ValueDeserializerModifier {
        @Override
        public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
                                                       BeanDescription.Supplier description,
                                                       ValueDeserializer<?> deserializer) {
            return description.getBeanClass()
                              .isPrimitive()
                   ? new AbsentIsNull(deserializer)
                   : deserializer;
        }
    }

    private static final class AbsentIsNull extends DelegatingDeserializer {
        AbsentIsNull(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> newDelegatee) {
            return new AbsentIsNull(newDelegatee);
        }

        @Override
        public Object getAbsentValue(DeserializationContext context) {
            return _delegatee.getNullValue(context);
        }
    }
}
