// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.generator.source.Code;
import org.pragmatica.jbct.slice.generator.source.SourceWriter;
import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.DependencyModel;
import org.pragmatica.jbct.slice.model.MethodModel;
import org.pragmatica.jbct.slice.topic.MessageContextRule;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.slice.generator.NamingHelpers.capitalize;


/// Generates the local proxy records through which a slice calls its slice dependencies, and the model of the
/// dependency methods those proxies cover.
final class DependencyProxyGenerator {
    static final String CALLER_REQUEST_TYPE = "org.pragmatica.aether.slice.CallerRequest";
    private static final String PROMISE_QUALIFIED_NAME = "org.pragmatica.lang.Promise";
    private static final TypeRef CALLER_REQUEST = TypeRef.of(CALLER_REQUEST_TYPE);
    private static final TypeRef SECURITY_CONTEXT = TypeRef.of(MethodModel.SECURITY_CONTEXT_TYPE);
    /// Continuation indent of the `methodHandle(...)` arguments, aligned under its first argument.
    private static final String CONTINUATION = " ".repeat(53);

    private final ProcessingEnvironment processingEnv;
    private final Elements elements;
    private final Types types;

    DependencyProxyGenerator(GeneratorContext context) {
        this.processingEnv = context.processingEnv();
        this.elements = context.elements();
        this.types = context.types();
    }

    /// #663: dependency methods follow Java interface-inheritance semantics — the scan walks
    /// the super-interface closure breadth-first from the dependency interface, so inherited
    /// abstract methods are proxied (or rejected by the #612 gate) exactly like declared ones.
    /// Before the walk they silently vanished from the scan and javac then failed on the
    /// generated proxy record ("does not override abstract method"), anchored in code the
    /// user never wrote. BFS keeps generation deterministic: declared methods first in
    /// declaration order, then supers level by level in declaration order. The signature set
    /// makes the nearest declaration win an override chain (one proxy entry per signature);
    /// signatures and generated types use `asMemberOf` so a generic super's `lookup(K)` seen
    /// through `extends KeyedQuery<String>` is `lookup(String)`, and its override collapses
    /// onto it.
    List<ProxyMethodInfo> collectProxyMethods(DependencyModel dep) {
        var methods = new ArrayList<ProxyMethodInfo>();
        var interfaceElement = elements.getTypeElement(dep.interfaceQualifiedName());

        if (interfaceElement == null || !(dep.interfaceType() instanceof DeclaredType dependencyType)) {
            return methods;
        }

        var seenSignatures = new HashSet<String>();
        var visited = new HashSet<String>();
        var queue = new ArrayDeque<TypeElement>();

        queue.add(interfaceElement);
        visited.add(interfaceElement.getQualifiedName().toString());
        while (!queue.isEmpty()) {
            var iface = queue.removeFirst();

            for (var enclosed : iface.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.METHOD) {
                    continue;
                }

                var method = (ExecutableElement) enclosed;
                // Only ABSTRACT methods are proxy candidates. javax.lang.model reports implicit
                // modifiers, so this one check excludes static, default, AND Java 9+ private
                // interface methods — a modifier-skip list missed private and changed generated
                // output for interfaces that compiled before the super-interface walk.
                if (!method.getModifiers().contains(Modifier.ABSTRACT) || isObjectLevelMethod(method)) {
                    continue;
                }

                var resolved = (ExecutableType) types.asMemberOf(dependencyType, method);

                if (!seenSignatures.add(methodSignature(method, resolved))) {
                    continue;
                }
                // A dependency method taking a MessageContext cannot be proxied: the caller has no
                // envelope to draw one from. Left unchecked this generates silently — a phantom
                // request record pairing the event with a context nobody can supply.
                if (takesMessageContext(resolved)) {
                    reportContextTakingDependencyMethod(dep, method);
                    continue;
                }

                extractPromiseTypeArg(resolved.getReturnType()).map(responseType -> toProxyMethodInfo(dep,
                                                                                                      method,
                                                                                                      resolved,
                                                                                                      responseType))
                                     .onPresent(methods::add)
                                     .onEmpty(() -> reportNonPromiseDependencyMethod(dep, method, resolved));
            }

            for (var superType : iface.getInterfaces()) {
                if (superType instanceof DeclaredType dt && dt.asElement() instanceof TypeElement superInterface && visited.add(superInterface.getQualifiedName()
                                                                                                                                              .toString())) {
                    queue.addLast(superInterface);
                }
            }
        }

