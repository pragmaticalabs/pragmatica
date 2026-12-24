// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.documents;

import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;


/// Fixture slice for #3969: writes a document set through a generated `@PgSql` repository and reads it back.
@Slice
public interface DocumentArchive {
    Promise<Documents> storeMarked(Documents documents);
    Promise<Documents> storeInferred(Documents documents);

    enum ArchiveError implements Cause {
        NOT_STORED("The stored document set was not found");
        private final String message;
        ArchiveError(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    static DocumentArchive documentArchive(MarkedDocuments marked, InferredDocuments inferred) {
        record documentArchive(MarkedDocuments marked, InferredDocuments inferred) implements DocumentArchive {
            @Override
            public Promise<Documents> storeMarked(Documents documents) {
                return marked.insert(markedRow(documents))
                             .flatMap(_ -> marked.findById(documents.id()))
                             .flatMap(this::fromMarked);
            }

            @Override
            public Promise<Documents> storeInferred(Documents documents) {
                return inferred.insert(inferredRow(documents))
                               .flatMap(_ -> inferred.findById(documents.id()))
                               .flatMap(this::fromInferred);
            }

            private MarkedDocuments.DocumentRow markedRow(Documents documents) {
                return MarkedDocuments.DocumentRow.documentRow(documents.id(),
                                                               documents.tags(),
                                                               documents.ints(),
                                                               documents.longs(),
                                                               documents.flags(),
                                                               documents.items(),
                                                               documents.labels());
            }

            private InferredDocuments.DocumentRow inferredRow(Documents documents) {
                return InferredDocuments.DocumentRow.documentRow(documents.id(),
                                                                 documents.tags(),
                                                                 documents.ints(),
                                                                 documents.longs(),
                                                                 documents.flags(),
                                                                 documents.items(),
                                                                 documents.labels());
            }

            private Promise<Documents> fromMarked(Option<MarkedDocuments.DocumentRow> found) {
                return found.map(row -> Documents.documents(row.id(),
                                                            row.tags(),
                                                            row.ints(),
                                                            row.longs(),
                                                            row.flags(),
                                                            row.items(),
                                                            row.labels()))
                            .async(ArchiveError.NOT_STORED);
            }

            private Promise<Documents> fromInferred(Option<InferredDocuments.DocumentRow> found) {
                return found.map(row -> Documents.documents(row.id(),
                                                            row.tags(),
                                                            row.ints(),
                                                            row.longs(),
                                                            row.flags(),
                                                            row.items(),
                                                            row.labels()))
                            .async(ArchiveError.NOT_STORED);
            }
        }

        return new documentArchive(marked, inferred);
    }
}
