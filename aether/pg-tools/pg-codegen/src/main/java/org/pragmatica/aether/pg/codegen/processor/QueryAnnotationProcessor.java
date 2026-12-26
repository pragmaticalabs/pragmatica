// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.pg.codegen.processor;

import org.pragmatica.aether.pg.codegen.BatchedAllRenderer;
import org.pragmatica.aether.pg.codegen.NamingConvention;
import org.pragmatica.aether.pg.codegen.TypeMapper;
import org.pragmatica.aether.pg.codegen.annotation.Jsonb;
import org.pragmatica.aether.pg.codegen.annotation.Query;
import org.pragmatica.aether.pg.codegen.annotation.Table;
import org.pragmatica.aether.pg.parser.PostgresParser;
import org.pragmatica.aether.pg.parser.PostgresParser.CstNode;
import org.pragmatica.aether.pg.parser.transform.CstNavigator;
import org.pragmatica.aether.pg.schema.model.BuiltinTypes;
import org.pragmatica.aether.pg.schema.model.PgType;
import org.pragmatica.aether.pg.schema.model.Schema;
import org.pragmatica.aether.pg.schema.validator.OutputNullability;
import org.pragmatica.aether.pg.schema.validator.QueryValidator;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.annotation.processing.SupportedOptions;
import javax.annotation.processing.SupportedSourceVersion;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.MirroredTypeException;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/// Main annotation processor for PostgreSQL persistence interfaces.
///
/// Processes interfaces annotated with `@PgSql` (or any annotation carrying
/// `@ResourceQualifier(type = PgSqlConnector.class)`) and generates
/// `{Interface}Factory` implementation classes with:
/// - Compile-time SQL validation against migration-derived schema
/// - Named parameter rewriting to positional `$N`
/// - Auto-generated CRUD SQL from method names
/// - Row mapper code using `Result.all()` composition
///
/// Activation is TYPE-driven, not method-driven: the processor claims all annotations
/// (`@SupportedAnnotationTypes("*")`) and, per root interface, {@link #shouldProcess} triggers on the
/// interface-level `@PgSql` qualifier (or any annotation meta-annotated with
/// `@ResourceQualifier(type = PgSqlConnector.class)`) — independent of whether any method carries `@Query`.
@Contract
@SupportedAnnotationTypes("*")
@SupportedOptions({"pg.lint.severity", "pg.lint.disabled"})
@SupportedSourceVersion(SourceVersion.RELEASE_25)
public class QueryAnnotationProcessor extends AbstractProcessor {
    /// Fully-qualified name of the built-in `@PgSql` annotation.
    private static final String PG_SQL_ANNOTATION = "org.pragmatica.aether.resource.db.PgSql";

    /// Fully-qualified name of the `@ResourceQualifier` meta-annotation.
    private static final String RESOURCE_QUALIFIER_ANNOTATION =
        "org.pragmatica.aether.slice.annotation.ResourceQualifier";

    /// Canonical name (source form) of `PgSqlConnector` — used to recognize qualifiers tied to
    /// PostgreSQL data sources. Kept as a string so that the processor does not require
    /// the resource-api classes to be on its own classpath at annotation-processor discovery
    /// time.
    private static final String PG_SQL_CONNECTOR_TYPE =
        "org.pragmatica.aether.resource.db.PgSqlConnector";
    private SchemaLoader schemaLoader;
    private LintRunner.LintOptions lintOptions;
    private final Set<String> migrationsLinted = new java.util.HashSet<>();
    private final PostgresParser sqlParser = PostgresParser.create();
    private final Map<String, Result<CstNode>> sqlParseCache = new HashMap<>();
    /// The `@Jsonb` codecs of the interface being processed.
    private JsonbCodecs jsonbCodecs;
    /// Record components mapped as JSON documents (marked or inferred). Kept for the whole compilation: a component is
    /// skipped by the import collector only, and one that another interface does not map as a document fails that
    /// interface anyway.
    private final Set<Element> documentElements = new HashSet<>();
    /// A failure already reported to the messager.
    private static final org.pragmatica.lang.Cause REPORTED = org.pragmatica.lang.utils.Causes.cause("reported");
    private static final String OPTION_TYPE = "org.pragmatica.lang.Option";

    @Override public synchronized void init(ProcessingEnvironment processingEnv) {
        super.init(processingEnv);
        this.schemaLoader = new SchemaLoader(processingEnv);
        this.lintOptions = LintRunner.OptionsReader.from(processingEnv.getOptions());
    }

