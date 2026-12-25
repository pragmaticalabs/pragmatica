// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

public final class ProcessorError {
    private ProcessorError() {}

    private static final String PREFIX = "[PG-VALIDATE] ";

    public static String columnNotFound(String column, String table) {
        return PREFIX + "Column '" + column + "' not found in table '" + table + "'";
    }

    public static String tableNotFound(String table) {
        return PREFIX + "Table '" + table + "' not found in schema";
    }

    public static String parameterNotInMethod(String param) {
        return PREFIX + "Parameter ':" + param + "' has no matching method parameter";
    }

    public static String unusedMethodParameter(String param) {
        return PREFIX + "Method parameter '" + param + "' is not used in the query";
    }

    public static String compositeNeedsParts(String param, String placeholders) {
        return PREFIX + "Parameter '" + param + "' is stored in several columns; bind them as " + placeholders;
    }

    public static String compositeCondition(String param) {
        return PREFIX
             + "Parameter '" + param
             + "' is stored in several columns and cannot be a condition of a derived query; use @Query and compare its columns";
    }

    public static String placeholderNamesTwoValues(String placeholder) {
        return PREFIX + "Placeholder ':" + placeholder + "' names more than one value; rename one of the parameters";
    }

    public static String columnNamedTwice(String owner, String column) {
        return PREFIX + owner + " gives more than one value for column '" + column + "'; rename one of the fields";
    }

    public static String compositeWithoutColumns(String columnsType) {
        return PREFIX + "Record " + columnsType + " has no components, so its value object has no columns";
    }

    public static String compositeColumnsInaccessible(String columnsType) {
        return PREFIX
             + "Record " + columnsType
             + " or its factory is not accessible from the repository's package, where the generated code reads it; make both public";
    }

    public static String compositePartUnsupported(String part, String type, String columnsType) {
        return PREFIX
             + "Component '" + part
             + "' of " + columnsType
             + " has type '" + type
             + "'; a column of a value object is a supported column type, a value object stored in one column, or an Option "
             + "of either, never a JSON document or a value object stored in several columns";
    }

    public static String compositeTooManyParts(String columnsType, int limit) {
        return PREFIX + columnsType
             + " has too many components to be read; a value object read from several columns has at most " + limit
             + " parts";
    }

    public static String compositeAlwaysNullable(String target, String type) {
        return PREFIX
             + "'" + target
             + "' is an Option, but every column of " + type
             + " may be NULL, so an empty Option and a value with all columns empty would be stored alike; make one column of " + type
             + " required, or drop the Option";
    }

    public static String mixedPlaceholderStyles() {
        return PREFIX + "The query mixes named (:name) and positional ($n) placeholders; use one style";
    }

    public static String positionalParameterCountMismatch(int highestPlaceholder, int parameterCount) {
        return PREFIX
             + "Positional placeholders go up to $" + highestPlaceholder
             + " but the method declares " + parameterCount
             + " parameter(s); each $n binds the n-th declared parameter";
    }

    public static String typeMismatch(String param, String javaType, String column, String table, String pgType) {
        return PREFIX
             + "Type mismatch: parameter '" + param
             + "' is " + javaType
             + " but column '" + table
             + "." + column
             + "' is " + pgType;
    }

    public static String notNullColumnMissing(String column, String table, String recordType) {
        return PREFIX + "NOT NULL column '" + column + "' has no DEFAULT and is not in " + recordType;
    }

    public static String noPrimaryKey(String table) {
        return PREFIX + "Table '" + table + "' has no PRIMARY KEY, required for save()";
    }

    public static String invalidReturnType(String methodName) {
        return PREFIX
             + "Method '" + methodName
             + "' must return Promise<T>, Promise<Option<T>>, Promise<List<T>>, Promise<Unit>, Promise<Long>, or Promise<Boolean>";
    }

    public static String unsupportedScalarReturn(String methodName, String typeName) {
        return PREFIX
             + "Method '" + methodName
             + "' returns unsupported scalar type '" + typeName
             + "'. Expected a record, Long, Boolean, String, Unit, or one of: BigDecimal, Instant, LocalDate, "
             + "LocalDateTime, LocalTime, OffsetDateTime, OffsetTime, UUID, Duration, byte[], Short, Integer, "
             + "Double, Float.";
    }

    public static String missingRecordFactory(String methodName, String recordName, String expectedSignature) {
        return PREFIX
             + "Method '" + methodName
             + "' returns row record '" + recordName
             + "', which has no type-named static factory; generated code builds records through it, never 'new'. "
             + "Declare: " + expectedSignature
             + " (return Result<" + recordName
             + "> when the record has an invariant)";
    }

    public static String recordFactoryReturnType(String methodName, String factoryName, String recordName) {
        return PREFIX
             + "Method '" + methodName
             + "': factory '" + factoryName
             + "' of row record '" + recordName
             + "' must return " + recordName
             + " or Result<" + recordName
             + ">";
    }