        return methods;
    }

    /// Override-chain identity: name + erased parameter types, both taken AFTER `asMemberOf`
    /// substitution so `put(T)` on a generic super and its override `put(String)` share one
    /// signature.
    private String methodSignature(ExecutableElement method, ExecutableType resolved) {
        var params = resolved.getParameterTypes()
                             .stream()
                             .map(t -> types.erasure(t)
                                            .toString())
                             .collect(Collectors.joining(","));

        return method.getSimpleName() + "(" + params + ")";
    }

    /// JLS 9.2: every interface implicitly declares abstract methods matching
    /// java.lang.Object's public methods; an explicit re-declaration (`String toString();`)
    /// is legal Java and is always satisfied by the generated record itself, so it is never
    /// a proxy candidate and never a #612 violation.
    private boolean isObjectLevelMethod(ExecutableElement method) {
        var name = method.getSimpleName().toString();
        var params = method.getParameters();

        if (params.isEmpty()) {
            return name.equals("toString") || name.equals("hashCode");
        }

        return params.size() == 1
               && name.equals("equals")
               && isJavaLangObject(params.getFirst().asType());
    }

    /// Type identity, not string spelling: a TYPE_USE annotation (`equals(@Nullable Object)`)
    /// rides along in `TypeMirror#toString`, so string comparison misclassifies the
    /// re-declaration. Erasure + `isSameType` keys on the type itself.
    private boolean isJavaLangObject(TypeMirror type) {
        var objectType = elements.getTypeElement("java.lang.Object").asType();

        return types.isSameType(types.erasure(type), objectType);
    }

    private ProxyMethodInfo toProxyMethodInfo(DependencyModel dep,
                                              ExecutableElement method,
                                              ExecutableType resolved,
                                              TypeRef responseType) {
        var names = method.getParameters();
        var resolvedTypes = resolved.getParameterTypes();
        var params = new ArrayList<ProxyParamInfo>(names.size());

        for (int i = 0; i < names.size(); i++) {
            params.add(new ProxyParamInfo(names.get(i).getSimpleName().toString(),
                                          TypeRef.of(resolvedTypes.get(i))));
        }

        var name = method.getSimpleName().toString();

        return new ProxyMethodInfo(name,
                                   responseType,
                                   List.copyOf(params),
                                   dep.parameterName() + "_" + capitalize(name) + "Request",
                                   receiverRecordName(dep, name, ProxyMethodInfo.takesCaller(params)));
    }

    /// The record the callee's factory (`<interface>Factory`, as for every slice) decodes a multi-parameter payload as:
    /// its wire record for a caller-taking method (#2157), its request record otherwise.
    private String receiverRecordName(DependencyModel dep, String methodName, boolean takesCaller) {
        return dep.interfaceQualifiedName()
             + "Factory." + capitalize(methodName) + (takesCaller
                                                      ? "WireRequest"
                                                      : "Request");
    }

    /// Writes the proxy record of `dep` at the writer's depth (inside the factory's `create` method).
    void generateLocalProxyRecord(SourceWriter out,
                                  DependencyModel dep,
                                  Map<String, List<ProxyMethodInfo>> proxyMethodsCache) {
        var methods = proxyMethodsCache.get(dep.interfaceQualifiedName());
        // Generate record with MethodHandle components (multi-param payload records are factory-level, see
        // generateProxyRequestRecords)
        var components = methods.stream().map(DependencyProxyGenerator::handleComponent).toList();

        out.line("record $L($C) implements $L {",
                 dep.localRecordName(),
                 Code.join(components, ", "),
                 dep.interfaceLocalName());
        out.indent();
        // Generate method implementations
        for (var method : methods) {
            generateProxyMethod(out, method);
        }

        out.outdent();
        out.line("}");
    }

    private static Code handleComponent(ProxyMethodInfo method) {
        return Code.of("MethodHandle<$T, $C> $LHandle", method.responseType(), handleRequestType(method), method.name());
    }

    /// The request type a handle of `method` is typed with: the [CallerRequest] of a caller-taking call, `Unit` for
    /// none, the parameter's own type for one, the factory-level request record otherwise.
    private static Code handleRequestType(ProxyMethodInfo method) {
        if (method.takesCaller()) {
            return Code.of("$T", CALLER_REQUEST);
        }

        if (method.hasNoParams()) {
            return Code.literal("Unit");
        }

        if (method.hasSingleParam()) {
            return Code.of("$T",
                           method.params().getFirst().type());
        }

        return Code.literal(method.requestRecordName());
    }

    private void generateProxyMethod(SourceWriter out, ProxyMethodInfo method) {
        out.blank();
        out.line("@Override");
        out.line("public Promise<$T> $L($C) {", method.responseType(), method.name(), paramList(method));
        out.indent();
        out.line("return $LHandle.invoke($C);", method.name(), invokeArgument(method));
        out.outdent();
        out.line("}");
    }

    private static Code paramList(ProxyMethodInfo method) {
        return Code.join(method.params().stream().map(p -> Code.of("$T $L", p.type(), p.name())).toList(),
                         ", ");
    }

    /// The argument the handle is invoked with: the payload, which for a [ProxyMethodInfo#takesCaller] call travels in a
    /// [CallerRequest] beside the caller's identity (#2157): taken from the `SecurityContext` argument exactly as the
    /// caller holds it (none when it is unauthenticated or absent).
    private static Code invokeArgument(ProxyMethodInfo method) {
        return method.takesCaller()
               ? callerRequest(method)
               : payload(method);
    }

    private static Code callerRequest(ProxyMethodInfo method) {
        // takesCaller() guarantees the parameter; were it absent, `callerIdentity(null)` is "no identity", never a grant.
        var contextParam = method.params()
                                 .stream()
                                 .filter(p -> p.type()
                                               .isSameAs(MethodModel.SECURITY_CONTEXT_TYPE))
                                 .map(ProxyParamInfo::name)
                                 .findFirst()
                                 .orElse("null");

        return Code.of("$T.callerRequest($C, $T.callerIdentity($L))",
                       CALLER_REQUEST,
                       payload(method),
                       SECURITY_CONTEXT,
                       contextParam);
    }

    private static Code payload(ProxyMethodInfo method) {
        var wire = method.wireParams();

        if (wire.isEmpty()) {
            return Code.literal("Unit.unit()");
        }

        if (wire.size() == 1) {
            return callArgument(wire.getFirst());
        }

        var argList = Code.join(wire.stream().map(DependencyProxyGenerator::callArgument).toList(),
                                ", ");
        // `new` is deliberate (owner ruling on #3019, 2026-11-10): the record is processor-synthesised and only wraps the call's parameters as they are, so it cannot fail.
        return Code.of("new $L($C)", method.requestRecordName(), argList);
    }

    /// The argument expression of an inter-slice call. A `RequestHeaders` argument that the caller passes as null is
    /// sent as empty headers instead of failing in the wire layer: absent headers and no headers are the same fact
    /// (#2879). Every other argument is passed through unchanged. The `RequestHeaders` test is a type identity, and
    /// the `isSameAs` predicate of [TypeRef] is that test.
    private static Code callArgument(ProxyParamInfo param) {
        return param.type()
                    .isSameAs(MethodModel.REQUEST_HEADERS_TYPE)
               ? Code.of("($L == null ? $T.empty() : $L)",
                         param.name(),
                         param.type(),
                         param.name())
               : Code.literal(param.name());
    }

    /// The erasure check is load-bearing (#612): without it, ANY generic return type yielded its
    /// first type argument, so `Result<T>` and `Option<T>` were silently treated as `Promise<T>`
    /// and generated a wrong-shaped proxy method, while non-generic returns vanished without a
    /// diagnostic. Now only a genuine Promise extracts; everything else reports (see
    /// [#reportNonPromiseDependencyMethod]).
    private Option<TypeRef> extractPromiseTypeArg(TypeMirror type) {
        if (type instanceof DeclaredType dt && dt.asElement() instanceof TypeElement typeElement && typeElement.getQualifiedName()
                                                                                                               .contentEquals(PROMISE_QUALIFIED_NAME)) {
            var typeArgs = dt.getTypeArguments();

            if (!typeArgs.isEmpty()) {
                return Option.some(TypeRef.of(typeArgs.getFirst()));
            }
        }

        return Option.none();
    }

    /// True when a dependency method's last parameter is the delivery context (#386 D5). Matched on
    /// the resolved parameter types so a generic super-interface substitution is seen correctly.
    private boolean takesMessageContext(ExecutableType resolved) {
        var params = resolved.getParameterTypes();

        return ! params.isEmpty() && MethodModel.MESSAGE_CONTEXT_TYPE.equals(types.erasure(params.getLast()).toString());
    }

    private void reportContextTakingDependencyMethod(DependencyModel dep, ExecutableElement method) {
        var declaringInterface = ((TypeElement) method.getEnclosingElement()).getQualifiedName().toString();

        processingEnv.getMessager()
                     .printMessage(Diagnostic.Kind.ERROR,
                                   MessageContextRule.dependencyMethodViolation(declaringInterface,
                                                                                method.getSimpleName().toString(),
                                                                                dep.interfaceQualifiedName()),
                                   method);
    }

    /// #612: silence was the failure mode — a non-Promise method vanished from the generated
    /// proxy (or, worse, a generic non-Promise one was misread as a Promise) and the caller found
    /// out at runtime. Same policy as codec tag collisions and unregistered resources: refuse
    /// loudly at compile time, anchored on the offending method element. #663 extends the gate to
    /// inherited methods: the message names the declaring interface (where the signature lives)
    /// and, when that differs from the dependency the slice factory takes, the inheriting
    /// dependency; the return type is reported after `asMemberOf` substitution.
    private void reportNonPromiseDependencyMethod(DependencyModel dep,
                                                  ExecutableElement method,
                                                  ExecutableType resolved) {
        var declaringInterface = ((TypeElement) method.getEnclosingElement()).getQualifiedName().toString();
        var inheritedNote = declaringInterface.equals(dep.interfaceQualifiedName())
                            ? ""
                            : " (inherited by dependency %s)".formatted(dep.interfaceQualifiedName());

        processingEnv.getMessager()
                     .printMessage(Diagnostic.Kind.ERROR,
                                   "Slice dependency method %s.%s returns %s; a slice dependency method must return Promise<T> — slice-to-slice calls are remote-capable, and local shapes (Result, Option, bare values) belong on a step or leaf%s".formatted(declaringInterface,
                                                                                                                                                                                                                                                               method.getSimpleName(),
                                                                                                                                                                                                                                                               resolved.getReturnType(),
                                                                                                                                                                                                                                                               inheritedNote),
                                   method);
    }

    /// The `methodHandle(...)` expression that creates the handle for `handle`'s method.
    Code generateMethodHandleCall(HandleInfo handle) {
        return Code.of("ctx.invoker().methodHandle($S, $S,\n" + CONTINUATION
                      + "new TypeToken<$C>() {},\n" + CONTINUATION
                      + "new TypeToken<$T>() {}).async()",
                       handle.dep().fullArtifact().or(() -> "UNRESOLVED"),
                       handle.method().name(),
                       handleRequestType(handle.method()),
                       handle.method().responseType());
    }
}