    @Override public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        if ( roundEnv.processingOver()) {
            schemaLoader.recordInputs()
                        .onFailure(cause -> processingEnv.getMessager()
                                                         .printMessage(Diagnostic.Kind.ERROR, cause.message()));
        return false;}
        generateJsonbConverters(roundEnv);
        var processed = new java.util.HashSet<String>();
        for ( var element : roundEnv.getRootElements()) {
            if ( element.getKind() != ElementKind.INTERFACE) {
                continue;
            }
            var interfaceElement = (TypeElement) element;
            if ( !shouldProcess(interfaceElement)) {
                continue;
            }
            var fqn = interfaceElement.getQualifiedName().toString();
            if ( processed.add(fqn)) {
                processInterface(interfaceElement);
            }
        }
        return false;
    }

    /// A converter for every record or enum declared `@Jsonb` (#2392), whatever else the compilation holds: the marker
    /// on the type, unlike the interface-driven factory, needs no `@PgSql` interface.
    private void generateJsonbConverters(RoundEnvironment roundEnv) {
        var converters = new JsonbConverters(processingEnv);
        for ( var element : roundEnv.getElementsAnnotatedWith(Jsonb.class)) {
            if ( element.getKind() == ElementKind.RECORD || element.getKind() == ElementKind.ENUM) {
                var type = (TypeElement) element;
                converters.generate(type)
                          .onFailure(cause -> error(ProcessorError.jsonbTypeUnsupported(type.getQualifiedName().toString(),
                                                                                       cause.message()),
                                                    type));
            }
        }
    }

    /// Returns true if the given interface should be picked up by the processor.
    ///
    /// An interface is eligible when it carries:
    ///   - `@PgSql` directly, OR
    ///   - a user-defined annotation whose own type is meta-annotated with
    ///     `@ResourceQualifier(type = PgSqlConnector.class, ...)` (e.g. `@AnalyticsPgSql`).
    private boolean shouldProcess(TypeElement interfaceElement) {
        for ( var annotationMirror : interfaceElement.getAnnotationMirrors()) {
            var annotationTypeName = annotationMirror.getAnnotationType()
                                                     .asElement()
                                                     .toString();
            if ( PG_SQL_ANNOTATION.equals(annotationTypeName)) {
                return true;
            }
            if ( hasPgSqlResourceQualifier(annotationMirror)) {
                return true;
            }
        }
        return false;
    }

    /// Checks whether the given annotation carries a `@ResourceQualifier` meta-annotation whose
    /// `type()` attribute points at `PgSqlConnector`.
    private boolean hasPgSqlResourceQualifier(javax.lang.model.element.AnnotationMirror annotationMirror) {
        var annotationType = annotationMirror.getAnnotationType()
                                             .asElement();
        for ( var meta : annotationType.getAnnotationMirrors()) {
            var metaTypeName = meta.getAnnotationType()
                                   .asElement()
                                   .toString();
            if ( !RESOURCE_QUALIFIER_ANNOTATION.equals(metaTypeName)) {
                continue;
            }
            var elementValues = processingEnv.getElementUtils()
                                             .getElementValuesWithDefaults(meta);
            for ( var entry : elementValues.entrySet()) {
                if ( !"type".equals(entry.getKey().getSimpleName().toString())) {
                    continue;
                }
                var value = entry.getValue().getValue();
                if ( value instanceof javax.lang.model.type.TypeMirror tm
                     && PG_SQL_CONNECTOR_TYPE.equals(tm.toString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void processInterface(TypeElement interfaceElement) {
        var packageName = extractPackageName(interfaceElement);
        var interfaceName = interfaceElement.getSimpleName().toString();
        var configPath = extractConfigPath(interfaceElement);
        var schemaOpt = schemaLoader.loadSchema(configPath);
        if ( schemaOpt.isEmpty()) {
        note("No schema available for validation; generating factory without validation", interfaceElement);}
        runMigrationLintOnce(configPath);
        note("Generating " + interfaceName + "Factory", interfaceElement);
        jsonbCodecs = new JsonbCodecs(processingEnv, packageName, interfaceName);
        var methods = analyzeMethods(interfaceElement, schemaOpt);
        jsonbCodecs.write(interfaceElement)
                   .onFailure(cause -> error(cause.message(), interfaceElement));
        var additionalImports = collectImports(interfaceElement, methods);
        var source = FactoryGenerator.generate(packageName,
                                               interfaceName,
                                               methods,
                                               additionalImports,
                                               jsonbCodecs.fields(),
                                               jsonbCodecs.holderName());
        writeSourceFile(packageName.isEmpty()
                        ? interfaceName + "Factory"
                        : packageName + "." + interfaceName + "Factory",
                        source,
                        interfaceElement);
    }

    private List<FactoryGenerator.MethodInfo> analyzeMethods(TypeElement interfaceElement, Option<Schema> schemaOpt) {
        var methods = new ArrayList<FactoryGenerator.MethodInfo>();
        for ( var enclosed : interfaceElement.getEnclosedElements()) {
            if ( enclosed.getKind() != ElementKind.METHOD) {
            continue;}
            var execElement = (ExecutableElement) enclosed;
            var methodInfo = analyzeGuarded(execElement, schemaOpt, interfaceElement);
            if ( methodInfo != null) {
            methods.add(methodInfo);}
        }
        return methods;
    }

    /// The processor boundary: a failure inside the analysis of one method (for instance a parse-tree extractor that
    /// throws on a shape it does not model) must not escape as an uncaught processor crash naming only a grammar
    /// rule. It becomes a build error naming the method and its SQL.
    @SuppressWarnings("JBCT-EX-01")
    private FactoryGenerator.MethodInfo analyzeGuarded(
    ExecutableElement execElement,
    Option<Schema> schemaOpt,
    TypeElement interfaceElement) {
        try {
            return analyzeMethod(execElement, schemaOpt, interfaceElement);
        } catch (RuntimeException failure) {
            error(ProcessorError.analysisFailed(execElement.getSimpleName().toString(),
                                                declaredSql(execElement),
                                                String.valueOf(failure.getMessage())),
                  execElement);
            return null;
        }
    }

    private static String declaredSql(ExecutableElement execElement) {
        var query = execElement.getAnnotation(Query.class);
        return query == null
               ? "(generated CRUD statement)"
               : query.value();
    }

    FactoryGenerator.MethodInfo analyzeMethod(
    ExecutableElement execElement,
    Option<Schema> schemaOpt,
    TypeElement interfaceElement) {
        var methodName = execElement.getSimpleName().toString();
        var returnType = execElement.getReturnType();
        var resolved = TypeMirrorResolver.resolve(returnType, processingEnv.getTypeUtils());
        if ( resolved == null) {
            error(ProcessorError.invalidReturnType(methodName), execElement);
            return null;
        }
        var queryAnnotation = execElement.getAnnotation(Query.class);
        if ( queryAnnotation != null) {
        return analyzeQueryMethod(execElement, methodName, resolved, queryAnnotation, schemaOpt);}
        if (isMarked(execElement)) {
            error(ProcessorError.jsonbMethodNeedsQuery(methodName), execElement);
            return null;
        }
        return analyzeCrudMethod(execElement, methodName, resolved, schemaOpt, interfaceElement);
    }

    private FactoryGenerator.MethodInfo analyzeQueryMethod(
    ExecutableElement execElement,
    String methodName,
    TypeMirrorResolver.ResolvedReturn declared,
    Query queryAnnotation,
    Option<Schema> schemaOpt) {
        var document = documentReturn(execElement, methodName, declared);
        if (document.isFailure()) {
            return null;
        }
        var documentRepr = document.expect("checked with isFailure above");
        // A document method reads one column, so it has no row record to map or check against the SELECT list.
        var resolved = documentRepr.isPresent()
                       ? new TypeMirrorResolver.ResolvedReturn(declared.kind(),
                                                               documentTypeName(execElement, declared),
                                                               declared.simpleTypeName(),
                                                               false,
                                                               Option.empty(),
                                                               declared.rawInnerTypeName())
                       : declared;
        if (!validateMapperShape(execElement, methodName, resolved)) {
            return null;
        }
        var sql = queryAnnotation.value();
        var originalParams = extractMethodParams(execElement);
        // Validate parameter usage BEFORE record expansion so that the pre-expansion SQL's :record
        // references match the Java method param names; after expansion `:request` is replaced with
        // $N positional placeholders and virtual field names would otherwise be flagged as unused.
        if (rejectsCompositeParams(execElement, sql)) {
            return null;
        }
        // The placeholders the parameters are written with: a composite value object has one per part.
        var originalParamNames = parameterSlots(execElement).stream().map(ColumnSlot::name).toList();
        if (rejectsDataModifyingCte(execElement, methodName, sql, originalParamNames)) {
            return null;
        }
        if (rejectsParamMismatch(execElement, sql, originalParamNames)) {
            return null;
        }
        var expansion = expandRecordParams(execElement, sql, originalParams, originalParamNames);
        if (reportsProblems(execElement, expansion.problems())) {
            return null;
        }
        var rewritten = QueryRewriter.rewriteNumberedAndNamedParams(expansion.sql(), expansion.numberedNames());
        var parsedCst = sqlParseCache.computeIfAbsent(rewritten.sql(), sqlParser::parseCst);
        // `$n` binds the n-th entry of the generated bind list, so that list names the parameter behind each `$n`.
        var bindOrder = reorderedParams(expansion.bodyParams(), rewritten.parameterOrder()).stream()
                                                                                           .map(FactoryGenerator.MethodParam::name)
                                                                                           .toList();
        var pairing = schemaOpt.map(schema -> parsedCst.fold(_ -> SqlParamPairing.Pairing.NONE,
                                                             cst -> SqlParamPairing.pairing(cst, bindOrder, schema)))
                               .or(SqlParamPairing.Pairing.NONE);
        // A tree the parser cannot give shows no position, so no parameter of that statement is a whole value.
        var outsideWholeValue = parsedCst.fold(_ -> Set.copyOf(bindOrder),
                                               cst -> SqlParamPairing.outsideWholeValue(cst, bindOrder));
        var boundBody = boundBodyParams(execElement,
                                        expansion.bodyParams(),
                                        jsonBindTargets(pairing),
                                        outsideWholeValue);
        var inferred = inferredDocuments(execElement);
        schemaOpt.onPresent(schema -> validateQueryParamTypes(execElement,
                                                              expansion.sql(),
                                                              expansion.allParamNames(),
                                                              boundBody,
                                                              inferred,
                                                              schema));
        validateJsonPairs(execElement, pairing, boundBody);
        schemaOpt.onPresent(schema -> validateReturnTypeMapping(execElement, resolved, parsedCst));
        schemaOpt.onPresent(schema -> validateOutputNullability(execElement,
                                                                methodName,
                                                                resolved,
                                                                needsScalarColumn(resolved, documentRepr.isPresent()),
                                                                parsedCst,
                                                                schema));
        validateRewrittenSql(execElement, methodName, rewritten.sql(), schemaOpt);
        var mapperColumns = boundMapperColumns(execElement,
                                               methodName,
                                               resolved,
                                               resolveMapperColumns(execElement, resolved),
                                               Set.of());
        if (mapperColumns.isEmpty()) {
            return null;
        }
        var scalarNeeded = needsScalarColumn(resolved, documentRepr.isPresent());
        var scalarColumn = scalarNeeded
                           ? outputColumn(parsedCst)
                           : Option.<String>none();
        if (scalarNeeded && scalarColumn.isEmpty()) {
            error(ProcessorError.scalarColumnNeedsAlias(methodName), execElement);
            return null;
        }
        var documentColumn = documentRepr.map(repr -> documentColumn(repr, scalarColumn.expect("document methods are scalar")));
        var bodyParams = reorderedParams(boundBody, rewritten.parameterOrder());
        // #648: the generated method OVERRIDES the interface method, so its signature is the
        // declaration order, always. Only the bind list follows placeholder order — it is emitted by
        // parameter NAME, so declaration order and placeholder order are independent. Reordering
        // the signature too was "does not override" for a differently typed pair and, for a
        // same-typed pair, compiled and bound the caller's arguments to the wrong placeholders.
        var info = new FactoryGenerator.MethodInfo(methodName,
                                                   FactoryGenerator.toSqlConstantName(methodName),
                                                   rewritten.sql(),
                                                   resolved.kind(),
                                                   resolved.innerTypeName(),
                                                   resolved.innerTypeName(),
                                                   originalParams,
                                                   bodyParams,
                                                   mapperColumns.expect("checked with isEmpty above"),
                                                   resolved.needsMapper(),
                                                   resolved.scalarAccessor(),
                                                   documentColumn,
                                                   scalarColumn,
                                                   fallibleRecordFactory(execElement, methodName, resolved));
        return readingResult(execElement, methodName, info);
    }

    /// The single-column handling of a method's result: a `@Jsonb` document, or a value object that declares
    /// `valueMapping()` (#3015). Empty for any other unmarked method, a failure (already reported) when a marked
    /// return type cannot be a document.
    private Result<Option<ColumnRepr>> documentReturn(ExecutableElement execElement,
                                                      String methodName,
                                                      TypeMirrorResolver.ResolvedReturn resolved) {
        if (!isMarked(execElement)) {
            return Result.success(valueObjectReturn(execElement, resolved));
        }
        var kind = resolved.kind();
        if (kind != MethodAnalyzer.ReturnKind.SINGLE && kind != MethodAnalyzer.ReturnKind.OPTIONAL
            && kind != MethodAnalyzer.ReturnKind.LIST) {
            error(ProcessorError.jsonbMethodReturn(methodName), execElement);
            return REPORTED.result();
        }
        var inner = documentType(execElement.getReturnType(), kind);
        return jsonbCodecs.field(inner)
                          .map(field -> Option.<ColumnRepr>some(new ColumnRepr.JsonDocument(field)))
                          .onFailure(cause -> error(ProcessorError.jsonbUnsupportedType(methodName,
                                                                                        inner.toString(),
                                                                                        cause.message()),
                                                    execElement))
                          .mapError(_ -> REPORTED);
    }

    /// A value object in `T`, `Option<T>` or `List<T>` position reads its one column and decodes it through
    /// `valueMapping().lift()`, the way a value-object record component does. It is never a row record.
    private static Option<ColumnRepr> valueObjectReturn(ExecutableElement execElement,
                                                        TypeMirrorResolver.ResolvedReturn resolved) {
        var kind = resolved.kind();
        var rowKind = kind == MethodAnalyzer.ReturnKind.SINGLE || kind == MethodAnalyzer.ReturnKind.OPTIONAL
                      || kind == MethodAnalyzer.ReturnKind.LIST;
        var element = TypeMirrorResolver.innerTypeElement(execElement.getReturnType());

        return rowKind && element != null
               ? ValueMappingResolver.resolve(element.asType()).map(ColumnRepr.class::cast)
               : Option.empty();
    }

    /// Whether the row record's type-named static factory returns `Result` (the record has an invariant) rather than
    /// the record (#3018). The generated mapper builds the record through `Row.row(components...)`, never `new`, so
    /// the invariants run at the decode boundary; a record without such a factory is reported (the placeholder keeps
    /// the generated source well-formed while the reported error fails the compilation).
    private boolean fallibleRecordFactory(ExecutableElement execElement,
                                          String methodName,
                                          TypeMirrorResolver.ResolvedReturn resolved) {
        var record = TypeMirrorResolver.innerTypeElement(execElement.getReturnType());

        if (!resolved.needsMapper() || record == null || compositeReturn(execElement).isPresent()) {
            return false;
        }

        var factory = recordFactory(record);

        if (factory.isEmpty()) {
            error(ProcessorError.missingRecordFactory(methodName,
                                                      record.getSimpleName().toString(),
                                                      expectedFactorySignature(record)),
                  execElement);
            return false;
        }

        return factory.map(method -> isFallibleFactory(execElement, methodName, record, method))
                      .or(false);
    }

    private boolean isFallibleFactory(ExecutableElement execElement,
                                      String methodName,
                                      TypeElement record,
                                      ExecutableElement factory) {
        var types = processingEnv.getTypeUtils();
        var returned = factory.getReturnType();

        if (types.isSameType(returned, record.asType())) {
            return false;
        }

        if (isResultOf(returned, record, types)) {
            return true;
        }

        error(ProcessorError.recordFactoryReturnType(methodName, factory.getSimpleName().toString(), record.getSimpleName().toString()),
              execElement);
        return false;
    }

    private static boolean isResultOf(TypeMirror returned, TypeElement record, Types types) {
        return returned instanceof DeclaredType declared
               && ((TypeElement) declared.asElement()).getQualifiedName().contentEquals(RESULT_TYPE)
               && declared.getTypeArguments().size() == 1
               && types.isSameType(declared.getTypeArguments().getFirst(), record.asType());
    }

    private static final String RESULT_TYPE = "org.pragmatica.lang.Result";

    /// The static method named after the record (`Row` -> `row`) whose parameters are the record's components, in order.
    private static Option<ExecutableElement> recordFactory(TypeElement record) {
        var name = factoryName(record);
        var componentTypes = componentTypeNames(record);

        return Option.from(record.getEnclosedElements()
                                 .stream()
                                 .filter(enclosed -> enclosed.getKind() == ElementKind.METHOD)
                                 .map(ExecutableElement.class::cast)
                                 .filter(method -> method.getSimpleName().contentEquals(name))
                                 .filter(method -> method.getModifiers().contains(Modifier.STATIC))
                                 .filter(method -> parameterTypeNames(method).equals(componentTypes))
                                 .findFirst());
    }

    private static String factoryName(TypeElement record) {
        return NamingConvention.toFactoryMethodName(record.getSimpleName().toString());
    }

    private static List<String> componentTypeNames(TypeElement record) {
        return record.getRecordComponents().stream().map(component -> component.asType().toString()).toList();
    }

    private static List<String> parameterTypeNames(ExecutableElement method) {
        return method.getParameters().stream().map(param -> param.asType().toString()).toList();
    }

    private static String expectedFactorySignature(TypeElement record) {
        var params = record.getRecordComponents()
                           .stream()
                           .map(component -> component.asType() + " " + component.getSimpleName())
                           .collect(Collectors.joining(", "));

        return "static " + record.getSimpleName() + " " + factoryName(record) + "(" + params + ")";
    }

    // `T` of `Promise<T>`, `Promise<Option<T>>` or `Promise<List<T>>`.
    // A `List` or `Map` document keeps its type arguments in the generated signature (#3969); no other document
    // type has any.
    private static String documentTypeName(ExecutableElement execElement, TypeMirrorResolver.ResolvedReturn declared) {
        return documentType(execElement.getReturnType(), declared.kind()) instanceof DeclaredType type
               && JsonbCodecs.isContainer(type.asElement())
               ? JsonbCodecs.sourceName(type)
               : declared.innerTypeName();
    }

    private static TypeMirror documentType(TypeMirror returnType, MethodAnalyzer.ReturnKind kind) {
        var inner = ((DeclaredType) returnType).getTypeArguments().getFirst();
        return kind == MethodAnalyzer.ReturnKind.SINGLE
               ? inner
               : ((DeclaredType) inner).getTypeArguments().getFirst();
    }

    /// A method whose result is one value read from one column: a document, a `long`/`boolean`, or a
    /// scalar accessor. Its column is named by the query's CST, never by scanning the text (#2886).
    private static boolean needsScalarColumn(TypeMirrorResolver.ResolvedReturn resolved, boolean document) {
        return !resolved.needsMapper()
               && resolved.kind() != MethodAnalyzer.ReturnKind.UNIT
               && (document
                   || resolved.scalarAccessor().isPresent()
                   || resolved.kind() == MethodAnalyzer.ReturnKind.LONG
                   || resolved.kind() == MethodAnalyzer.ReturnKind.BOOLEAN);
    }

    /// The first output column NAME of the statement, from the parse tree: the alias `ColLabel` of a
    /// target, else its column. Absent when the query does not parse or a target is an unaliased
    /// expression or `*`.
    private static Option<String> outputColumn(Result<CstNode> parsedCst) {
        return parsedCst.option()
                        .flatMap(CstNavigator::wrap)
                        .flatMap(QueryValidator::selectOutputColumnNames)
                        .flatMap(names -> Option.from(names.stream().findFirst()));
    }

    /// CRUD SQL is generated here, so an unaliased `count(*)` / `EXISTS(..)` has the column name
    /// PostgreSQL gives it: `count` / `exists`.
    private Option<String> crudScalarColumn(ExecutableElement execElement,
                                            String methodName,
                                            String sql,
                                            MethodNameParser.Operation operation,
                                            TypeMirrorResolver.ResolvedReturn resolved) {
        if (!needsScalarColumn(resolved, false)) {
            return Option.none();
        }

        var column = crudOutputColumn(sql, operation);

        if (column.isEmpty()) {
            error(ProcessorError.scalarColumnNeedsAlias(methodName), execElement);
        }

        return column;
    }

    private Option<String> crudOutputColumn(String sql, MethodNameParser.Operation operation) {
        var named = outputColumn(sqlParseCache.computeIfAbsent(sql, sqlParser::parseCst));

        if (named.isPresent()) {
            return named;
        }

        return switch (operation) {
            case COUNT -> Option.some("count");
            case EXISTS -> Option.some("exists");
            default -> Option.none();
        };
    }

    private static FactoryGenerator.RowRead documentColumn(ColumnRepr repr, String columnName) {
        var accessor = repr.pAccessor();
        return new FactoryGenerator.MapperColumn(columnName,
                                                 accessor.method(),
                                                 columnName,
                                                 accessor.typeArg(),
                                                 repr.liftExpr());
    }

    /// A positional `$n` placeholder (#1139).
    private static final Pattern POSITIONAL_PARAM_PATTERN = Pattern.compile("\\$(\\d+)");
    private static final Pattern CTE_HINT_PATTERN = Pattern.compile("(?i)\\bWITH\\b");

    /// Rejects data-modifying CTEs — a `WITH` clause whose body is `INSERT`/`UPDATE`/`DELETE`
    /// (e.g. `WITH x AS (INSERT ... RETURNING ...) SELECT ...`) — with a clear, located error
    /// instead of silently mis-validating the outer statement. Cheaply gated on the presence of a
    /// `WITH` keyword, then confirmed against the parsed CST so occurrences of INSERT/UPDATE/DELETE
    /// inside string literals or comments never trigger a false positive. Schema-independent; genuine
    /// parse failures are left to `validateRewrittenSql` to report. Returns true when rejected.
    private boolean rejectsDataModifyingCte(ExecutableElement execElement,
                                            String methodName,
                                            String sql,
                                            List<String> paramNames) {
        if (!CTE_HINT_PATTERN.matcher(sql).find()) {
            return false;
        }
        var rewritten = QueryRewriter.rewriteNamedParams(sql, paramNames).sql();
        var parsed = sqlParseCache.computeIfAbsent(rewritten, sqlParser::parseCst);
        if (parsed.isFailure()) {
            return false;
        }
        if (QueryValidator.hasDataModifyingCte(parsed.expect("checked with isFailure above"))) {
            error(ProcessorError.dataModifyingCteNotSupported(methodName), execElement);
            return true;
        }
        return false;
    }

    /// Verifies that the return type is usable: either a record, a known scalar, or a scalar ReturnKind
    /// (LONG/BOOLEAN/UNIT). Emits a descriptive compile error for unknown non-record inner types (e.g.
    /// user classes that aren't records and aren't in `JavaTypeAccessor.SCALARS`).
    private boolean validateMapperShape(ExecutableElement execElement,
                                        String methodName,
                                        TypeMirrorResolver.ResolvedReturn resolved) {
        if (!resolved.needsMapper()) {
            return true;
        }
        var returnType = execElement.getReturnType();
        var innerElement = TypeMirrorResolver.innerTypeElement(returnType);
        if (innerElement != null && innerElement.getKind() == ElementKind.RECORD) {
            return true;
        }
        // No inner element (e.g. byte[]) or not a record: only allow if it's a scalar (handled elsewhere).
        // Already handled if scalarAccessor present.
        if (resolved.scalarAccessor().isPresent()) {
            return true;
        }
        error(ProcessorError.unsupportedScalarReturn(methodName, resolved.innerTypeName()), execElement);
        return false;
    }

    private FactoryGenerator.MethodInfo analyzeCrudMethod(
    ExecutableElement execElement,
    String methodName,
    TypeMirrorResolver.ResolvedReturn resolved,
    Option<Schema> schemaOpt,
    TypeElement interfaceElement) {
        if (!validateMapperShape(execElement, methodName, resolved)) {
            return null;
        }
        var parsed = MethodNameParser.parse(methodName);
        if ( parsed == null) {
            error(ProcessorError.unrecognizedMethodName(methodName), execElement);
            return null;
        }
        var tableName = resolveTableName(execElement, resolved, schemaOpt, interfaceElement);
        if ( tableName == null) {
            error(ProcessorError.cannotInferTable(methodName), execElement);
            return null;
        }
        var params = extractMethodParams(execElement);
        var recordExpansion = resolveCrudInputFields(execElement, parsed.operation());
        if (reportsProblems(execElement, recordExpansion.problems())) {
            return null;
        }
        var inputFieldNames = recordExpansion.fieldNames();
        if ( schemaOpt.isEmpty()) {
        return buildCrudMethodInfoWithoutSchema(execElement,
                                                methodName,
                                                parsed,
                                                tableName,
                                                resolved,
                                                params,
                                                inputFieldNames,
                                                recordExpansion);}
        var schema = schemaOpt.expect("checked with isEmpty above");
        var tableOpt = schema.table(tableName);
        if ( tableOpt.isEmpty()) {
            error(ProcessorError.tableNotFound(tableName), execElement);
            return null;
        }
        var table = tableOpt.expect("checked with isEmpty above");
        validateCrudColumns(execElement, parsed, table);
        validateInsertCoverage(execElement, parsed, table, inputFieldNames);
        var rawBody = recordExpansion.bodyParams();
        var boundBody = boundBodyParams(execElement,
                                        rawBody,
                                        crudJsonBindTargets(parsed, table, rawBody),
                                        crudOutsideWholeValue(parsed, rawBody));
        validateCrudParamTypes(execElement, parsed, table, boundBody);
        if (recordExpansion.hasExpansion()) {
            validateJsonbComponents(execElement, table, recordParamElement(execElement));
        }
        if (isInsertOrSave(parsed.operation())) {
            validateInsertJsonBinds(execElement, table, boundBody);
        }
        if (resolved.needsMapper()) {
            validateJsonbComponents(execElement, table, TypeMirrorResolver.innerTypeElement(execElement.getReturnType()));
        }
        var selectColumns = resolveSelectColumns(execElement, resolved, table);
        var sqlOpt = MethodAnalyzer.generateCrudSql(parsed, table, selectColumns, inputFieldNames, resolved.kind());
        if ( sqlOpt.isEmpty()) {
            error(ProcessorError.noPrimaryKey(tableName), execElement);
            return null;
        }
        var crudSql = sqlOpt.expect("checked with isEmpty above");
        validateRewrittenSql(execElement, methodName, crudSql, schemaOpt);
        validateNullableColumns(execElement, methodName, resolved, table);
        var scalarColumn = crudScalarColumn(execElement, methodName, crudSql, parsed.operation(), resolved);
        if (needsScalarColumn(resolved, false) && scalarColumn.isEmpty()) {
            return null;
        }
        var mapperColumns = boundMapperColumns(execElement,
                                               methodName,
                                               resolved,
                                               resolved.needsMapper()
                                               ? FactoryGenerator.resolveMapperColumns(table,
                                                                                       returnComponents(execElement).stream()
                                                                                                       .map(TypeMirrorResolver.FieldInfo::name)
                                                                                                       .toList())
                                               : List.<FactoryGenerator.MapperColumn>of(),
                                               jsonColumnNames(extractReturnFieldNames(execElement, resolved), table));

        if (mapperColumns.isEmpty()) {
            return null;
        }
        var info = new FactoryGenerator.MethodInfo(methodName,
                                               FactoryGenerator.toSqlConstantName(methodName),
                                               crudSql,
                                               resolved.kind(),
                                               resolved.innerTypeName(),
                                               resolved.innerTypeName(),
                                               params,
                                               boundBody,
                                               mapperColumns.expect("checked with isEmpty above"),
                                               resolved.needsMapper(),
                                               resolved.scalarAccessor(),
                                               Option.empty(),
                                               scalarColumn,
                                               fallibleRecordFactory(execElement, methodName, resolved));
        return readingResult(execElement, methodName, info);
    }

    private FactoryGenerator.MethodInfo buildCrudMethodInfoWithoutSchema(
    ExecutableElement execElement,
    String methodName,
    MethodNameParser.ParsedMethod parsed,
    String tableName,
    TypeMirrorResolver.ResolvedReturn resolved,
    List<FactoryGenerator.MethodParam> params,
    List<String> inputFieldNames,
    RecordExpansionResult recordExpansion) {
        var selectColumns = List.<String>of();
        var sql = generateCrudSqlWithoutSchema(parsed, tableName, selectColumns, inputFieldNames, resolved.kind());
        var scalarColumn = crudScalarColumn(execElement, methodName, sql, parsed.operation(), resolved);
        if (needsScalarColumn(resolved, false) && scalarColumn.isEmpty()) {
            return null;
        }
        var mapperColumns = boundMapperColumns(execElement,
                                               methodName,
                                               resolved,
                                               resolveMapperColumns(execElement, resolved),
                                               Set.of());
        if (mapperColumns.isEmpty()) {
            return null;
        }
        var rawBody = recordExpansion.bodyParams();
        var boundBody = boundBodyParams(execElement, rawBody, Set.of(), crudOutsideWholeValue(parsed, rawBody));
        var info = new FactoryGenerator.MethodInfo(methodName,
                                               FactoryGenerator.toSqlConstantName(methodName),
                                               sql,
                                               resolved.kind(),
                                               resolved.innerTypeName(),
                                               resolved.innerTypeName(),
                                               params,
                                               boundBody,
                                               mapperColumns.expect("checked with isEmpty above"),
                                               resolved.needsMapper(),
                                               resolved.scalarAccessor(),
                                               Option.empty(),
                                               scalarColumn,
                                               fallibleRecordFactory(execElement, methodName, resolved));
        return readingResult(execElement, methodName, info);
    }

    private String generateCrudSqlWithoutSchema(
    MethodNameParser.ParsedMethod parsed,
    String tableName,
    List<String> selectColumns,
    List<String> inputFieldNames,
    MethodAnalyzer.ReturnKind returnKind) {
        // Without schema, generate basic SQL using the parsed method pattern
        return switch (parsed.operation()) {case FIND, FIND_ALL -> generateBasicFindSql(parsed, tableName, selectColumns);case COUNT -> generateBasicCountSql(parsed,
                                                                                                                                                              tableName);case EXISTS -> generateBasicExistsSql(parsed,
                                                                                                                                                                                                               tableName);case DELETE -> generateBasicDeleteSql(parsed,
                                                                                                                                                                                                                                                                tableName);case INSERT -> generateBasicInsertSql(tableName,
                                                                                                                                                                                                                                                                                                                 inputFieldNames,
                                                                                                                                                                                                                                                                                                                 returnKind);case SAVE -> generateBasicInsertSql(tableName,
                                                                                                                                                                                                                                                                                                                                                                 inputFieldNames,
                                                                                                                                                                                                                                                                                                                                                                 returnKind);};
    }

    private String resolveTableName(
    ExecutableElement execElement,
    TypeMirrorResolver.ResolvedReturn resolved,
    Option<Schema> schemaOpt,
    TypeElement interfaceElement) {
        // Try @Table annotation first
        var tableAnnotation = execElement.getAnnotation(Table.class);
        if ( tableAnnotation != null) {
        return resolveTableFromAnnotation(execElement, schemaOpt);}
        // Try inferring from the return type
        if ( resolved.needsMapper() && schemaOpt.isPresent()) {
            var inferred = MethodAnalyzer.resolveTableFromTypeName(resolved.simpleTypeName(),
                                                                   schemaOpt.expect("checked with isPresent above"));
            if ( inferred.isPresent()) {
            return inferred.expect("checked with isPresent above");}
        }
        // Fallback: try deriving from inner type name with snake_case conversion
        if ( resolved.needsMapper()) {
        return deriveTableNameFromTypeName(resolved.simpleTypeName());}
        return null;
    }

    private String resolveTableFromAnnotation(ExecutableElement execElement, Option<Schema> schemaOpt) {
        // @Table(value) references a class; at compile time we catch MirroredTypeException
        // to get the TypeMirror
        try {
            var tableAnnotation = execElement.getAnnotation(Table.class);
            if ( tableAnnotation != null) {
            tableAnnotation.value();}
        } catch (MirroredTypeException mte) {
            var typeMirror = mte.getTypeMirror();
            if ( typeMirror instanceof DeclaredType dt) {
                var typeElement = (TypeElement) dt.asElement();
                var typeName = typeElement.getSimpleName().toString();
                if ( schemaOpt.isPresent()) {
                    var resolved = MethodAnalyzer.resolveTableFromTypeName(typeName,
                                                                           schemaOpt.expect("checked with isPresent above"));
                    if ( resolved.isPresent()) {
                    return resolved.expect("checked with isPresent above");}
                }
                return deriveTableNameFromTypeName(typeName);
            }
        }
        return null;
    }

    private static String deriveTableNameFromTypeName(String typeName) {
        var stripped = typeName.endsWith("Row")
                       ? typeName.substring(0, typeName.length() - 3)
                       : typeName;
        return NamingConvention.toSnakeCase(Character.toLowerCase(stripped.charAt(0)) + stripped.substring(1));
    }

    private List<String> resolveSelectColumns(
    ExecutableElement execElement,
    TypeMirrorResolver.ResolvedReturn resolved,
    org.pragmatica.aether.pg.schema.model.Table table) {
        if ( !resolved.needsMapper()) {
        return List.of();}
        var fieldNames = extractReturnFieldNames(execElement, resolved);
        if ( fieldNames.isEmpty()) {
        return List.of();}
        return fieldNames.stream().map(NamingConvention::toSnakeCase)
                                .toList();
    }

    private List<FactoryGenerator.MapperColumn> resolveMapperColumns(
    ExecutableElement execElement,
    TypeMirrorResolver.ResolvedReturn resolved) {
        if ( !resolved.needsMapper()) {
        return List.of();}
        return returnComponents(execElement).stream()
                               .map(QueryAnnotationProcessor::toMapperColumn)
                               .toList();
    }

    /// The components of the result record; none for a composite result, which is not a row record.
    private static List<TypeMirrorResolver.FieldInfo> returnComponents(ExecutableElement execElement) {
        var innerElement = TypeMirrorResolver.innerTypeElement(execElement.getReturnType());

        return innerElement == null || compositeReturn(execElement).isPresent()
               ? List.of()
               : TypeMirrorResolver.extractFields(innerElement);
    }

    /// The fields a row of the result has, one per column: a composite result has one per part, and so has each
    /// composite component of a result record.
    private List<TypeMirrorResolver.FieldInfo> extractReturnFields(
    ExecutableElement execElement,
    TypeMirrorResolver.ResolvedReturn resolved) {
        var innerElement = TypeMirrorResolver.innerTypeElement(execElement.getReturnType());
        if ( innerElement == null) {
        return List.of();}
        return compositeReturn(execElement).fold(() -> componentFields(innerElement),
                                                 QueryAnnotationProcessor::wholeFields);
    }

    private List<String> extractReturnFieldNames(ExecutableElement execElement,
                                                 TypeMirrorResolver.ResolvedReturn resolved) {
        return extractReturnFields(execElement, resolved).stream()
                                  .map(TypeMirrorResolver.FieldInfo::name)
                                  .toList();
    }

    private static FactoryGenerator.MapperColumn toMapperColumn(TypeMirrorResolver.FieldInfo field) {
        var columnName = NamingConvention.toSnakeCase(field.name());
        var accessor = JavaTypeAccessor.forField(field.typeName());
        return FactoryGenerator.MapperColumn.plain(columnName, accessor.method(), field.name(), accessor.typeArg());
    }

    // --- Column representations: value objects, @Jsonb documents, Option<T> ---

    /// Whether the param is bound as one column value rather than expanded into its record components.
    private boolean isBoundWhole(VariableElement paramElement) {
        return isMarked(paramElement) || ValueMappingResolver.resolve(paramElement.asType()).isPresent();
    }

    /// Whether `element` is a JSON document by its own marker or, for a param or a record component, by the marker on
    /// its type (#2392), `Option` of it included. A method is marked by its own annotation only: its type is its call
    /// signature.
    static boolean isMarked(Element element) {
        return element.getAnnotation(Jsonb.class) != null || hasMarkedType(element);
    }

    private static boolean hasMarkedType(Element element) {
        var kind = element.getKind();
        return (kind == ElementKind.PARAMETER || kind == ElementKind.RECORD_COMPONENT) && isMarkedType(optionElement(element.asType()).or(element.asType()));
    }

    private static boolean isMarkedType(TypeMirror type) {
        return type instanceof DeclaredType declared && INFERRED_KINDS.contains(declared.asElement().getKind())
               && declared.asElement().getAnnotation(Jsonb.class) != null;
    }

    static boolean isScalarType(String typeName) {
        return JavaTypeAccessor.SCALARS.containsKey(typeName) || typeName.endsWith("[]");
    }

    /// How `element` (a param or record component) crosses the column boundary when its type is not a plain column
    /// type: a `@Jsonb` document, a value object's `ValueMapping`, a document inferred from a json/jsonb column the
    /// schema knows (`onJsonColumn`), or an `Option` of a column type or value object. Empty when it is none of these.
    /// A `List` or `Map` is bound as one document only where a whole value is taken. In any other position
    /// (`outsideWholeValue`) it is never inferred as one, and a marked one is refused.
    private Option<ColumnRepr> reprFor(Element element,
                                       ExecutableElement site,
                                       boolean onJsonColumn,
                                       boolean outsideWholeValue) {
        var type = element.asType();
        var misplaced = outsideWholeValue && isContainerType(type);
        if (isMarked(element)) {
            if (misplaced) {
                error(ProcessorError.documentOutsideWholeValue(element.getSimpleName().toString()), site);
            }
            return Option.some(documentRepr(element, type, site, false));
        }
        var binding = ValueMappingResolver.resolve(type);
        if (binding.isPresent()) {
            return binding.map(ColumnRepr.class::cast);
        }
        if (onJsonColumn && !misplaced && isInferredDocument(type)) {
            return Option.some(documentRepr(element, type, site, true));
        }
        return optionElement(type).flatMap(QueryAnnotationProcessor::nullableRepr);
    }

    /// The declaration of the composite value object (`CompositeMapping`) `element` or its `Option` holds; empty for any
    /// other type and for a `@Jsonb` document.
    private static Option<ValueMappingResolver.Descriptor> compositeDescriptor(Element element) {
        var type = element.asType();
        return isMarked(element)
               ? Option.empty()
               : ValueMappingResolver.descriptor(optionElement(type).or(type))
                                     .filter(ValueMappingResolver.Descriptor::isComposite);
    }

    // --- Reading composite value objects ---

    /// The declaration of the composite value object a query result is, when it is one and not a `@Jsonb` document.
    private static Option<ValueMappingResolver.Descriptor> compositeReturn(ExecutableElement execElement) {
        var inner = TypeMirrorResolver.innerTypeElement(execElement.getReturnType());

        return inner == null || isMarked(execElement) || isMarkedType(inner.asType())
               ? Option.empty()
               : ValueMappingResolver.descriptor(inner.asType())
                                     .filter(ValueMappingResolver.Descriptor::isComposite);
    }

    // The name of a composite result in failures, and in the errors of its declaration.
    private static String wholeLabel(ValueMappingResolver.Descriptor descriptor) {
        return NamingConvention.toFactoryMethodName(descriptor.vo().getSimpleName().toString());
    }

    // A malformed composite has no fields here; `readingResult` reports it.
    private static List<TypeMirrorResolver.FieldInfo> wholeFields(ValueMappingResolver.Descriptor descriptor) {
        return CompositeMapping.resolve(descriptor, wholeLabel(descriptor), false)
                               .map(mapping -> mapping.fields(Option.none()))
                               .or(List.of());
    }

    private static List<Element> componentsOf(TypeElement record) {
        return record.getEnclosedElements()
                     .stream()
                     .filter(element -> element.getKind() == ElementKind.RECORD_COMPONENT)
                     .map(Element.class::cast)
                     .toList();
    }

    private static List<TypeMirrorResolver.FieldInfo> componentFields(TypeElement record) {
        return componentsOf(record).stream()
                           .flatMap(component -> fieldsOf(component).stream())
                           .toList();
    }

    // A malformed composite stays one field here; binding the columns reports it.
    private static List<TypeMirrorResolver.FieldInfo> fieldsOf(Element component) {
        var name = component.getSimpleName().toString();
        var plain = List.of(TypeMirrorResolver.FieldInfo.fieldInfo(name, component.asType().toString()));

        return compositeDescriptor(component).fold(() -> plain,
                                                   descriptor -> partFields(descriptor, component).or(plain));
    }

    private static Result<List<TypeMirrorResolver.FieldInfo>> partFields(ValueMappingResolver.Descriptor descriptor,
                                                                         Element component) {
        var name = component.getSimpleName().toString();

        return CompositeMapping.resolve(descriptor, name, optionElement(component.asType()).isPresent())
                               .map(mapping -> mapping.fields(Option.some(name)));
    }

    /// `info` with the read of a composite result in place of a row mapper, and `info` itself for any other result.
    /// Null, with the error reported, when the composite cannot be read.
    @NullReturn
    private FactoryGenerator.MethodInfo readingResult(ExecutableElement execElement,
                                                      String methodName,
                                                      FactoryGenerator.MethodInfo info) {
        return compositeReturn(execElement).fold(() -> info,
                                                 descriptor -> readingComposite(execElement, methodName, descriptor, info));
    }

    @NullReturn
    private FactoryGenerator.MethodInfo readingComposite(ExecutableElement execElement,
                                                         String methodName,
                                                         ValueMappingResolver.Descriptor descriptor,
                                                         FactoryGenerator.MethodInfo info) {
        var voName = descriptor.vo().getSimpleName().toString();

        return columnsNamedOnce(execElement, voName, wholeFields(descriptor))
               ? compositeRead(execElement, methodName, descriptor, wholeLabel(descriptor), Option.none(), false)
                   .fold(() -> null, info::readingWhole)
               : null;
    }

    private Option<List<FactoryGenerator.RowRead>> componentReads(ExecutableElement execElement,
                                                                  String methodName,
                                                                  List<FactoryGenerator.MapperColumn> columns) {
        var record = TypeMirrorResolver.innerTypeElement(execElement.getReturnType());

        if (record == null || componentsOf(record).stream().allMatch(component -> compositeDescriptor(component).isEmpty())) {
            return Option.some(List.copyOf(columns));
        }

        if (!columnsNamedOnce(execElement, record.getSimpleName().toString(), componentFields(record))) {
            return Option.none();
        }

        var byField = columns.stream()
                             .collect(Collectors.toMap(FactoryGenerator.MapperColumn::fieldName, column -> column));
        var reads = componentsOf(record).stream()
                                .map(component -> componentRead(execElement, methodName, component, byField))
                                .toList();

        return Option.allOf(reads)
                     .map(all -> all.stream().flatMap(List::stream).toList());
    }

    private boolean columnsNamedOnce(ExecutableElement execElement,
                                     String owner,
                                     List<TypeMirrorResolver.FieldInfo> fields) {
        var seen = new HashSet<String>();
        var clashes = fields.stream()
                                     .map(field -> NamingConvention.toSnakeCase(field.name()))
                                     .filter(column -> !seen.add(column))
                                     .toList();

        clashes.forEach(column -> error(ProcessorError.columnNamedTwice(owner, column), execElement));

        return clashes.isEmpty();
    }

    // A component without a table column has no read, as before.
    private Option<List<FactoryGenerator.RowRead>> componentRead(ExecutableElement execElement,
                                                                 String methodName,
                                                                 Element component,
                                                                 Map<String, FactoryGenerator.MapperColumn> byField) {
        var name = component.getSimpleName().toString();
        var plain = Option.option(byField.get(name))
                          .map(column -> List.<FactoryGenerator.RowRead>of(column))
                          .or(List.of());

        return compositeDescriptor(component).fold(() -> Option.some(plain),
                                                   descriptor -> compositeRead(execElement,
                                                                               methodName,
                                                                               descriptor,
                                                                               name,
                                                                               Option.some(name),
                                                                               optionElement(component.asType()).isPresent())
                                                       .map(read -> List.of(read)));
    }

    /// The read of one composite value, named `label` in failures: the record component `component`, or the whole result
    /// when there is none. Empty, with the error reported, when it cannot be generated.
    private Option<FactoryGenerator.RowRead> compositeRead(ExecutableElement execElement,
                                                           String methodName,
                                                           ValueMappingResolver.Descriptor descriptor,
                                                           String label,
                                                           Option<String> component,
                                                           boolean optional) {
        return CompositeMapping.resolve(descriptor, label, optional)
                               .fold(cause -> refusedRead(execElement, cause.message()),
                                     mapping -> columnsRead(execElement, methodName, descriptor, mapping, label, component));
    }

    private Option<FactoryGenerator.RowRead> refusedRead(ExecutableElement execElement, String message) {
        error(message, execElement);

        return Option.none();
    }

    private Option<FactoryGenerator.RowRead> columnsRead(ExecutableElement execElement,
                                                         String methodName,
                                                         ValueMappingResolver.Descriptor descriptor,
                                                         CompositeMapping mapping,
                                                         String label,
                                                         Option<String> component) {
        var columnsType = (TypeElement) ((DeclaredType) descriptor.columnSide()).asElement();

        if (mapping.parts().size() > BatchedAllRenderer.MAX_FLAT_ARITY) {
            return refusedRead(execElement,
                               ProcessorError.compositeTooManyParts(columnsType.getQualifiedName().toString(),
                                                                    BatchedAllRenderer.MAX_FLAT_ARITY));
        }

        var factory = recordFactory(columnsType);

        if (factory.isEmpty()) {
            return refusedRead(execElement,
                               ProcessorError.missingRecordFactory(methodName,
                                                                   columnsType.getQualifiedName().toString(),
                                                                   expectedFactorySignature(columnsType)));
        }

        if (factory.filter(found -> accessibleFrom(execElement, found)).isEmpty()) {
            return refusedRead(execElement,
                               ProcessorError.compositeColumnsInaccessible(columnsType.getQualifiedName().toString()));
        }

        var fallible = factory.map(found -> isFallibleFactory(execElement, methodName, columnsType, found))
                              .or(false);
        var columns = mapping.fields(component)
                             .stream()
                             .map(field -> NamingConvention.toSnakeCase(field.name()))
                             .toList();
        var columnsFactory = BatchedAllRenderer.Factory.factory(columnsType.getQualifiedName().toString(), fallible);

        return Option.some(FactoryGenerator.CompositeRead.compositeRead(mapping.readExpr(label, columns, columnsFactory)));
    }

    /// Whether generated code in the package of `user` may name `element` and every type around it.
    private boolean accessibleFrom(Element user, Element element) {
        var elements = processingEnv.getElementUtils();
        var samePackage = elements.getPackageOf(user).equals(elements.getPackageOf(element));

        return Stream.iterate(element,
                              current -> current.getKind() != ElementKind.PACKAGE,
                              Element::getEnclosingElement)
                     .allMatch(current -> isVisible(current, samePackage));
    }

    private static boolean isVisible(Element element, boolean samePackage) {
        return element.getModifiers().contains(Modifier.PUBLIC)
               || samePackage && !element.getModifiers().contains(Modifier.PRIVATE);
    }

    /// The columns some values are written to, with the compile errors of malformed composites among them. A malformed
    /// composite keeps one plain slot, so the statement still expands and only its own error is reported.
    private record Slots(List<ColumnSlot> slots, List<String> problems) {
        static Slots slots(List<ColumnSlot> slots, List<String> problems) {
            return new Slots(slots, problems);
        }

        static Slots merged(List<Slots> all) {
            return slots(all.stream().flatMap(one -> one.slots().stream()).toList(),
                         all.stream().flatMap(one -> one.problems().stream()).toList());
        }

        /// Adds an error for each column that two of the slots fill.
        Slots withColumnClashes(String owner) {
            var seen = new HashSet<String>();
            var clashes = slots.stream()
                               .map(slot -> NamingConvention.toSnakeCase(slot.name()))
                               .filter(column -> !seen.add(column))
                               .map(column -> ProcessorError.columnNamedTwice(owner, column));
            return slots(slots, Stream.concat(problems.stream(), clashes).toList());
        }
    }

    /// The columns of a parameter or record component read by `valueExpr`.
    private static Slots slotsOf(Element element, String valueExpr) {
        var name = element.getSimpleName().toString();
        var plain = List.of(ColumnSlot.plain(name, element.asType().toString(), valueExpr));
        return compositeDescriptor(element).fold(() -> Slots.slots(plain, List.of()),
                                                 descriptor -> compositeSlots(descriptor, element, valueExpr, plain));
    }

    private static Slots compositeSlots(ValueMappingResolver.Descriptor descriptor,
                                        Element element,
                                        String valueExpr,
                                        List<ColumnSlot> malformed) {
        var name = element.getSimpleName().toString();
        return CompositeMapping.resolve(descriptor, name, optionElement(element.asType()).isPresent())
                               .fold(cause -> Slots.slots(malformed, List.of(cause.message())),
                                     mapping -> Slots.slots(mapping.slots(name, valueExpr), List.of()));
    }

    /// The columns of an expanded record parameter: those of its components, in order.
    private static Slots recordSlots(VariableElement recordParam) {
        var recordName = recordParam.getSimpleName().toString();
        return Slots.merged(recordComponents(recordParam).stream()
                                                         .map(component -> slotsOf(component, recordName + "." + component.getSimpleName() + "()"))
                                                         .toList())
                    .withColumnClashes("Record " + recordParam.asType());
    }

    private static List<? extends Element> recordComponents(VariableElement recordParam) {
        return ((DeclaredType) recordParam.asType()).asElement()
                                                    .getEnclosedElements()
                                                    .stream()
                                                    .filter(element -> element.getKind() == ElementKind.RECORD_COMPONENT)
                                                    .toList();
    }

    /// The columns of all parameters, each taken as written: a composite by its parts, any other parameter whole.
    private static List<ColumnSlot> parameterSlots(ExecutableElement execElement) {
        return execElement.getParameters()
                          .stream()
                          .flatMap(param -> slotsOf(param, param.getSimpleName().toString()).slots().stream())
                          .toList();
    }

    /// Refuses a `@Query` parameter that is a composite value object and is malformed, or is not written as the
    /// placeholders of its parts, or whose placeholder is also another parameter's.
    private boolean rejectsCompositeParams(ExecutableElement execElement, String sql) {
        var problems = new ArrayList<String>();
        var sqlParams = QueryRewriter.extractNamedParams(sql);
        for (var param : execElement.getParameters()) {
            if (compositeDescriptor(param).isEmpty()) {
                continue;
            }
            var name = param.getSimpleName().toString();
            var resolved = slotsOf(param, name);
            problems.addAll(resolved.problems());
            if (resolved.problems().isEmpty() && (sqlParams.isEmpty() || sqlParams.contains(name))) {
                problems.add(ProcessorError.compositeNeedsParts(name,
                                                                resolved.slots().stream()
                                                                                .map(slot -> ":" + slot.name())
                                                                                .collect(Collectors.joining(", "))));
            }
        }
        var seen = new HashSet<String>();
        parameterSlots(execElement).stream()
                                   .map(ColumnSlot::name)
                                   .filter(name -> !seen.add(name))
                                   .map(ProcessorError::placeholderNamesTwoValues)
                                   .forEach(problems::add);
        return reportsProblems(execElement, problems);
    }

    private boolean reportsProblems(ExecutableElement execElement, List<String> problems) {
        problems.forEach(problem -> error(problem, execElement));
        return !problems.isEmpty();
    }

    /// A record, enum, `List` or `Map` (or `Option` of one) without a `ValueMapping` is a document when its column is
    /// json/jsonb: an
    /// enum is then a JSON string. On a column the schema does not know, an enum stays marked.
    private static boolean isInferredDocument(TypeMirror type) {
        var target = optionElement(type).or(type);
        return target instanceof DeclaredType declared && isInferable(declared.asElement()) && ValueMappingResolver.descriptor(target)
                                                                                                                  .isEmpty();
    }

    private static boolean isContainerType(TypeMirror type) {
        return optionElement(type).or(type) instanceof DeclaredType declared
               && JsonbCodecs.isContainer(declared.asElement());
    }

    private static boolean isInferable(Element element) {
        return INFERRED_KINDS.contains(element.getKind()) || JsonbCodecs.isContainer(element);
    }

    private static final Set<ElementKind> INFERRED_KINDS = Set.of(ElementKind.RECORD, ElementKind.ENUM);

    private static final Set<MethodNameParser.Operator> WHOLE_VALUE_OPERATORS = Set.of(MethodNameParser.Operator.EQUALS,
                                                                                       MethodNameParser.Operator.NOT_EQUALS,
                                                                                       MethodNameParser.Operator.GREATER_THAN,
                                                                                       MethodNameParser.Operator.GREATER_THAN_OR_EQUAL,
                                                                                       MethodNameParser.Operator.LESS_THAN,
                                                                                       MethodNameParser.Operator.LESS_THAN_OR_EQUAL,
                                                                                       MethodNameParser.Operator.BETWEEN);

    /// The params that are documents only by inference, when their column is json/jsonb: neither `@Jsonb` nor
    /// value-mapped. A component of an expanded record pairs only with its own column, so it never reaches the regex
    /// check this feeds.
    private static Set<String> inferredDocuments(ExecutableElement execElement) {
        var names = new HashSet<String>();
        for (var param : execElement.getParameters()) {
            if (!isMarked(param) && isInferredDocument(param.asType())) {
                names.add(param.getSimpleName().toString());
            }
        }
        return names;
    }

    // An unsupported document type is reported here; the placeholder keeps the generated source well-formed while the
    // reported error fails the compilation.
    private ColumnRepr documentRepr(Element element, TypeMirror type, ExecutableElement site, boolean inferred) {
        var optionElement = optionElement(type);
        var documentType = optionElement.or(type);
        var target = element.getSimpleName().toString();
        if (element.getKind() == ElementKind.RECORD_COMPONENT) {
            documentElements.add(element);
        }
        var document = jsonbCodecs.field(documentType)
                                  .onFailure(cause -> error(inferred
                                                            ? ProcessorError.jsonColumnUnsupportedType(target,
                                                                                                       documentType.toString(),
                                                                                                       cause.message())
                                                            : ProcessorError.jsonbUnsupportedType(target,
                                                                                                  documentType.toString(),
                                                                                                  cause.message()),
                                                            site))
                                  .fold(_ -> new ColumnRepr.JsonDocument("null"), ColumnRepr.JsonDocument::new);
        return optionElement.isPresent()
               ? new ColumnRepr.Nullable(documentType.toString(), Option.some(document))
               : document;
    }

    private static Option<ColumnRepr> nullableRepr(TypeMirror element) {
        var elementName = element.toString();
        if (isScalarType(elementName)) {
            return Option.some(new ColumnRepr.Nullable(elementName, Option.empty()));
        }
        return ValueMappingResolver.resolve(element)
                                   .map(binding -> new ColumnRepr.Nullable(elementName, Option.some(binding)));
    }

    // `T` of an `Option<T>` type.
    static Option<TypeMirror> optionElement(TypeMirror type) {
        if (type instanceof DeclaredType declared && declared.getTypeArguments().size() == 1
            && ((TypeElement) declared.asElement()).getQualifiedName().contentEquals(OPTION_TYPE)) {
            return Option.some(declared.getTypeArguments().getFirst());
        }
        return Option.empty();
    }

    /// Validates and lowers bind targets: emits a compile error for any target that is neither a supported column
    /// type nor one with a column representation (value object, `@Jsonb` document, `Option`), then rewrites each
    /// represented target to lower it to its column value (exposing the column-side type for schema validation and
    /// the lowering expression for binding).
    private List<FactoryGenerator.MethodParam> boundBodyParams(ExecutableElement execElement,
                                                               List<FactoryGenerator.MethodParam> rawBodyParams,
                                                               Set<String> jsonTargets,
                                                               Set<String> outsideWholeValue) {
        var reprs = collectBindReprs(execElement, jsonTargets, outsideWholeValue);

        validateBindReprs(execElement, rawBodyParams, reprs);

        return applyBindReprs(rawBodyParams, reprs);
    }

    /// Maps each bind target (a method param, or a component of an expanded payload record) to its column
    /// representation when it has one.
    private Map<String, ColumnRepr> collectBindReprs(ExecutableElement execElement,
                                                     Set<String> jsonTargets,
                                                     Set<String> outsideWholeValue) {
        var reprs = new HashMap<String, ColumnRepr>();

        for (var param : execElement.getParameters()) {
            var name = param.getSimpleName().toString();
            if (compositeDescriptor(param).isPresent()) {
                collectSlotReprs(slotsOf(param, name).slots(), reprs, slot -> slot);
                continue;
            }
            var direct = reprFor(param, execElement, jsonTargets.contains(name), outsideWholeValue.contains(name));

            if (direct.isPresent()) {
                reprs.put(name, direct.expect("checked with isPresent above"));
            } else if (isRecordType(param)) {
                collectRecordFieldReprs(execElement, param, reprs, jsonTargets);
            }
        }

        return reprs;
    }

    private void collectRecordFieldReprs(ExecutableElement execElement,
                                         VariableElement recordParam,
                                         Map<String, ColumnRepr> reprs,
                                         Set<String> jsonTargets) {
        for (var component : recordComponents(recordParam)) {
            if (compositeDescriptor(component).isPresent()) {
                collectSlotReprs(slotsOf(component, "").slots(), reprs, slot -> bindName(execElement, recordParam, slot));
                continue;
            }
            var name = bindName(execElement, recordParam, component.getSimpleName().toString());
            // An expanded record is only an `INSERT`'s values or a `SET` list, so each component is a whole value.
            reprFor(component, execElement, jsonTargets.contains(name), false)
                .onPresent(repr -> reprs.put(name, repr));
        }
    }

    private static void collectSlotReprs(List<ColumnSlot> slots, Map<String, ColumnRepr> reprs, UnaryOperator<String> bindName) {
        slots.forEach(slot -> slot.repr().onPresent(repr -> reprs.put(bindName.apply(slot.name()), repr)));
    }

    private void validateBindReprs(ExecutableElement execElement,
                                   List<FactoryGenerator.MethodParam> bodyParams,
                                   Map<String, ColumnRepr> reprs) {
        for (var param : bodyParams) {
            if (!reprs.containsKey(param.name()) && !isScalarType(param.typeName())) {
                error(ProcessorError.missingValueMappingForParam(param.name(), param.typeName()), execElement);
            }
        }
    }

    private static List<FactoryGenerator.MethodParam> applyBindReprs(List<FactoryGenerator.MethodParam> bodyParams,
                                                                     Map<String, ColumnRepr> reprs) {
        return reprs.isEmpty()
               ? bodyParams
               : bodyParams.stream().map(param -> loweredParam(param, reprs)).toList();
    }

    private static FactoryGenerator.MethodParam loweredParam(FactoryGenerator.MethodParam param,
                                                             Map<String, ColumnRepr> reprs) {
        var repr = reprs.get(param.name());

        return repr == null
               ? param
               : new FactoryGenerator.MethodParam(param.name(), repr.pTypeName(), repr.lowerExpr(param.accessor()));
    }

    /// Validates and lifts decode targets: emits a compile error for any return-record field that is neither a
    /// supported column type nor one with a column representation, then rewrites each represented column to read
    /// its column-side value and decode it (a value object's `lift` or a document's codec, guarded by a typed
    /// `RowDecode` cause; an `Option` through the nullable read).
    ///
    /// What the row mapper reads, one entry per component of the result record; empty, with the errors reported, when
    /// a composite component cannot be read.
    private Option<List<FactoryGenerator.RowRead>> boundMapperColumns(ExecutableElement execElement,
                                                                      String methodName,
                                                                      TypeMirrorResolver.ResolvedReturn resolved,
                                                                      List<FactoryGenerator.MapperColumn> rawColumns,
                                                                      Set<String> jsonTargets) {
        if (!resolved.needsMapper() || compositeReturn(execElement).isPresent()) {
            return Option.some(List.copyOf(rawColumns));
        }

        var reprs = collectDecodeReprs(execElement, jsonTargets);

        validateDecodeReprs(execElement, resolved, reprs);

        return componentReads(execElement, methodName, applyDecodeReprs(rawColumns, reprs));
    }

    private Map<String, ColumnRepr> collectDecodeReprs(ExecutableElement execElement, Set<String> jsonTargets) {
        var reprs = new HashMap<String, ColumnRepr>();
        var innerElement = TypeMirrorResolver.innerTypeElement(execElement.getReturnType());

        if (innerElement == null) {
            return reprs;
        }

        for (var component : innerElement.getEnclosedElements()) {
            if (component.getKind() == ElementKind.RECORD_COMPONENT && compositeDescriptor(component).isEmpty()) {
                var name = component.getSimpleName().toString();
                reprFor(component, execElement, jsonTargets.contains(name), false)
                    .onPresent(repr -> reprs.put(name, repr));
            }
        }

        return reprs;
    }

    private void validateDecodeReprs(ExecutableElement execElement,
                                     TypeMirrorResolver.ResolvedReturn resolved,
                                     Map<String, ColumnRepr> reprs) {
        var innerElement = TypeMirrorResolver.innerTypeElement(execElement.getReturnType());

        if (innerElement == null) {
            return;
        }

        for (var component : innerElement.getEnclosedElements()) {
            if (component.getKind() != ElementKind.RECORD_COMPONENT || compositeDescriptor(component).isPresent()) {
                continue;
            }

            var fieldName = component.getSimpleName().toString();

            if (!reprs.containsKey(fieldName) && !isScalarType(component.asType().toString())) {
                error(ProcessorError.missingValueMappingForField(fieldName, component.asType().toString(), resolved.innerTypeName()),
                      execElement);
            }
        }
    }

    private static List<FactoryGenerator.MapperColumn> applyDecodeReprs(List<FactoryGenerator.MapperColumn> columns,
                                                                        Map<String, ColumnRepr> reprs) {
        return reprs.isEmpty()
               ? columns
               : columns.stream().map(col -> liftedColumn(col, reprs)).toList();
    }

    private static FactoryGenerator.MapperColumn liftedColumn(FactoryGenerator.MapperColumn col,
                                                              Map<String, ColumnRepr> reprs) {
        var repr = reprs.get(col.fieldName());

        if (repr == null) {
            return col;
        }

        var accessor = repr.pAccessor();

        return col.withLift(accessor.method(), accessor.typeArg(), repr.liftExpr());
    }

    /// Every `@Jsonb` component of `record` whose column the table has must map to a json or jsonb column.
    private void validateJsonbComponents(ExecutableElement execElement,
                                         org.pragmatica.aether.pg.schema.model.Table table,
                                         TypeElement record) {
        for (var component : record.getEnclosedElements()) {
            if (component.getKind() != ElementKind.RECORD_COMPONENT || !isMarked(component)) {
                continue;
            }
            var name = component.getSimpleName().toString();
            var columnName = NamingConvention.toSnakeCase(name);
            table.column(columnName)
                 .map(column -> column.type())
                 .filter(pgType -> !isJsonColumn(pgType))
                 .onPresent(pgType -> error(ProcessorError.jsonbColumnMismatch(name, columnName, table.name(), pgType.name()),
                                            execElement));
        }
    }

    private static boolean isJsonColumn(PgType pgType) {
        var name = canonicalPgTypeName(pgType);
        return name.equals("json") || name.equals("jsonb");
    }

    // --- Columns the schema knows to be json/jsonb: inferred documents, String binds refused ---

    /// The names among `fieldNames` (camelCase) whose snake_case column in `table` is json/jsonb.
    private static Set<String> jsonColumnNames(List<String> fieldNames, org.pragmatica.aether.pg.schema.model.Table table) {
        var names = new HashSet<String>();
        for (var fieldName : fieldNames) {
            jsonColumn(table, NamingConvention.toSnakeCase(fieldName)).onPresent(_ -> names.add(fieldName));
        }
        return names;
    }

    private static Option<PgType> jsonColumn(org.pragmatica.aether.pg.schema.model.Table table, String columnName) {
        return table.column(columnName)
                    .map(column -> column.type())
                    .filter(QueryAnnotationProcessor::isJsonColumn);
    }

    /// CRUD bind targets on json/jsonb columns: the values of an insert or save (a record's components, or the params
    /// themselves), each named after its column, or the condition params.
    private static Set<String> crudJsonBindTargets(MethodNameParser.ParsedMethod parsed,
                                                   org.pragmatica.aether.pg.schema.model.Table table,
                                                   List<FactoryGenerator.MethodParam> rawBody) {
        if (isInsertOrSave(parsed.operation())) {
            return jsonColumnNames(rawBody.stream().map(FactoryGenerator.MethodParam::name).toList(), table);
        }
        var names = new HashSet<String>();
        var paramIdx = 0;
        for (var condition : parsed.conditions()) {
            var count = condition.operator().paramCount();
            if (count > 0 && paramIdx < rawBody.size()) {
                var name = rawBody.get(paramIdx).name();
                jsonColumn(table, condition.columnName()).onPresent(_ -> names.add(name));
            }
            paramIdx += count;
        }
        return names;
    }

    /// The CRUD params of a condition whose operator does not compare the column with one whole value.
    private static Set<String> crudOutsideWholeValue(MethodNameParser.ParsedMethod parsed,
                                                     List<FactoryGenerator.MethodParam> rawBody) {
        var names = new HashSet<String>();
        var paramIdx = 0;
        for (var condition : parsed.conditions()) {
            var end = Math.min(paramIdx + condition.operator().paramCount(), rawBody.size());
            if (!WHOLE_VALUE_OPERATORS.contains(condition.operator())) {
                for (int i = paramIdx; i < end; i++) {
                    names.add(rawBody.get(i).name());
                }
            }
            paramIdx += condition.operator().paramCount();
        }
        return names;
    }

    /// `@Query` bind targets on json/jsonb columns: parameters the syntax tree pairs with such a column, uncast.
    private static Set<String> jsonBindTargets(SqlParamPairing.Pairing pairing) {
        var names = new HashSet<String>();
        for (var pair : pairing.pairs()) {
            if (pair.cast() == SqlParamPairing.Cast.NONE) {
                jsonColumn(pair.table(), pair.column()).onPresent(_ -> names.add(pair.param()));
            }
        }
        return names;
    }

    /// The values of an insert or save, checked against their json/jsonb columns (a String is refused).
    private void validateInsertJsonBinds(ExecutableElement execElement,
                                         org.pragmatica.aether.pg.schema.model.Table table,
                                         List<FactoryGenerator.MethodParam> boundBody) {
        for (var param : boundBody) {
            var columnName = NamingConvention.toSnakeCase(param.name());
            jsonColumn(table, columnName).onPresent(pgType -> validateTypeCompatibility(execElement,
                                                                                         param.name(),
                                                                                         param.typeName(),
                                                                                         columnName,
                                                                                         table.name(),
                                                                                         pgType,
                                                                                         false));
        }
    }

    /// The `@Query` parameters the syntax tree pairs with json/jsonb columns, checked against them (a String is refused
    /// unless cast to json/jsonb; a cast to any other type is refused, since json/jsonb take no other type). A parameter
    /// inferred as a document that is also paired with another column is refused (its document cannot fill both), and
    /// so is a String the tree cannot place in an `INSERT`, `UPDATE` or `DELETE` that references a table with a
    /// json/jsonb column (its target, a `FROM`/`USING` relation, a `SELECT` source), unless it is cast: it could be
    /// bound to a json/jsonb column unseen.
    private void validateJsonPairs(ExecutableElement execElement,
                                   SqlParamPairing.Pairing pairing,
                                   List<FactoryGenerator.MethodParam> boundBody) {
        var documents = new LinkedHashMap<String, String>();
        var others = new LinkedHashMap<String, String>();
        for (var pair : pairing.pairs()) {
            var javaType = findParamType(boundBody, pair.param());
            if (javaType == null) {
                continue;
            }
            var jsonType = jsonColumn(pair.table(), pair.column());
            if (jsonType.isPresent() && pair.cast() == SqlParamPairing.Cast.OTHER) {
                error(ProcessorError.nonJsonCastOnJsonColumn(pair.param(),
                                                             pair.column(),
                                                             pair.table().name(),
                                                             jsonType.unwrap().name()),
                      execElement);
                continue;
            }
            jsonType.onPresent(pgType -> validateTypeCompatibility(execElement,
                                                                    pair.param(),
                                                                    javaType,
                                                                    pair.column(),
                                                                    pair.table().name(),
                                                                    pgType,
                                                                    pair.cast() == SqlParamPairing.Cast.JSON));
            if (jsonType.isEmpty()) {
                others.putIfAbsent(pair.param(), pair.table().name() + "." + pair.column());
            } else if (pair.cast() == SqlParamPairing.Cast.NONE) {
                documents.putIfAbsent(pair.param(), pair.table().name() + "." + pair.column());
            }
        }
        documents.forEach((param, column) -> {
            if (others.containsKey(param)) {
                error(ProcessorError.jsonAndOtherColumn(param, column, others.get(param)), execElement);
            }
        });
        if (pairing.write()) {
            pairing.relations()
                   .stream()
                   .filter(QueryAnnotationProcessor::hasJsonColumn)
                   .findFirst()
                   .ifPresent(table -> refuseUnplacedStrings(execElement, pairing, boundBody, table));
        }
    }

    private void refuseUnplacedStrings(ExecutableElement execElement,
                                       SqlParamPairing.Pairing pairing,
                                       List<FactoryGenerator.MethodParam> boundBody,
                                       org.pragmatica.aether.pg.schema.model.Table table) {
        for (var param : pairing.unplaced()) {
            var javaType = findParamType(boundBody, param);
            if (javaType != null && isString(javaType)) {
                error(ProcessorError.stringNotPlaced(param, table.name()), execElement);
            }
        }
    }

    private static boolean hasJsonColumn(org.pragmatica.aether.pg.schema.model.Table table) {
        return table.columns()
                    .stream()
                    .anyMatch(column -> isJsonColumn(column.type()));
    }

    private static TypeElement recordParamElement(ExecutableElement execElement) {
        return (TypeElement) ((DeclaredType) execElement.getParameters().getFirst().asType()).asElement();
    }


    private static List<String> extractParamNames(ExecutableElement execElement) {
        return execElement.getParameters().stream()
                                        .map(p -> p.getSimpleName().toString())
                                        .toList();
    }

    private static List<FactoryGenerator.MethodParam> extractMethodParams(ExecutableElement execElement) {
        return execElement.getParameters().stream()
                                        .map(p -> FactoryGenerator.MethodParam.simple(p.getSimpleName().toString(),
                                                                                   p.asType().toString()))
                                        .toList();
    }

    private static List<FactoryGenerator.MethodParam> reorderedParams(
    List<FactoryGenerator.MethodParam> original,
    List<String> paramOrder) {
        if ( paramOrder.isEmpty()) {
        return original;}
        var result = new ArrayList<FactoryGenerator.MethodParam>();
        for ( var name : paramOrder) {
        for ( var param : original) {
        if ( param.name().equals(name)) {
            result.add(param);
            break;
        }}}
        // Add any remaining params not in the order (e.g. unused but present for compile compat)
        for ( var param : original) {
        if ( result.stream().noneMatch(p -> p.name().equals(param.name()))) {
        result.add(param);}}
        return result;
    }

    // --- Record expansion and validation ---
    /// Result of expanding record parameters into individual fields.
    private record RecordExpansionResult(List<String> fieldNames,
                                         List<FactoryGenerator.MethodParam> bodyParams,
                                         boolean hasExpansion,
                                         List<String> problems) {
        static RecordExpansionResult recordExpansionResult(Slots slots, boolean hasExpansion) {
            return new RecordExpansionResult(slots.slots().stream().map(ColumnSlot::name).toList(),
                                             slots.slots().stream().map(slot -> slot.toParam(slot.name())).toList(),
                                             hasExpansion,
                                             slots.problems());
        }
    }

    /// The input columns of a CRUD method. An INSERT/SAVE with a single record parameter takes the record's components
    /// (e.g. `user.id()`), any other INSERT/SAVE its parameters; a composite value object among them fills one column per
    /// part. The other operations take their parameters as conditions, which a composite cannot be.
    private RecordExpansionResult resolveCrudInputFields(ExecutableElement execElement, MethodNameParser.Operation operation) {
        var params = execElement.getParameters();
        if (isInsertOrSave(operation) && params.size() == 1 && isExpandable(params.getFirst())) {
            return RecordExpansionResult.recordExpansionResult(recordSlots(params.getFirst()), true);
        }
        var direct = Slots.merged(params.stream()
                                        .map(param -> slotsOf(param, param.getSimpleName().toString()))
                                        .toList());
        return RecordExpansionResult.recordExpansionResult(isInsertOrSave(operation)
                                                           ? direct.withColumnClashes("Method '" + execElement.getSimpleName() + "'")
                                                           : Slots.slots(direct.slots(), compositeConditions(params)),
                                                           false);
    }

    private static List<String> compositeConditions(List<? extends VariableElement> params) {
        return params.stream()
                     .filter(param -> compositeDescriptor(param).isPresent())
                     .map(param -> ProcessorError.compositeCondition(param.getSimpleName().toString()))
                     .toList();
    }

    /// Whether `param` is a record whose components are written to their own columns: not a value bound whole, and not a
    /// composite value object, whose columns are its parts.
    private boolean isExpandable(VariableElement param) {
        return isRecordType(param) && !isBoundWhole(param) && compositeDescriptor(param).isEmpty();
    }

    /// Expands record parameters in @Query SQL (INSERT VALUES and UPDATE SET patterns). `numberedNames` lists the expanded
    /// fields in the order of the `$1`..`$n` the expansion wrote for them.
    private record QueryExpansionResult(String sql,
                                        List<String> allParamNames,
                                        List<FactoryGenerator.MethodParam> bodyParams,
                                        List<String> numberedNames,
                                        List<String> problems){}

    private QueryExpansionResult expandRecordParams(
    ExecutableElement execElement,
    String sql,
    List<FactoryGenerator.MethodParam> originalParams,
    List<String> originalParamNames) {
        var expandedSql = sql;
        var insertNamesColumns = insertNamesColumns(sql, originalParamNames);
        var allParamNames = new ArrayList<String>();
        var bodyParams = new ArrayList<FactoryGenerator.MethodParam>();
        var existingPositions = new LinkedHashMap<String, Integer>();
        var problems = new ArrayList<String>();
        for ( int paramIdx = 0; paramIdx < originalParams.size(); paramIdx++) {
            var param = originalParams.get(paramIdx);
            var paramElement = execElement.getParameters().get(paramIdx);
            if ( !isExpandable(paramElement)) {
                for (var slot : slotsOf(paramElement, param.name()).slots()) {
                    allParamNames.add(slot.name());
                    bodyParams.add(slot.toParam(slot.name()));
                }
                continue;
            }
            var recordParamName = param.name();
            var recordSlots = recordSlots(paramElement);
            var slots = recordSlots.slots();
            var recordFields = slots.stream().map(slot -> new QueryRewriter.RecordField(bindName(execElement, paramElement, slot.name()),
                                                                                        NamingConvention.toSnakeCase(slot.name())))
                                            .toList();
            var expanded = tryExpandRecord(expandedSql, recordParamName, recordFields, existingPositions, insertNamesColumns);
            if ( expanded != null) {
                expandedSql = expanded.sql();
                problems.addAll(recordSlots.problems());
                for ( int i = 0; i < slots.size(); i++) {
                    var bindName = expanded.fieldNames().get(i);
                    allParamNames.add(bindName);
                    existingPositions.put(bindName, existingPositions.size() + 1);
                    bodyParams.add(slots.get(i).toParam(bindName));
                }
            } else


            {
                allParamNames.add(param.name());
                bodyParams.add(param);
            }
        }
        return new QueryExpansionResult(expandedSql, allParamNames, bodyParams, List.copyOf(existingPositions.keySet()), problems);
    }

    /// The name an expanded record field is bound under. It is the field's own name, unless another parameter, or a field
    /// of another expanded record, has that name too: `:id` always means the parameter `id`, never the record's field, so
    /// the field is then named `request.id` and the two values keep separate placeholders.
    private String bindName(ExecutableElement execElement, VariableElement recordParam, String fieldName) {
        var shared = execElement.getParameters().stream()
                                .filter(other -> !other.equals(recordParam))
                                .anyMatch(other -> bindsName(other, fieldName));

        return shared
               ? recordParam.getSimpleName() + "." + fieldName
               : fieldName;
    }

    private boolean bindsName(VariableElement param, String name) {
        var ownName = param.getSimpleName().toString();
        var expanded = isExpandable(param)
                       ? recordSlots(param).slots()
                       : List.<ColumnSlot>of();

        return ownName.equals(name) || Stream.concat(slotsOf(param, ownName).slots().stream(), expanded.stream())
                                             .anyMatch(slot -> slot.name().equals(name));
    }

    /// An `INSERT` that names its columns keeps a record parameter as one bound value: expanding it would add a second
    /// column list, which can only fail to parse. Read off the syntax tree, so a comment is never taken for the list.
    private boolean insertNamesColumns(String sql, List<String> paramNames) {
        return sqlParseCache.computeIfAbsent(QueryRewriter.rewriteNamedParams(sql, paramNames).sql(), sqlParser::parseCst)
                            .fold(_ -> false, SqlParamPairing::insertNamesColumns);
    }

    private record ExpandedRecord(String sql, List<String> fieldNames){}

    private static ExpandedRecord tryExpandRecord(
    String sql,
    String recordParamName,
    List<QueryRewriter.RecordField> recordFields,
    LinkedHashMap<String, Integer> existingPositions,
    boolean insertNamesColumns) {
        var insertResult = insertNamesColumns
                           ? new QueryRewriter.RewrittenQuery(sql, List.of())
                           : QueryRewriter.expandInsertRecord(sql, recordParamName, recordFields, existingPositions);
        if ( !insertResult.parameterOrder().isEmpty()) {
        return new ExpandedRecord(insertResult.sql(), insertResult.parameterOrder());}
        var updateResult = QueryRewriter.expandUpdateRecord(sql, recordParamName, recordFields, existingPositions);
        if ( !updateResult.parameterOrder().isEmpty()) {
        return new ExpandedRecord(updateResult.sql(), updateResult.parameterOrder());}
        return null;
    }

    private static boolean isInsertOrSave(MethodNameParser.Operation operation) {
        return operation == MethodNameParser.Operation.INSERT || operation == MethodNameParser.Operation.SAVE;
    }

    private boolean isRecordType(VariableElement paramElement) {
        var typeMirror = paramElement.asType();
        if ( typeMirror instanceof DeclaredType dt) {
            var element = dt.asElement();
            return element.getKind() == ElementKind.RECORD;
        }
        return false;
    }


    // --- Compile-time validation (Bug 4, #1139) ---
    /// Refuses a query whose placeholders and method parameters disagree. These are ERRORS, not warnings (#1139): a
    /// named placeholder with no parameter, or a parameter the SQL never names, generates a bind list whose length
    /// differs from the placeholder count, which Postgres rejects at the first execution. A query written with
    /// positional `$n` placeholders is checked by count instead: its highest `$n` must equal the parameter count,
    /// since `$n` binds the n-th declared parameter.
    private boolean rejectsParamMismatch(ExecutableElement execElement, String sql, List<String> availableParamNames) {
        var sqlParams = QueryRewriter.extractNamedParams(sql);

        var positional = POSITIONAL_PARAM_PATTERN.matcher(QueryRewriter.sqlCodeOnly(sql))
                                                 .results()
                                                 .mapToInt(match -> Integer.parseInt(match.group(1)))
                                                 .max();

        if (sqlParams.isEmpty()) {
            return rejectsPositionalCountMismatch(execElement, positional.orElse(0), availableParamNames.size());
        }
        if (positional.isPresent()) {
            // #1707 review: `:name` is rewritten to `$n` while an existing `$n` is left as is, so a query mixing the two
            // styles binds by an order neither check sees.
            error(ProcessorError.mixedPlaceholderStyles(), execElement);
            return true;
        }
        var availableSet = new HashSet<>(availableParamNames);
        var sqlParamSet = new HashSet<>(sqlParams);
        var rejected = false;

        for (var sqlParam : sqlParams) {
            if (!availableSet.contains(sqlParam)) {
                error(ProcessorError.parameterNotInMethod(sqlParam), execElement);
                rejected = true;
            }
        }
        for (var paramName : availableParamNames) {
            if (!sqlParamSet.contains(paramName)) {
                error(ProcessorError.unusedMethodParameter(paramName), execElement);
                rejected = true;
            }
        }
        return rejected;
    }

    private boolean rejectsPositionalCountMismatch(ExecutableElement execElement, int highest, int parameterCount) {
        if (highest != parameterCount) {
            error(ProcessorError.positionalParameterCountMismatch(highest, parameterCount), execElement);
            return true;
        }
        return false;
    }

    // --- Stage 3: Schema-aware validation ---
    /// Validates parameter types against schema column types for @Query methods.
    /// Extracts column references from WHERE/SET clauses and matches against param types.
    private void validateQueryParamTypes(
    ExecutableElement execElement,
    String sql,
    List<String> paramNames,
    List<FactoryGenerator.MethodParam> bodyParams,
    Set<String> inferred,
    Schema schema) {
        var tableName = extractTableNameFromSql(sql);
        if ( tableName == null) {
        return;}
        var tableOpt = schema.table(tableName);
        if ( tableOpt.isEmpty()) {
        return;}
        var table = tableOpt.expect("checked with isEmpty above");
        var columnRefs = extractColumnParamPairs(sql, paramNames);
        for ( var pair : columnRefs) {
            var colOpt = table.column(pair.columnName());
            // json/jsonb columns are paired off the syntax tree (validateJsonPairs).
            if ( colOpt.isEmpty() || isJsonColumn(colOpt.expect("checked with isEmpty above").type())) {
            continue;}
            var javaType = findParamType(bodyParams, pair.paramName());
            if ( javaType == null) {
            continue;}
            if ( ColumnRepr.JSON_TEXT.equals(javaType) && inferred.contains(pair.paramName())) {
                error(ProcessorError.inferredDocumentColumnMismatch(pair.paramName(),
                                                                    pair.columnName(),
                                                                    table.name(),
                                                                    colOpt.expect("checked with isEmpty above").type()
                                                                          .name()),
                      execElement);
                continue;
            }
            validateTypeCompatibility(execElement,
                                      pair.paramName(),
                                      javaType,
                                      pair.columnName(),
                                      table.name(),
                                      colOpt.expect("checked with isEmpty above").type(),
                                      false);
        }
    }

    /// Validates return type field mapping against SELECT output for @Query methods, reusing the
    /// already-parsed CST for precise, CST-based output-column resolution (via
    /// `QueryValidator.selectOutputColumnNames`). Emits warnings — never errors — since the mapping
    /// is a best-effort aid. When the SELECT output set cannot be determined precisely (parse
    /// failure, `SELECT *`, unaliased expressions, or multiple/zero SELECT cores) the check is
    /// skipped rather than warning spuriously.
    private void validateReturnTypeMapping(
    ExecutableElement execElement,
    TypeMirrorResolver.ResolvedReturn resolved,
    Result<CstNode> parsedCst) {
        if ( !resolved.needsMapper()) {
        return;}
        if ( parsedCst.isFailure()) {
        return;}
        var navOpt = CstNavigator.wrap(parsedCst.expect("checked with isFailure above"));
        if ( navOpt.isEmpty()) {
        return;}
        var selectColumnsOpt = QueryValidator.selectOutputColumnNames(navOpt.expect("checked with isEmpty above"));
        if ( selectColumnsOpt.isEmpty()) {
        return;}
        var selectColumns = selectColumnsOpt.expect("checked with isEmpty above");
        var returnFields = extractReturnFields(execElement, resolved);
        for ( var field : returnFields) {
            var columnName = NamingConvention.toSnakeCase(field.name());
            if ( !selectColumns.contains(columnName)) {
            warning(ProcessorError.returnFieldNotInSelect(field.name(), resolved.innerTypeName()),
                    execElement);}
        }
    }

    /// An output NOT PROVEN non-null that is read into a non-`Option` field fails the build (#2889). Nullability is
    /// computed per output expression from the parse tree (`OutputNullability`), never from column metadata alone.
    /// A record field is checked against the output of its name; a scalar or document method reads its single output
    /// through a non-nullable accessor, so a scalar is always checked, whatever the method's `Option` row wrapper.
    /// An `Option` field on a provably non-null output is accepted without a warning. Skipped only when the text is
    /// not exactly one analysable statement (parse failure); a `*` or output that cannot be listed or named is
    /// treated as unproven, never skipped.
    private void validateOutputNullability(
    ExecutableElement execElement,
    String methodName,
    TypeMirrorResolver.ResolvedReturn resolved,
    boolean scalar,
    Result<CstNode> parsedCst,
    Schema schema) {
        if (!resolved.needsMapper() && !scalar) {
            return;
        }
        var outputs = parsedCst.option()
                               .flatMap(CstNavigator::wrap)
                               .flatMap(nav -> OutputNullability.analyze(nav, schema));
        if (outputs.isEmpty()) {
            return;
        }
        if (scalar) {
            outputs.unwrap().stream().findFirst().ifPresent(first -> reportIfNullable(execElement, methodName, first, "the returned value"));
            return;
        }
        for (var field : extractReturnFields(execElement, resolved)) {
            validateFieldOutputs(execElement, methodName, field, outputs.unwrap());
        }
    }

    /// One record field against the select list: a name that repeats is ambiguous, whatever the field's type; a
    /// non-`Option` field must not read an output that may be NULL. An output the query leaves unnamed (or a `*`
    /// whose columns are unknown) may be what the field reads when no named output has its name, so a field no
    /// named output covers is checked against the unnamed outputs that are not proven.
    private void validateFieldOutputs(
    ExecutableElement execElement,
    String methodName,
    TypeMirrorResolver.FieldInfo field,
    List<OutputNullability.Output> outputs) {
        var columnName = NamingConvention.toSnakeCase(field.name());
        var named = outputs.stream().filter(output -> output.name().map(columnName::equals).or(false)).toList();
        if (named.size() > 1) {
            error(ProcessorError.ambiguousOutputName(methodName, columnName, named.size(), field.name()), execElement);
            return;
        }
        if (field.typeName().startsWith(OPTION_TYPE + "<")) {
            reportIfProven(execElement, methodName, field, named);
            return;
        }
        if (named.isEmpty()) {
            outputs.stream()
                   .filter(output -> output.name().isEmpty())
                   .filter(output -> !output.nullability().isNonNull())
                   .findFirst()
                   .ifPresent(output -> reportIfNullable(execElement, methodName, output, "field '" + field.name() + "'"));
            return;
        }
        reportIfNullable(execElement, methodName, named.getFirst(), "field '" + field.name() + "'");
    }

    /// An `Option` field whose named output is PROVEN non-null fails the build (#2962): declared types match proven
    /// nullability in both directions. An output that is not proven, or that no named output covers, stays accepted.
    private void reportIfProven(ExecutableElement execElement,
                                String methodName,
                                TypeMirrorResolver.FieldInfo field,
                                List<OutputNullability.Output> named) {
        if (named.size() == 1 && named.getFirst().nullability() instanceof OutputNullability.Nullability.NonNull proven) {
            var typeName = field.typeName();
            var plainType = typeName.substring(OPTION_TYPE.length() + 1, typeName.length() - 1);

            error(ProcessorError.provenNonNullToOption(methodName,
                                                       named.getFirst().name().or("(unnamed output)"),
                                                       field.name(),
                                                       proven.proof(),
                                                       plainType),
                  execElement);
        }
    }

    private void reportIfNullable(ExecutableElement execElement,
                                  String methodName,
                                  OutputNullability.Output output,
                                  String target) {
        if (output.nullability() instanceof OutputNullability.Nullability.MayBeNull nullable) {
            error(ProcessorError.nullableOutputToNonOption(methodName,
                                                           output.name().or("(unnamed output)"),
                                                           target,
                                                           nullable.reason(),
                                                           target.startsWith("field")),
                  execElement);
        }
    }

    /// A nullable table column read into a non-`Option` record field fails the build (#2795): the generated row
    /// mapper reads the field through a non-nullable accessor, so the first NULL row would fail at runtime. The check
    /// is on the column, not on the generated statement: one record serves every CRUD method of its table, and a
    /// `WHERE col IS NOT NULL` condition on one method does not make the column non-null for the others. The opposite
    /// direction (an `Option` field on a NOT NULL column) is accepted here for the same reason; `@Query` methods prove
    /// it per output (#2962). A field that names no column is reported by the select-list check, not by this one.
    private void validateNullableColumns(ExecutableElement execElement,
                                         String methodName,
                                         TypeMirrorResolver.ResolvedReturn resolved,
                                         org.pragmatica.aether.pg.schema.model.Table table) {
        if (!resolved.needsMapper()) {
            return;
        }
        for (var field : extractReturnFields(execElement, resolved)) {
            if (!field.typeName().startsWith(OPTION_TYPE + "<")) {
                reportIfColumnNullable(execElement, methodName, table, field);
            }
        }
    }

    private void reportIfColumnNullable(ExecutableElement execElement,
                                        String methodName,
                                        org.pragmatica.aether.pg.schema.model.Table table,
                                        TypeMirrorResolver.FieldInfo field) {
        table.column(NamingConvention.toSnakeCase(field.name()))
             .filter(column -> column.nullable())
             .onPresent(column -> error(ProcessorError.nullableColumnToNonOption(methodName,
                                                                                 table.name(),
                                                                                 column.name(),
                                                                                 field.name(),
                                                                                 field.typeName()),
                                        execElement));
    }

    /// Validates that columns referenced in CRUD method name conditions and orderBy exist in the table.
    private void validateCrudColumns(
    ExecutableElement execElement,
    MethodNameParser.ParsedMethod parsed,
    org.pragmatica.aether.pg.schema.model.Table table) {
        for ( var condition : parsed.conditions()) {
        if ( table.column(condition.columnName()).isEmpty()) {
        error(ProcessorError.columnNotFound(condition.columnName(), table.name()),
              execElement);}}
        for ( var orderEntry : parsed.orderBy()) {
        if ( table.column(orderEntry.columnName()).isEmpty()) {
        error(ProcessorError.columnNotFound(orderEntry.columnName(), table.name()),
              execElement);}}
    }

    /// Validates NOT NULL column coverage for INSERT/SAVE operations.
    private void validateInsertCoverage(
    ExecutableElement execElement,
    MethodNameParser.ParsedMethod parsed,
    org.pragmatica.aether.pg.schema.model.Table table,
    List<String> inputFieldNames) {
        if ( !isInsertOrSave(parsed.operation())) {
        return;}
        var inputColumnNames = inputFieldNames.stream().map(NamingConvention::toSnakeCase)
                                                     .toList();
        var missing = MethodAnalyzer.findMissingRequiredColumns(table, inputColumnNames);
        var recordTypeName = inferRecordTypeName(execElement);
        for ( var col : missing) {
        error(ProcessorError.notNullColumnMissing(col, table.name(), recordTypeName),
              execElement);}
    }

    /// Validates parameter types for CRUD method conditions against table column types. Receives
    /// the bound body params so value-object params validate as their lowered column type.
    private void validateCrudParamTypes(
    ExecutableElement execElement,
    MethodNameParser.ParsedMethod parsed,
    org.pragmatica.aether.pg.schema.model.Table table,
    List<FactoryGenerator.MethodParam> params) {
        var paramIdx = 0;
        for ( var condition : parsed.conditions()) {
            if ( condition.operator().paramCount() == 0) {
            continue;}
            if ( paramIdx >= params.size()) {
            break;}
            var colOpt = table.column(condition.columnName());
            if ( colOpt.isEmpty()) {
                paramIdx += condition.operator().paramCount();
                continue;
            }
            var param = params.get(paramIdx);
            validateTypeCompatibility(execElement,
                                      param.name(),
                                      param.typeName(),
                                      condition.columnName(),
                                      table.name(),
                                      colOpt.expect("checked with isEmpty above").type(),
                                      false);
            paramIdx += condition.operator().paramCount();
        }
    }

    /// Checks if a Java type is compatible with a PostgreSQL column type. A String on a json/jsonb column is refused (it
    /// is sent as varchar, which json/jsonb refuse) unless the SQL casts the parameter (`castInSql`).
    private void validateTypeCompatibility(
    ExecutableElement execElement,
    String paramName,
    String javaType,
    String columnName,
    String tableName,
    PgType pgType,
    boolean castInSql) {
        if (isJsonColumn(pgType) && !castInSql && isString(javaType)) {
            error(ProcessorError.stringOnJsonColumn(paramName, columnName, tableName, pgType.name()), execElement);
            return;
        }
        if (ColumnRepr.JSON_TEXT.equals(javaType)) {
            if (!isJsonColumn(pgType)) {
                error(ProcessorError.jsonbColumnMismatch(paramName, columnName, tableName, pgType.name()), execElement);
            }
            return;
        }
        var mappedOpt = TypeMapper.map(pgType);
        if ( mappedOpt.isEmpty()) {
        return;}
        var mapped = mappedOpt.expect("checked with isEmpty above");
        if ( isTypeCompatible(javaType, mapped, pgType)) {
        return;}
        error(ProcessorError.typeMismatch(paramName, javaType, columnName, tableName, pgType.name()),
              execElement);
    }

    /// Determines if a Java type is compatible with the mapped PostgreSQL type,
    /// including the safe coercions defined in the spec.
    private static boolean isTypeCompatible(String javaType, TypeMapper.JavaTypeInfo mapped, PgType pgType) {
        var normalized = normalizeJavaType(javaType);
        if ( normalized.equals(mapped.typeName()) || normalized.equals(mapped.boxedTypeName())) {
        return true;}
        var pgName = canonicalPgTypeName(pgType);
        return isSafeCoercion(normalized, pgName);
    }

    private static boolean isSafeCoercion(String javaType, String pgType) {
        return switch (pgType) {case "bigint" -> javaType.equals("long") || javaType.equals("Long") || javaType.equals("java.lang.Long") || javaType.equals("java.math.BigDecimal");case "integer" -> javaType.equals("int") || javaType.equals("Integer") || javaType.equals("java.lang.Integer") || javaType.equals("long") || javaType.equals("Long") || javaType.equals("java.lang.Long");case "numeric" -> javaType.equals("java.math.BigDecimal") || javaType.equals("double") || javaType.equals("Double") || javaType.equals("java.lang.Double");case "text", "varchar", "char", "citext", "name" -> javaType.equals("String") || javaType.equals("java.lang.String");case "boolean" -> javaType.equals("boolean") || javaType.equals("Boolean") || javaType.equals("java.lang.Boolean");case "timestamptz", "timestamp with time zone" -> javaType.equals("java.time.Instant");default -> false;};
    }

    private static boolean isString(String javaType) {
        return "String".equals(normalizeJavaType(javaType));
    }

    private static String normalizeJavaType(String javaType) {
        return switch (javaType) {case "java.lang.String" -> "String"; case "java.lang.Long" -> "Long"; case "java.lang.Integer" -> "Integer"; case "java.lang.Boolean" -> "Boolean"; case "java.lang.Double" -> "Double"; default -> javaType;};
    }

    private static String canonicalPgTypeName(PgType pgType) {
        if ( pgType instanceof PgType.BuiltinType bt) {
        return BuiltinTypes.canonicalize(bt.name());}
        return pgType.name();
    }

    // --- SQL parsing helpers for validation ---
    private static final Pattern TABLE_FROM_PATTERN =
    Pattern.compile("\\bFROM\\s+([a-zA-Z_][a-zA-Z0-9_.]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TABLE_INTO_PATTERN =
    Pattern.compile("\\bINTO\\s+([a-zA-Z_][a-zA-Z0-9_.]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TABLE_UPDATE_PATTERN =
    Pattern.compile("\\bUPDATE\\s+([a-zA-Z_][a-zA-Z0-9_.]*)", Pattern.CASE_INSENSITIVE);

    /// Extracts the main table name from SQL (heuristic).
    private static String extractTableNameFromSql(String sql) {
        var fromMatcher = TABLE_FROM_PATTERN.matcher(sql);
        if ( fromMatcher.find()) {
        return fromMatcher.group(1);}
        var intoMatcher = TABLE_INTO_PATTERN.matcher(sql);
        if ( intoMatcher.find()) {
        return intoMatcher.group(1);}
        var updateMatcher = TABLE_UPDATE_PATTERN.matcher(sql);
        if ( updateMatcher.find()) {
        return updateMatcher.group(1);}
        return null;
    }

    private static final Pattern WHERE_COLUMN_PATTERN =
    Pattern.compile("(?:WHERE|AND|OR|SET)\\s+(?:[a-zA-Z_][a-zA-Z0-9_.]*\\.)?([a-zA-Z_][a-zA-Z0-9_]*)\\s*[=<>!]+\\s*:([a-zA-Z][a-zA-Z0-9]*)",
                    Pattern.CASE_INSENSITIVE);

    private record ColumnParamPair(String columnName, String paramName){}

    /// Extracts column-name to param-name pairs from WHERE/SET clauses.
    private static List<ColumnParamPair> extractColumnParamPairs(String sql, List<String> paramNames) {
        var pairs = new ArrayList<ColumnParamPair>();
        var matcher = WHERE_COLUMN_PATTERN.matcher(sql);
        while ( matcher.find()) {
            var columnName = matcher.group(1);
            var paramName = matcher.group(2);
            if ( paramNames.contains(paramName)) {
            pairs.add(new ColumnParamPair(columnName, paramName));}
        }
        return pairs;
    }

    private static String findParamType(List<FactoryGenerator.MethodParam> params, String paramName) {
        for ( var param : params) {
        if ( param.name().equals(paramName)) {
        return param.typeName();}}
        return null;
    }

    private static String inferRecordTypeName(ExecutableElement execElement) {
        if ( execElement.getParameters().size() == 1) {
            var paramType = execElement.getParameters().getFirst()
                                                     .asType();
            if ( paramType instanceof DeclaredType dt) {
            return ((TypeElement) dt.asElement()).getSimpleName()
                                                 .toString();}
        }
        return "input record";
    }

    private Set<String> collectImports(TypeElement interfaceElement, List<FactoryGenerator.MethodInfo> methods) {
        var imports = new LinkedHashSet<String>();
        for ( var enclosed : interfaceElement.getEnclosedElements()) {
            if ( enclosed.getKind() != ElementKind.METHOD) {
                continue;
            }
            var method = (ExecutableElement) enclosed;
            collectTypeImports(method.getReturnType(), imports);
            collectReturnFieldImports(method, imports);
            for ( var param : method.getParameters()) {
                collectTypeImports(param.asType(), imports);
                if ( isRecordType(param) && compositeDescriptor(param).isEmpty()) {
                    collectComponentTypeImports((TypeElement) ((DeclaredType) param.asType()).asElement(), imports);
                }
            }
        }
        // Scalar return types: ensure the accessor's imported FQN is present (covers
        // Promise<BigDecimal>, Promise<Option<UUID>>, Promise<List<Instant>>, etc.).
        for (var methodInfo : methods) {
            methodInfo.scalarAccessor().onPresent(accessor ->
                accessor.importStatement().onPresent(imports::add));
        }
        return imports;
    }

    /// Walks a type mirror, adding import FQNs for any declared types that are not in java.lang
    /// and not members of the interface itself. Also descends into type arguments so that
    /// `Promise<Option<BigDecimal>>` produces an import for java.math.BigDecimal.
    private void collectTypeImports(javax.lang.model.type.TypeMirror mirror, Set<String> imports) {
        if ( ! (mirror instanceof DeclaredType dt)) {
            return;
        }
        var element = (TypeElement) dt.asElement();
        addImportForQualifiedName(element.getQualifiedName().toString(), imports);
        for ( var arg : dt.getTypeArguments()) {
            collectTypeImports(arg, imports);
        }
    }

    /// Imports the field types of a return record, so a value-object field's `Vo.valueMapping().lift()`
    /// reference resolves in the generated factory even when the value object lives in another
    /// package. Non-importable types (primitives, java.lang, core types) are skipped downstream.
    private void collectReturnFieldImports(ExecutableElement method, Set<String> imports) {
        var innerElement = TypeMirrorResolver.innerTypeElement(method.getReturnType());
        // A composite result is built from its parts alone; importing its component types could clash with theirs.
        if ( innerElement == null || compositeReturn(method).isPresent()) {
            return;
        }
        collectComponentTypeImports(innerElement, imports);
    }

    /// Imports a record's component types and their type arguments, so a value-object component's
    /// `Vo.valueMapping()` reference (also inside `Option<Vo>`) resolves. A document component (marked or inferred)
    /// is skipped: its codec constant names the type by its qualified name, and importing it could clash with another
    /// type of the same simple name. So is a composite value object, which generated code names the same way.
    private void collectComponentTypeImports(TypeElement record, Set<String> imports) {
        for ( var component : record.getEnclosedElements()) {
            if ( component.getKind() != ElementKind.RECORD_COMPONENT || isMarked(component) || documentElements.contains(component)
                 || compositeDescriptor(component).isPresent()) {
                continue;
            }
            addImportForQualifiedName(component.asType().toString(), imports);
            if ( component.asType() instanceof DeclaredType dt) {
                for ( var arg : dt.getTypeArguments()) {
                    collectTypeImports(arg, imports);
                }
            }
        }
    }

    private static void addImportForQualifiedName(String typeName, Set<String> imports) {
        if ( typeName == null || typeName.isEmpty()) {
            return;
        }
        // Strip generic type arguments: "java.util.List<java.util.UUID>" -> walked separately via DeclaredType path
        var baseName = typeName;
        var generic = baseName.indexOf('<');
        if ( generic >= 0) {
            baseName = baseName.substring(0, generic);
        }
        // Strip array suffix: "java.util.UUID[]" -> "java.util.UUID"
        while ( baseName.endsWith("[]")) {
            baseName = baseName.substring(0, baseName.length() - 2);
        }
        baseName = baseName.trim();
        if ( baseName.isEmpty()) {
            return;
        }
        // Skip primitives and types already imported by FactoryGenerator header
        if ( !baseName.contains(".")) {
            return;
        }
        if ( baseName.startsWith("java.lang.") && baseName.indexOf('.', "java.lang.".length()) < 0) {
            return;
        }
        // Skip pragmatica core types already provided by FactoryGenerator header
        if ( baseName.equals("org.pragmatica.lang.Option")
             || baseName.equals("org.pragmatica.lang.Unit")
             || baseName.equals("org.pragmatica.lang.Result")
             || baseName.equals("org.pragmatica.lang.Promise")
             || baseName.equals("java.util.List")) {
            return;
        }
        imports.add(baseName);
    }

    // --- SQL generation without schema (fallback) ---
    private static String generateBasicFindSql(
    MethodNameParser.ParsedMethod parsed,
    String tableName,
    List<String> selectColumns) {
        var select = selectColumns.isEmpty()
                     ? "*"
                     : String.join(", ", selectColumns);
        var sb = new StringBuilder("SELECT ").append(select)
                                             .append(" FROM ")
                                             .append(tableName);
        appendWhereClause(sb, parsed.conditions());
        appendOrderBy(sb, parsed.orderBy());
        return sb.toString();
    }

    private static String generateBasicCountSql(MethodNameParser.ParsedMethod parsed, String tableName) {
        var sb = new StringBuilder("SELECT count(*) FROM ").append(tableName);
        appendWhereClause(sb, parsed.conditions());
        return sb.toString();
    }

    private static String generateBasicExistsSql(MethodNameParser.ParsedMethod parsed, String tableName) {
        var sb = new StringBuilder("SELECT EXISTS(SELECT 1 FROM ").append(tableName);
        appendWhereClause(sb, parsed.conditions());
        sb.append(')');
        return sb.toString();
    }

    private static String generateBasicDeleteSql(MethodNameParser.ParsedMethod parsed, String tableName) {
        var sb = new StringBuilder("DELETE FROM ").append(tableName);
        appendWhereClause(sb, parsed.conditions());
        return sb.toString();
    }

    private static String generateBasicInsertSql(String tableName,
                                                 List<String> fieldNames,
                                                 MethodAnalyzer.ReturnKind returnKind) {
        var columns = fieldNames.stream().map(NamingConvention::toSnakeCase)
                                       .toList();
        var sb = new StringBuilder("INSERT INTO ").append(tableName);
        sb.append(" (").append(String.join(", ", columns))
                 .append(")");
        sb.append(" VALUES (");
        for ( int i = 0; i < columns.size(); i++) {
            if ( i > 0) {
            sb.append(", ");}
            sb.append('$').append(i + 1);
        }
        sb.append(')');
        if ( returnKind != MethodAnalyzer.ReturnKind.UNIT) {
        sb.append(" RETURNING *");}
        return sb.toString();
    }

    private static void appendWhereClause(StringBuilder sb, List<MethodNameParser.ColumnCondition> conditions) {
        if ( conditions.isEmpty()) {
        return;}
        sb.append(" WHERE ");
        var paramIdx = 1;
        for ( int i = 0; i < conditions.size(); i++) {
            if ( i > 0) {
            sb.append(" AND ");}
            var cond = conditions.get(i);
            sb.append(cond.columnName());
            switch ( cond.operator()) {
                case IS_NULL, IS_NOT_NULL -> sb.append(' ').append(cond.operator().sql());
                case BETWEEN -> {
                    sb.append(" BETWEEN $").append(paramIdx)
                             .append(" AND $")
                             .append(paramIdx + 1);
                    paramIdx += 2;
                }
                case IN -> {
                    sb.append(" IN ($").append(paramIdx)
                             .append(')');
                    paramIdx++;
                }
                default -> {
                    sb.append(' ').append(cond.operator().sql())
                             .append(" $")
                             .append(paramIdx);
                    paramIdx++;
                }
            }
        }
    }

    private static void appendOrderBy(StringBuilder sb, List<MethodNameParser.OrderByEntry> orderBy) {
        if ( orderBy.isEmpty()) {
        return;}
        sb.append(" ORDER BY ");
        for ( int i = 0; i < orderBy.size(); i++) {
            if ( i > 0) {
            sb.append(", ");}
            var entry = orderBy.get(i);
            sb.append(entry.columnName());
            if ( entry.direction() == MethodNameParser.SortDirection.DESC) {
            sb.append(" DESC");} else
            {
            sb.append(" ASC");}
        }
    }

    private void writeSourceFile(String qualifiedName, String source, Element originElement) {
        try {
            var file = processingEnv.getFiler().createSourceFile(qualifiedName, originElement);
            try (var writer = file.openWriter()) {
                writer.write(source);
            }
        } catch (IOException e) {
            error("Failed to write generated source: " + e.getMessage(), originElement);
        }
    }

    private String extractPackageName(TypeElement element) {
        var pkg = processingEnv.getElementUtils().getPackageOf(element);
        return pkg.isUnnamed()
               ? ""
               : pkg.getQualifiedName().toString();
    }

    private String extractConfigPath(TypeElement interfaceElement) {
        for ( var mirror : interfaceElement.getAnnotationMirrors()) {
            var annotationType = mirror.getAnnotationType().asElement();
            for ( var annotationOfAnnotation : annotationType.getAnnotationMirrors()) {
                var metaName = annotationOfAnnotation.getAnnotationType().toString();
                if ( metaName.endsWith("ResourceQualifier")) {
                for ( var entry : annotationOfAnnotation.getElementValues().entrySet()) {
                if ( entry.getKey().getSimpleName()
                                 .toString()
                                 .equals("config")) {
                return entry.getValue().getValue()
                                     .toString();}}}
            }
        }
        return "database";
    }

    private void runMigrationLintOnce(String configPath) {
        if (migrationsLinted.contains(configPath)) {return;}
        migrationsLinted.add(configPath);
        if (lintOptions.isOff()) {return;}
        var scripts = schemaLoader.loadMigrations(configPath);
        if (scripts.isEmpty()) {return;}
        LintRunner.runOnMigrations(processingEnv.getMessager(), scripts, lintOptions);
    }

    /// Parses and validates the rewritten SQL against the given schema. Emits ERROR
    /// diagnostics for each validation failure. Returns true when validation passed
    /// (or was skipped because no schema was available); false on parse or validation failure.
    private boolean validateRewrittenSql(ExecutableElement execElement,
                                          String methodName,
                                          String rewrittenSql,
                                          Option<Schema> schemaOpt) {
        if (schemaOpt.isEmpty()) {return true;}
        var parsed = sqlParseCache.computeIfAbsent(rewrittenSql, sqlParser::parseCst);
        if (parsed.isFailure()) {
            var detail = parsed.fold(cause -> cause.message(), _ -> "");
            error(ProcessorError.sqlParseFailed(methodName, detail), execElement);
            return false;
        }
        var cst = parsed.expect("checked with isFailure above");
        var result = QueryValidator.queryValidator(schemaOpt.expect("checked with isEmpty above")).validate(cst);
        if (result.hasErrors()) {
            for (var err : result.errors()) {
                ValidationErrorBridge.emit(processingEnv.getMessager(), execElement, err);
            }
            return false;
        }
        LintRunner.runOnQuery(processingEnv.getMessager(), execElement, cst, lintOptions);
        return true;
    }

    private void note(String message, Element element) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE, message, element);
    }

    private void warning(String message, Element element) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING, message, element);
    }

    private void error(String message, Element element) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message, element);
    }
}