    public static String cannotInferTable(String methodName) {
        return PREFIX + "Cannot infer table for method '" + methodName + "'; add @Table annotation";
    }

    public static String unrecognizedMethodName(String methodName) {
        return PREFIX + "Cannot parse method name '" + methodName + "' into a CRUD operation";
    }

    public static String schemaLoadFailed(String path, String detail) {
        return PREFIX + "Failed to load schema from '" + path + "': " + detail;
    }

    public static String unlistedMigration(String fileName, String schemaPath) {
        return PREFIX
             + "Migration '" + fileName
             + "' in '" + schemaPath
             + "' is not listed in migrations.list (kept via auto-discovery)";
    }

    public static String scalarColumnNeedsAlias(String method) {
        return PREFIX
             + "Method '" + method
             + "' reads a single column, but the query's output column has no name: add an alias to the selected"
             + " expression (e.g. 'count(*) AS n') and select no '*'";
    }

    public static String returnFieldNotInSelect(String field, String recordType) {
        return PREFIX + "Field '" + field + "' in return type " + recordType + " has no matching SELECT column";
    }

    public static String nullableOutputToNonOption(String method,
                                                   String output,
                                                   String target,
                                                   String reason,
                                                   boolean fieldTarget) {
        return PREFIX
             + "Method '" + method
             + "': output '" + output
             + "' may be NULL (" + reason
             + ") but is read into " + target
             + ", which cannot hold NULL. Fix: wrap the output in COALESCE(..., <default>)" + (fieldTarget
                                                                                               ? " or declare the field as Option<T>."
                                                                                               : ".");
    }

    /// A CRUD method reads a nullable table column into a field that cannot hold NULL (#2795).
    public static String nullableColumnToNonOption(String method,
                                                   String table,
                                                   String column,
                                                   String field,
                                                   String fieldType) {
        return PREFIX
             + "Method '" + method
             + "': column '" + table
             + "." + column
             + "' is nullable but is read into field '" + field
             + "' of type " + fieldType
             + ", which cannot hold NULL. Fix: declare the field as Option<T>, or declare the column NOT NULL.";
    }

    public static String provenNonNullToOption(String method,
                                               String output,
                                               String field,
                                               String proof,
                                               String plainType) {
        return PREFIX
             + "Method '" + method
             + "': output '" + output
             + "' is proven non-null (" + proof
             + ") but field '" + field
             + "' is declared Option<" + plainType
             + ">. Declared types must match proven nullability. Fix: declare the field as the plain type " + plainType
             + ".";
    }

    public static String ambiguousOutputName(String method, String output, int count, String field) {
        return PREFIX
             + "Method '" + method
             + "': output name '" + output
             + "' appears " + count
             + " times in the select list, so field '" + field
             + "' cannot be mapped unambiguously. Fix: give each output a distinct alias.";
    }

    public static String analysisFailed(String method, String sql, String detail) {
        return PREFIX + "Method '" + method + "' could not be analysed (" + detail + "); SQL: " + sql;
    }

    public static String missingValueMappingForParam(String param, String type) {
        return PREFIX
             + "Parameter '" + param
             + "' has type '" + type
             + "' which is neither a supported column type nor a value object exposing "
             + "'static ValueMapping<" + type
             + ", P> valueMapping()'. Add a ValueMapping, use a raw column type, or mark a json/jsonb column @Jsonb.";
    }

    public static String missingValueMappingForField(String field, String type, String recordType) {
        return PREFIX
             + "Field '" + field
             + "' of return type " + recordType
             + " has type '" + type
             + "' which is neither a supported column type nor a value object exposing "
             + "'static ValueMapping<" + type
             + ", P> valueMapping()'. Add a ValueMapping, use a raw column type, or mark a json/jsonb column @Jsonb.";
    }

    public static String jsonbUnsupportedType(String target, String type, String reason) {
        return PREFIX
             + "@Jsonb target '" + target
             + "' has type '" + type
             + "' which the JSON codec generator cannot handle: " + reason
             + ". Write a 'static ValueMapping<" + type
             + ", JsonText> valueMapping()' for it and drop @Jsonb.";
    }

    public static String jsonbTypeUnsupported(String type, String reason) {
        return PREFIX
             + "@Jsonb type '" + type
             + "' cannot get a generated jOOQ converter: " + reason
             + ". Write a jOOQ Converter for it by hand and drop @Jsonb.";
    }

    public static String jsonColumnUnsupportedType(String target, String type, String reason) {
        return PREFIX
             + "'" + target
             + "' maps to a json/jsonb column, so its type '" + type
             + "' is read and written as a JSON document, which the JSON codec generator cannot handle: " + reason
             + ". Write a 'static ValueMapping<" + type
             + ", JsonText> valueMapping()' for it, or bind JsonText.";
    }

