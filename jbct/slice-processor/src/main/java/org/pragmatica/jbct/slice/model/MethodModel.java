// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.model;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;


public record MethodModel(String name,
                          TypeMirror returnType,
                          TypeMirror responseType,
                          List<MethodParameterInfo> parameters,
                          boolean deprecated,
                          List<ResourceQualifierModel> interceptors,
                          List<ReactiveMethodBinding> reactive,
                          Option<KeyExtractorInfo> keyExtractor,
                          Option<MethodParameterInfo> multiParamKeyParam) {
    public record MethodParameterInfo(String name, TypeMirror type, boolean isKey) {}

    /// Generic binding for any method-level @ResourceQualifier annotation that is NOT an interceptor.
    /// The category is derived from the resource type's simple name, lowercased and hyphenated.
    public record ReactiveMethodBinding(ResourceQualifierModel qualifier, String category) {}

    private static final Pattern METHOD_NAME_PATTERN = Pattern.compile("^[a-z][a-zA-Z0-9]*$");
    private static final String KEY_ANNOTATION = "org.pragmatica.aether.resource.aspect.Key";
    private static final String PROMISE_TYPE = "org.pragmatica.lang.Promise";

    private static final String RESOURCE_QUALIFIER_ANNOTATION = "org.pragmatica.aether.slice.annotation.ResourceQualifier";

    /// The second parameter of the D5 context-carrying subscriber shape (#386 durable-pubsub-spec).
    /// Matched by exact FQN: a same-named type from another package is an ordinary business
    /// parameter, not the envelope context.
    public static final String MESSAGE_CONTEXT_TYPE = "org.pragmatica.aether.slice.topic.MessageContext";
    private static final String SUBSCRIBER_TYPE = "org.pragmatica.aether.slice.Subscriber";
    private static final String SCHEDULED_TYPE = "org.pragmatica.aether.slice.Scheduled";
    private static final String STREAM_SUBSCRIBER_TYPE = "org.pragmatica.aether.slice.StreamSubscriber";
    private static final String PG_NOTIFICATION_SUBSCRIBER_TYPE = "org.pragmatica.aether.slice.PgNotificationSubscriber";

    private static final String CONFIGURATION_SECTION_TYPE = "org.pragmatica.aether.slice.annotation.ConfigurationSection";

    private static final String RATE_GUARD_TYPE = "org.pragmatica.aether.slice.RateGuard";
    public static final String PRINCIPAL_TYPE = "org.pragmatica.aether.http.handler.security.Principal";
    public static final String SECURITY_CONTEXT_TYPE = "org.pragmatica.aether.http.handler.security.SecurityContext";
    public static final String REQUEST_HEADERS_TYPE = "org.pragmatica.aether.http.handler.RequestHeaders";

    public MethodModel {
        interceptors = List.copyOf(interceptors);
        reactive = List.copyOf(reactive);
        parameters = List.copyOf(parameters);
    }

    public static Result<MethodModel> methodModel(ExecutableElement method, ProcessingEnvironment env) {
        var name = method.getSimpleName().toString();

        if (!METHOD_NAME_PATTERN.matcher(name).matches()) {
            return Causes.cause("Invalid slice method name '" + name
                               + "': must start with lowercase letter and contain only alphanumeric characters").result();
        }

        var returnType = method.getReturnType();

        return validatePromiseReturnType(returnType, name).flatMap(_ -> validateAndBuildModel(method,
                                                                                              env,
                                                                                              name,
                                                                                              returnType));
    }

    /// Check if this method has any interceptors.
    public boolean hasInterceptors() {
        return ! interceptors.isEmpty();
    }

    /// Check if this method has any reactive bindings of the given category.
    public boolean hasReactiveOfCategory(String category) {
        return reactive.stream()
                       .anyMatch(r -> r.category()
                                       .equals(category));
    }

    /// Get all reactive bindings of the given category.
    public List<ReactiveMethodBinding> reactiveOfCategory(String category) {
        return reactive.stream()
                       .filter(r -> r.category()
                                     .equals(category))
                       .toList();
    }

    /// Check if this method has any reactive bindings.
    public boolean hasAnyReactive() {
        return ! reactive.isEmpty();
    }

    /// Check if this method has any topic subscriptions.
    public boolean hasSubscriptions() {
        return hasReactiveOfCategory("subscription");
    }

    /// True when this subscription method declares the D5 context-carrying shape
    /// `Promise<Unit> handler(T event, MessageContext context)` rather than the default 1-arg shape.
    ///
    /// The runtime hands such a handler a `ContextualEvent` which the generated adapter unpacks, and
    /// the manifest marks it with `reactive.N.context = "message"`. Only legal on a topic declared
    /// `durability = "durable"` — an ephemeral dispatch carries no envelope, so the context would be
    /// a lie. That check needs the slice's `resources.toml` and therefore lives in the processor,
    /// not here.
    public boolean hasMessageContext() {
        return hasSubscriptions() && isContextualSubscription(parameters);
    }

    /// The event type a subscription method consumes is its first parameter in both the 1-arg and
    /// the 2-arg context-carrying shape — see [#payloadParameters].
    private static boolean isContextualSubscription(List<MethodParameterInfo> params) {
        return params.size() == 2 && MESSAGE_CONTEXT_TYPE.equals(params.get(1).type().toString());
    }

    /// Check if this method has any scheduled invocations.
    public boolean hasScheduled() {
        return hasReactiveOfCategory("scheduled");
    }

    /// Check if this method has any stream subscriptions.
    public boolean hasStreamSubscriptions() {
        return hasReactiveOfCategory("stream");
    }

    /// Check if this method has any PostgreSQL notification subscriptions.
    public boolean hasPgNotificationSubscriptions() {
        return hasReactiveOfCategory("pg-notification");
    }

    /// Check if this method has any config update subscriptions.
    public boolean hasConfigUpdateSubscriptions() {
        return hasReactiveOfCategory("config-update");
    }

    /// THE injected-parameter predicate (#2879): a parameter of one of these types is supplied by the generated route
    /// from the request that reached it, not bound from the request's path, query or body. Every question of the form
    /// "is this a business parameter?" is answered here, so a new injectable type is added in one place.
    public static boolean isInjectedParam(MethodParameterInfo param) {
        return isSecurityParam(param) || isRequestHeadersParam(param);
    }

    /// Check if a parameter is a security injection type (Principal or SecurityContext).
    public static boolean isSecurityParam(MethodParameterInfo param) {
        var typeName = param.type().toString();

        return typeName.equals(PRINCIPAL_TYPE) || typeName.equals(SECURITY_CONTEXT_TYPE);
    }

    /// Check if parameter is Principal type.
    public static boolean isPrincipalParam(MethodParameterInfo param) {
        return param.type()
                    .toString()
                    .equals(PRINCIPAL_TYPE);
    }

    /// Check if parameter is SecurityContext type.
    public static boolean isSecurityContextParam(MethodParameterInfo param) {
        return param.type()
                    .toString()
                    .equals(SECURITY_CONTEXT_TYPE);
    }

    /// Check if parameter is RequestHeaders type.
    public static boolean isRequestHeadersParam(MethodParameterInfo param) {
        return param.type()
                    .toString()
                    .equals(REQUEST_HEADERS_TYPE);
    }

    /// Check if this method has any security injection parameters (Principal or SecurityContext).
    public boolean hasSecurityParams() {
        return parameters.stream()
                         .anyMatch(MethodModel::isSecurityParam);
    }

    /// Check if this method takes RequestHeaders.
    public boolean hasRequestHeaders() {
        return parameters.stream()
                         .anyMatch(MethodModel::isRequestHeadersParam);
    }

    /// Check if this method has any injected parameter (see [#isInjectedParam]).
    public boolean hasInjectedParams() {
        return parameters.stream()
                         .anyMatch(MethodModel::isInjectedParam);
    }

    /// #2157: a method taking a `SecurityContext` is called on its caller's behalf. Across slices its security
    /// parameters are not part of the payload: the caller's identity travels beside it on the invoke message, and the
    /// generated method hands it to these parameters. A method taking only a `Principal` keeps it in the payload.
    public boolean takesCaller() {
        return parameters.stream()
                         .anyMatch(MethodModel::isSecurityContextParam);
    }

    /// The parameters an inter-slice call encodes as its payload: every parameter but the security ones of a method
    /// that [#takesCaller], every parameter otherwise.
    public List<MethodParameterInfo> wireParameters() {
        return takesCaller()
               ? parameters.stream()
                           .filter(p -> !isSecurityParam(p))
                           .toList()
               : parameters;
    }

    /// Get only the business parameters (excluding every injected parameter).
    public List<MethodParameterInfo> businessParameters() {
        return parameters.stream()
                         .filter(p -> !isInjectedParam(p))
                         .toList();
    }

    /// Returns the business parameter type for single-business-param methods.
    /// Used by RouteSourceGenerator when security params are present.
    /// The exactly-one-business-parameter rule is enforced at model-build time by
    /// [#validateBusinessParamCount] with a located diagnostic, so reaching this guard
    /// with a different count indicates an internal invariant breach.
    public TypeMirror businessParameterType() {
        var biz = businessParameters();

        if (biz.size() == 1) {
            return biz.getFirst()
                      .type();
        }

        throw new IllegalStateException("businessParameterType() requires exactly one business parameter on '" + name
                                       + "' but found " + biz.size()
                                       + " (an injecting slice method must take a single request record)");
    }

    /// Returns true if the method parameter is List<T> (batch stream consumer).
    public boolean isBatchStreamConsumer() {
        if (!hasStreamSubscriptions() || parameters.size() != 1) {
            return false;
        }

        var paramType = parameters.getFirst().type();

        return paramType instanceof DeclaredType dt && dt.asElement()
                                                         .toString()
                                                         .equals("java.util.List");
    }

    /// Extract the stream event type from consumer method parameter.
    /// For single: parameter type T.
    /// For batch: element type T from List<T>.
    public Option<String> streamConsumerEventType() {
        return streamConsumerEvent().filter(_ -> takesDeclaredType())
                                  .map(TypeMirror::toString);
    }

    private boolean takesDeclaredType() {
        return parameters.getFirst()
                         .type() instanceof DeclaredType;
    }

    /// The event type as declared, an array included. A primitive does not compile: the generated factory names the event
    /// type as a type argument.
    public Option<TypeMirror> streamConsumerEvent() {
        if (!hasStreamSubscriptions() || parameters.size() != 1) {
            return Option.none();
        }

        var paramType = parameters.getFirst().type();

        return Option.some(isEventList(paramType)
                           ? ((DeclaredType) paramType).getTypeArguments().getFirst()
                           : paramType);
    }

    private static boolean isEventList(TypeMirror type) {
        return type instanceof DeclaredType dt
               && dt.asElement()
                    .toString()
                    .equals("java.util.List")
               && !dt.getTypeArguments()
                     .isEmpty();
    }

    /// The parameters that carry this method's payload.
    ///
    /// For the D5 context-carrying subscription shape the trailing `MessageContext` is injected by
    /// the dispatcher out of the delivery envelope rather than carried in the request, so it is not
    /// a payload parameter. Stating that once here is what keeps every generation site that asks
    /// "how many parameters?" — request-record synthesis, codec registration, `Topic<T>` payload
    /// matching — seeing the event type alone, exactly as it does for the 1-arg shape. Only the
    /// adapter needs to know about the context, and it asks [#hasMessageContext] directly.
    public List<MethodParameterInfo> payloadParameters() {
        return hasMessageContext()
               ? List.of(parameters.getFirst())
               : parameters;
    }

    /// Returns true if this method has zero payload parameters.
    public boolean hasNoParams() {
        return payloadParameters().isEmpty();
    }

    /// Returns true if this method has exactly one payload parameter.
    public boolean hasSingleParam() {
        return payloadParameters().size() == 1;
    }

    /// Returns true if this method has more than one payload parameter.
    public boolean hasMultipleParams() {
        return payloadParameters().size() > 1;
    }

    /// Returns the single parameter type (for backwards compatibility with single-param methods).
    /// For 0-param methods returns "org.pragmatica.lang.Unit".
    /// For multi-param methods, this should not be called — use parameters() instead.
    public String effectiveRequestType() {
        if (hasNoParams()) {
            return "org.pragmatica.lang.Unit";
        }

        if (hasSingleParam()) {
            return parameters.getFirst()
                             .type()
                             .toString();
        }

        throw new IllegalStateException("effectiveRequestType() called on multi-param method: " + name);
    }

    /// Returns the parameter type for single-param methods.
    /// Used by RouteSourceGenerator for route generation.
    public TypeMirror parameterType() {
        if (hasSingleParam()) {
            return parameters.getFirst()
                             .type();
        }

        throw new IllegalStateException("parameterType() called on method with " + parameters.size()
                                       + " params: " + name);
    }

    /// Returns the parameter name for single-param methods.
    /// Used by RouteSourceGenerator for route generation.
    public String parameterName() {
        if (hasSingleParam()) {
            return parameters.getFirst()
                             .name();
        }

        throw new IllegalStateException("parameterName() called on method with " + parameters.size()
                                       + " params: " + name);
    }

    /// One field of a record type — name and erased type string.
    public record RecordComponent(String name, String typeName) {}

    /// Extracts the record components (name + type) of a TypeMirror in declaration order.
    /// Returns an empty list when the TypeMirror is not a record.
    /// Used by RouteSourceGenerator to merge path/query params with body record fields.
    public static List<RecordComponent> recordComponents(TypeMirror type) {
        if (! (type instanceof DeclaredType dt)) {
            return List.of();
        }

        var element = dt.asElement();

        if (element.getKind() != ElementKind.RECORD) {
            return List.of();
        }

        return ((TypeElement) element).getRecordComponents()
                                      .stream()
                                      .map(rc -> new RecordComponent(rc.getSimpleName().toString(),
                                                                     rc.asType().toString()))
                                      .toList();
    }

    private static Result<MethodModel> validateAndBuildModel(ExecutableElement method,
                                                             ProcessingEnvironment env,
                                                             String name,
                                                             TypeMirror returnType) {
        var responseType = extractPromiseTypeArg(returnType);
        var params = method.getParameters();
        var deprecated = method.getAnnotation(Deprecated.class) != null;
        var methodAnnotations = extractMethodAnnotations(method, env);
        var methodInterceptors = methodAnnotations.interceptors();
        var methodReactive = methodAnnotations.reactive();
        var paramInfos = buildParameterInfos(params, env);
        // Validate subscription methods
        var subscriptionBindings = methodReactive.stream()
                                                 .filter(r -> r.category()
                                                               .equals("subscription"))
                                                 .map(ReactiveMethodBinding::qualifier)
                                                 .toList();
        var subscriptionValidation = validateSubscriptions(subscriptionBindings, paramInfos, name, returnType);

        if (subscriptionValidation.isFailure()) {
            return subscriptionValidation.flatMap(_ -> Result.success(null));  // propagate error
        }
        // Validate scheduled methods
        var scheduledBindings = methodReactive.stream()
                                              .filter(r -> r.category()
                                                            .equals("scheduled"))
                                              .map(ReactiveMethodBinding::qualifier)
                                              .toList();
        var scheduledValidation = validateScheduled(scheduledBindings, paramInfos, name, returnType);

        if (scheduledValidation.isFailure()) {
            return scheduledValidation.flatMap(_ -> Result.success(null));  // propagate error
        }
        // Validate stream subscription methods
        var streamBindings = methodReactive.stream()
                                           .filter(r -> r.category()
                                                         .equals("stream"))
                                           .map(ReactiveMethodBinding::qualifier)
                                           .toList();
        var streamSubValidation = validateStreamSubscriptions(streamBindings, paramInfos, name, returnType);

        if (streamSubValidation.isFailure()) {
            return streamSubValidation.flatMap(_ -> Result.success(null));  // propagate error
        }
        // Validate pg-notification subscription methods
        var pgNotifBindings = methodReactive.stream()
                                            .filter(r -> r.category()
                                                          .equals("pg-notification"))
                                            .map(ReactiveMethodBinding::qualifier)
                                            .toList();
        var pgNotifValidation = validatePgNotificationSubscriptions(pgNotifBindings, paramInfos, name, returnType);

        if (pgNotifValidation.isFailure()) {
            return pgNotifValidation.flatMap(_ -> Result.success(null));  // propagate error
        }
        // Validate config update subscription methods
        var configBindings = methodReactive.stream()
                                           .filter(r -> r.category()
                                                         .equals("config-update"))
                                           .map(ReactiveMethodBinding::qualifier)
                                           .toList();
        var configUpdateValidation = validateConfigUpdateSubscriptions(configBindings, paramInfos, name, returnType);

        if (configUpdateValidation.isFailure()) {
            return configUpdateValidation.flatMap(_ -> Result.success(null));  // propagate error
        }

        return validateBusinessParamCount(method, paramInfos, name).flatMap(_ -> validateKeyAnnotations(paramInfos, name))
                                         .flatMap(_ -> resolveKeyInfo(paramInfos, methodInterceptors, name))
                                         .map(keyResult -> new MethodModel(name,
                                                                           returnType,
                                                                           responseType,
                                                                           paramInfos,
                                                                           deprecated,
                                                                           methodInterceptors,
                                                                           methodReactive,
                                                                           keyResult.keyExtractor(),
                                                                           keyResult.multiParamKeyParam()));
    }

    private record KeyResolution(Option<KeyExtractorInfo> keyExtractor,
                                 Option<MethodParameterInfo> multiParamKeyParam) {}

    private static List<MethodParameterInfo> buildParameterInfos(List<? extends javax.lang.model.element.VariableElement> params,
                                                                 ProcessingEnvironment env) {
        var result = new ArrayList<MethodParameterInfo>();

        for (var param : params) {
            var isKey = hasKeyAnnotationOnParam(param);

            result.add(new MethodParameterInfo(param.getSimpleName().toString(),
                                               param.asType(),
                                               isKey));
        }

        return result;
    }

    private static boolean hasKeyAnnotationOnParam(javax.lang.model.element.VariableElement param) {
        return param.getAnnotationMirrors()
                    .stream()
                    .anyMatch(mirror -> isAnnotationType(mirror, KEY_ANNOTATION));
    }

    /// Enforces the exactly-one-request-record rule for injecting methods.
    /// A method that injects Principal/SecurityContext/RequestHeaders may carry at most one business
    /// parameter (the request record) so the route generator can bind a single value.
    /// Non-security methods keep full multi-parameter support (a request record is
    /// synthesized for them). Attributed to the owning slice + method for a located
    /// compile diagnostic rather than a later `businessParameterType()` crash.
    private static Result<Unit> validateBusinessParamCount(ExecutableElement method,
                                                           List<MethodParameterInfo> paramInfos,
                                                           String methodName) {
        var injectedCount = paramInfos.stream().filter(MethodModel::isInjectedParam).count();

        if (injectedCount == 0) {
            return Result.unitResult();
        }

        var businessCount = paramInfos.stream().filter(p -> !isInjectedParam(p)).count();

        if (businessCount <= 1) {
            return Result.unitResult();
        }

        var sliceName = method.getEnclosingElement().getSimpleName().toString();

        return Causes.cause("A slice method takes exactly one request record; found " + businessCount
                           + " business parameters on " + sliceName
                           + "." + methodName
                           + " (which also injects Principal/SecurityContext/RequestHeaders). Group the business parameters"
                           + " into a single request record.").result();
    }

    private static Result<Unit> validateKeyAnnotations(List<MethodParameterInfo> paramInfos, String methodName) {
        var keyCount = paramInfos.stream().filter(MethodParameterInfo::isKey).count();

        if (keyCount > 1) {
            return Causes.cause("Multiple @Key annotations found on method '" + methodName
                               + "'. Only one @Key is allowed per method.").result();
        }

        return Result.unitResult();
    }

    private static Result<KeyResolution> resolveKeyInfo(List<MethodParameterInfo> paramInfos,
                                                        List<ResourceQualifierModel> interceptors,
                                                        String methodName) {
        if (interceptors.isEmpty()) {
            return Result.success(new KeyResolution(Option.none(), Option.none()));
        }

        if (paramInfos.isEmpty()) {
            return Result.success(new KeyResolution(Option.none(), Option.none()));
        }

        if (paramInfos.size() == 1) {
            var param = paramInfos.getFirst();

            if (param.isKey()) {
                return Result.success(new KeyResolution(Option.none(), Option.none()));
            }

            return extractKeyInfoFromRecord(param.type(), interceptors).map(keyInfo -> new KeyResolution(keyInfo,
                                                                                                         Option.none()));
        }
        // Multi-param: check for @Key on parameter
        var keyParam = paramInfos.stream().filter(MethodParameterInfo::isKey).findFirst();

        if (keyParam.isPresent()) {
            return Result.success(new KeyResolution(Option.none(),
                                                    Option.some(keyParam.get())));
        }

        return Result.success(new KeyResolution(Option.none(), Option.none()));
    }

    private static Result<Unit> validatePromiseReturnType(TypeMirror returnType, String methodName) {
        if (! (returnType instanceof DeclaredType dt)) {
            return Causes.cause("Slice method '" + methodName + "' must return Promise<T>, found: " + returnType).result();
        }

        var typeElement = dt.asElement();

        if (! (typeElement instanceof TypeElement te)) {
            return Causes.cause("Slice method '" + methodName + "' must return Promise<T>, found: " + returnType).result();
        }

        var qualifiedName = te.getQualifiedName().toString();

        if (!qualifiedName.equals(PROMISE_TYPE)) {
            return Causes.cause("Slice method '" + methodName + "' must return Promise<T>, found: " + qualifiedName).result();
        }

        if (dt.getTypeArguments().isEmpty()) {
            return Causes.cause("Slice method '" + methodName
                               + "' must return Promise<T> with type argument, found raw Promise").result();
        }

        return Result.unitResult();
    }

    record MethodAnnotations(List<ResourceQualifierModel> interceptors, List<ReactiveMethodBinding> reactive) {}

    /// Check if a MethodAnnotations result has any reactive annotations.
    static boolean hasReactiveAnnotations(MethodAnnotations annotations) {
        return ! annotations.reactive()
                            .isEmpty();
    }

    /// Extract method-level annotations with @ResourceQualifier meta-annotation.
    /// Splits them into interceptors and reactive bindings based on resource type.
    static MethodAnnotations extractMethodAnnotations(ExecutableElement method, ProcessingEnvironment env) {
        var interceptors = new ArrayList<ResourceQualifierModel>();
        var reactive = new ArrayList<ReactiveMethodBinding>();

        for (var annotation : method.getAnnotationMirrors()) {
            ResourceQualifierModel.fromAnnotationMirror(annotation, env).onPresent(model -> classifyAnnotation(model,
                                                                                                               interceptors,
                                                                                                               reactive));
        }

        return new MethodAnnotations(interceptors, reactive);
    }

    private static void classifyAnnotation(ResourceQualifierModel model,
                                           List<ResourceQualifierModel> interceptors,
                                           List<ReactiveMethodBinding> reactive) {
        var resourceType = model.resourceType().toString();
        var category = reactiveCategory(resourceType);

        if (category != null) {
            reactive.add(new ReactiveMethodBinding(model, category));
        } else {
            interceptors.add(model);
        }
    }

    private static String reactiveCategory(String resourceType) {
        return switch (resourceType) {
            case SUBSCRIBER_TYPE -> "subscription";
            case SCHEDULED_TYPE -> "scheduled";
            case STREAM_SUBSCRIBER_TYPE -> "stream";
            case PG_NOTIFICATION_SUBSCRIBER_TYPE -> "pg-notification";
            case CONFIGURATION_SECTION_TYPE -> "config-update";
            case RATE_GUARD_TYPE -> "rate-guard";
            default -> null;  // Not reactive — it's an interceptor
        };
    }

    private static Result<Unit> validateSubscriptions(List<ResourceQualifierModel> subscriptions,
                                                      List<MethodParameterInfo> params,
                                                      String methodName,
                                                      TypeMirror returnType) {
        if (subscriptions.isEmpty()) {
            return Result.unitResult();
        }
        // Subscription methods take the message type alone, or the message type plus a MessageContext
        if (params.size() != 1 && !isContextualSubscription(params)) {
            return Causes.cause("Subscription method '" + methodName
                               + "' must have exactly one parameter (the message type), or two whose second is " + MESSAGE_CONTEXT_TYPE
                               + ", found: " + params.size()).result();
        }
        // Return type must be Promise<Unit>
        if (returnType instanceof DeclaredType dt && !dt.getTypeArguments().isEmpty()) {
            var typeArg = dt.getTypeArguments().getFirst().toString();

            if (!"org.pragmatica.lang.Unit".equals(typeArg)) {
                return Causes.cause("Subscription method '" + methodName
                                   + "' must return Promise<Unit>, found: Promise<" + typeArg
                                   + ">").result();
            }
        }

        return Result.unitResult();
    }

    private static Result<Unit> validateScheduled(List<ResourceQualifierModel> scheduled,
                                                  List<MethodParameterInfo> params,
                                                  String methodName,
                                                  TypeMirror returnType) {
        if (scheduled.isEmpty()) {
            return Result.unitResult();
        }
        // Scheduled methods must have zero parameters
        if (!params.isEmpty()) {
            return Causes.cause("Scheduled method '" + methodName
                               + "' must have zero parameters, found: " + params.size()).result();
        }
        // Return type must be Promise<Unit>
        if (returnType instanceof DeclaredType dt && !dt.getTypeArguments().isEmpty()) {
            var typeArg = dt.getTypeArguments().getFirst().toString();

            if (!"org.pragmatica.lang.Unit".equals(typeArg)) {
                return Causes.cause("Scheduled method '" + methodName
                                   + "' must return Promise<Unit>, found: Promise<" + typeArg
                                   + ">").result();
            }
        }

        return Result.unitResult();
    }

    private static Result<Unit> validateStreamSubscriptions(List<ResourceQualifierModel> streamSubscriptions,
                                                            List<MethodParameterInfo> params,
                                                            String methodName,
                                                            TypeMirror returnType) {
        if (streamSubscriptions.isEmpty()) {
            return Result.unitResult();
        }
        // Stream subscription methods must have exactly one parameter (T or List<T>)
        if (params.size() != 1) {
            return Causes.cause("Stream subscription method '" + methodName
                               + "' must have exactly one parameter (the event type or List<event type>), found: " + params.size()).result();
        }
        // Return type must be Promise<Unit>
        if (returnType instanceof DeclaredType dt && !dt.getTypeArguments().isEmpty()) {
            var typeArg = dt.getTypeArguments().getFirst().toString();

            if (!"org.pragmatica.lang.Unit".equals(typeArg)) {
                return Causes.cause("Stream subscription method '" + methodName
                                   + "' must return Promise<Unit>, found: Promise<" + typeArg
                                   + ">").result();
            }
        }

        return Result.unitResult();
    }

    private static Result<Unit> validatePgNotificationSubscriptions(List<ResourceQualifierModel> pgNotificationSubscriptions,
                                                                    List<MethodParameterInfo> params,
                                                                    String methodName,
                                                                    TypeMirror returnType) {
        if (pgNotificationSubscriptions.isEmpty()) {
            return Result.unitResult();
        }
        // PG notification subscription methods must have exactly one parameter (PgNotification)
        if (params.size() != 1) {
            return Causes.cause("PG notification subscription method '" + methodName
                               + "' must have exactly one parameter (PgNotification), found: " + params.size()).result();
        }
        // Parameter type must be PgNotification
        var paramType = params.getFirst().type().toString();

        if (!"org.pragmatica.aether.slice.PgNotification".equals(paramType)) {
            return Causes.cause("PG notification subscription method '" + methodName
                               + "' parameter must be PgNotification, found: " + paramType).result();
        }
        // Return type must be Promise<Unit>
        if (returnType instanceof DeclaredType dt && !dt.getTypeArguments().isEmpty()) {
            var typeArg = dt.getTypeArguments().getFirst().toString();

            if (!"org.pragmatica.lang.Unit".equals(typeArg)) {
                return Causes.cause("PG notification subscription method '" + methodName
                                   + "' must return Promise<Unit>, found: Promise<" + typeArg
                                   + ">").result();
            }
        }

        return Result.unitResult();
    }

    private static Result<Unit> validateConfigUpdateSubscriptions(List<ResourceQualifierModel> configUpdateSubscriptions,
                                                                  List<MethodParameterInfo> params,
                                                                  String methodName,
                                                                  TypeMirror returnType) {
        if (configUpdateSubscriptions.isEmpty()) {
            return Result.unitResult();
        }
        // Config update methods must have exactly one parameter (the config record type)
        if (params.size() != 1) {
            return Causes.cause("Config update method '" + methodName
                               + "' must have exactly one parameter (the config record type), found: " + params.size()).result();
        }
        // Return type must be Promise<Unit>
        if (returnType instanceof DeclaredType dt && !dt.getTypeArguments().isEmpty()) {
            var typeArg = dt.getTypeArguments().getFirst().toString();

            if (!"org.pragmatica.lang.Unit".equals(typeArg)) {
                return Causes.cause("Config update method '" + methodName
                                   + "' must return Promise<Unit>, found: Promise<" + typeArg
                                   + ">").result();
            }
        }

        return Result.unitResult();
    }

    /// Extract @Key info from the method parameter record, but only if interceptors are present.
    /// If no interceptors, keyExtractor is always none.
    /// Key extractors are only generated from explicit @Key annotations on record components.
    /// Component resolution is shared with `@PartitionKey` — see [AnnotatedComponent].
    private static Result<Option<KeyExtractorInfo>> extractKeyInfoFromRecord(TypeMirror paramType,
                                                                             List<ResourceQualifierModel> interceptors) {
        if (interceptors.isEmpty()) {
            return Result.success(Option.none());
        }

        return AnnotatedComponent.annotatedComponent(paramType, KEY_ANNOTATION).flatMap(MethodModel::toKeyExtractor);
    }

    private static Result<Option<KeyExtractorInfo>> toKeyExtractor(Option<AnnotatedComponent> keyComponent) {
        return keyComponent.map(MethodModel::keyExtractorFor)
                           .or(() -> Result.success(Option.none()));
    }

    private static Result<Option<KeyExtractorInfo>> keyExtractorFor(AnnotatedComponent keyComponent) {
        return KeyExtractorInfo.single(keyComponent.componentTypeName(),
                                       keyComponent.componentName(),
                                       keyComponent.ownerQualifiedName())
                               .map(Option::some);
    }

    private static boolean isAnnotationType(AnnotationMirror mirror, String annotationName) {
        var annotationType = mirror.getAnnotationType().asElement();

        return annotationType instanceof TypeElement te && te.getQualifiedName()
                                                             .toString()
                                                             .equals(annotationName);
    }

    private static TypeMirror extractPromiseTypeArg(TypeMirror returnType) {
        if (returnType instanceof DeclaredType dt) {
            var typeArgs = dt.getTypeArguments();

            if (!typeArgs.isEmpty()) {
                return typeArgs.getFirst();
            }
        }

        return returnType;
    }
}
