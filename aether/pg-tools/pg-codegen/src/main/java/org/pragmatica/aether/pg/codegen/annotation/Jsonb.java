// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;


/// Marks a value stored as a JSON document in a `json` or `jsonb` column. The generated factory encodes and
/// decodes it with a generated JSON codec; the declared type must be a record, an enum, a `List` or a
/// `Map<String, V>`, holding only what the codec generator supports, otherwise compilation fails with the reason.
/// A decoded `List`, `Set` or `Map` is unmodifiable, and a JSON `null` element or document fails the read.
///
/// The marker is needed only where the schema cannot tell: where it knows the column is json/jsonb (a CRUD row
/// record or condition param, a `@Query` param the SQL syntax tree pairs with the column: an `INSERT` value, a `SET`
/// item or a comparison with the column; a record expanded into `VALUES (:record)` / `SET :record`), a record, enum, `List` or
/// `Map`, or `Option` of one, is a document without it. It stays required for `@Query` results and for params, a record bound
/// whole instead of expanded included, that the tree does not pair with a known json/jsonb column: operands of `@>`,
/// function arguments, other expressions.
///
/// - On a method: the method's single result column is the document (`Promise<T>`, `Promise<Option<T>>` or
///   `Promise<List<T>>`). `Option` means zero or one row: a missing row is empty, but a row whose column is SQL NULL
///   fails the read. A nullable document is read through an `Option<T>` record component.
/// - On a method parameter: the argument is bound as the document.
/// - On a record component: that column of a row record (read or written) is the document. An `Option<T>`
///   component reads SQL NULL as empty and writes empty as NULL.
///
/// - On a record or enum declaration (#2392): the type is a JSON document wherever it is a parameter or a record
///   component, with no marker at the use site, and the processor emits a jOOQ converter for it, `<Type>JsonbConverter`
///   beside the type (a nested type is named by its flat name, `Outer_Inner`). It converts a `jsonb` column;
///   `<Type>JsonbConverter.Json` converts a `json` column. Name it as the `converter` of a jOOQ `forcedType` in the
///   code generation configuration, with the type as `userType`. The converter reads and writes through a codec
///   generated with fixed defaults, so no runtime JSON option changes a stored document. A type the codec generator
///   cannot handle fails the build naming the type and the component.
///
/// Where the column's type is known (a CRUD method's table, a `WHERE column = :param` pair) it must be `json`
/// or `jsonb`. `CLASS` retention keeps the marker visible on records compiled in another module.
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.TYPE})
public @interface Jsonb {}