    public static String stringOnJsonColumn(String target, String column, String table, String pgType) {
        return PREFIX
             + "'" + target
             + "' is a String bound to column '" + table
             + "." + column
             + "' of type " + pgType
             + ". A String parameter is sent as varchar, which json/jsonb refuse: bind a record (a JSON document), "
             + "JsonText, or cast the parameter in the SQL (CAST(:" + target
             + " AS " + pgType
             + "))";
    }

    public static String jsonAndOtherColumn(String target, String jsonColumn, String otherColumn) {
        return PREFIX
             + "'" + target
             + "' is bound to json/jsonb column '" + jsonColumn
             + "', so it is sent as a JSON document, and also to column '" + otherColumn
             + "', which cannot take that document. Bind the other column to a parameter of its own type";
    }

    public static String stringNotPlaced(String target, String table) {
        return PREFIX
             + "'" + target
             + "' is a String used where its column cannot be determined from the SQL, in a statement on table '" + table
             + "', which has json/jsonb columns. A String parameter is sent as varchar, which json/jsonb refuse: cast it "
             + "in the SQL to the type it is meant to be (:" + target
             + "::text, CAST(:" + target
             + " AS jsonb)), or write it directly against its column";
    }

    public static String nonJsonCastOnJsonColumn(String target, String column, String table, String pgType) {
        return PREFIX
             + "'" + target
             + "' is cast to a type other than json/jsonb and bound to column '" + table
             + "." + column
             + "' of type " + pgType
             + ", which takes no other type. Cast it to " + pgType
             + " (:" + target
             + "::" + pgType
             + ") or drop the cast";
    }

    public static String inferredDocumentColumnMismatch(String target, String column, String table, String pgType) {
        return PREFIX
             + "'" + target
             + "' is sent as a JSON document (inferred from its json/jsonb column) and also maps to column '" + table
             + "." + column
             + "' of type " + pgType
             + "; a JSON document needs a json or jsonb column";
    }

    public static String jsonbColumnMismatch(String target, String column, String table, String pgType) {
        return PREFIX
             + "@Jsonb target '" + target
             + "' maps to column '" + table
             + "." + column
             + "' of type " + pgType
             + "; a JSON document needs a json or jsonb column";
    }

    public static String documentOutsideWholeValue(String target) {
        return PREFIX
             + "@Jsonb target '" + target
             + "' is one JSON document, so it binds only where a whole value is taken: an inserted or SET value, a"
             + " comparison, BETWEEN, @>, <@, IS [NOT] DISTINCT FROM or IS [NOT] NULL, not IN, ANY, LIKE or part of"
             + " an expression";
    }

    public static String jsonbMethodNeedsQuery(String methodName) {
        return PREFIX
             + "@Jsonb on method '" + methodName
             + "' marks its single result column as a JSON document, which needs @Query: "
             + "a CRUD method reads a row record (mark its json/jsonb components @Jsonb instead)";
    }

    public static String jsonbMethodReturn(String methodName) {
        return PREFIX
             + "@Jsonb method '" + methodName
             + "' must return Promise<T>, Promise<Option<T>> or Promise<List<T>> of a record or enum";
    }

    public static String sqlConnectorWithQueryAnnotation(String interfaceName) {
        return PREFIX
             + "Interface '" + interfaceName
             + "' uses @Query but its qualifier references SqlConnector, "
             + "not PgSqlConnector. Use a PgSqlConnector-based qualifier.";
    }

    public static String sqlParseFailed(String methodName, String detail) {
        return PREFIX + "SQL parse failed in '" + methodName + "': " + detail;
    }

    public static String dataModifyingCteNotSupported(String methodName) {
        return PREFIX
             + "Data-modifying CTEs are not supported in '" + methodName
             + "': a WITH clause whose body is INSERT/UPDATE/DELETE (e.g. "
             + "WITH x AS (INSERT ... RETURNING ...) SELECT ...) cannot be validated or generated. "
             + "Split the write and the read into separate methods.";
    }

    public static String columnNotFoundInQuery(String column, String table, int line, int col) {
        return PREFIX + "Column '" + column + "' not found in table '" + table + "' at SQL " + line + ":" + col;
    }

    public static String tableNotFoundInQuery(String table, int line, int col) {
        return PREFIX + "Table '" + table + "' not found in schema at SQL " + line + ":" + col;
    }

    public static String tableOrAliasNotFound(String name, int line, int col) {
        return PREFIX + "Table or alias '" + name + "' not found at SQL " + line + ":" + col;
    }

    public static String columnNotResolved(String column, int line, int col) {
        return PREFIX + "Column '" + column + "' cannot be resolved at SQL " + line + ":" + col;
    }

    public static String lintFinding(String ruleId, String message, int line, int col) {
        return "[" + ruleId + "] " + message + " at SQL " + line + ":" + col;
    }
}
