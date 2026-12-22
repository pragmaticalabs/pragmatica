package org.pragmatica.aether.pg.codegen.processor;

/// #3969: the persistence interfaces whose documents are lists and maps, shared by the compile-level and the
/// live-PostgreSQL tests. [#MARKED] marks every document; [#INFERRED] has no marker, the schema decides.
final class CollectionFixtures {
    private CollectionFixtures() {}

    private static final String IMPORTS = """
        import java.util.List;
        import java.util.Map;

        import org.pragmatica.aether.pg.codegen.annotation.Jsonb;
        import org.pragmatica.aether.pg.codegen.annotation.Query;
        import org.pragmatica.aether.pg.codegen.annotation.Table;
        import org.pragmatica.aether.resource.db.PgSql;
        import org.pragmatica.lang.Option;
        import org.pragmatica.lang.Promise;
        import org.pragmatica.lang.Unit;

        record Tag(String name) { static Tag tag(String name) { return new Tag(name); } }

        enum Color { RED }
        """;

    private static final String COMPONENTS = "long id, %1$s List<String> tags, %1$s List<Integer> ints, %1$s List<Long> longs, "
                                             + "%1$s List<Boolean> flags, %1$s List<Tag> items, %1$s Map<String, String> labels, "
                                             + "%1$s Option<List<String>> extra";

    static final String MARKED = "package test;\n\n" + IMPORTS + """

        %s

        @PgSql
        public interface BagRepo {
            @Table(CollectionRow.class)
            Promise<Unit> insert(CollectionRow row);

            @Table(CollectionRow.class)
            Promise<Option<CollectionRow>> findById(long id);

            @Query("SELECT count(*) AS count FROM collections WHERE tags = :tags")
            Promise<Long> countByTags(@Jsonb List<String> tags);

            @Query("SELECT count(*) AS count FROM loose_docs WHERE doc = :doc")
            Promise<Long> countNested(@Jsonb List<List<String>> doc);

            @Query("SELECT count(*) AS count FROM loose_docs WHERE doc = :doc")
            Promise<Long> countColors(@Jsonb List<Color> doc);

            @Jsonb
            @Query("SELECT extra FROM collections WHERE id = :id")
            Promise<Option<List<String>>> extraOf(long id);

            @Jsonb
            @Query("SELECT doc FROM loose_docs WHERE id = :id")
            Promise<Map<String, List<Tag>>> required(long id);

            @Jsonb
            @Query("SELECT labels FROM collections WHERE id = :id")
            Promise<Option<Map<String, String>>> labelsOf(long id);

            @Jsonb
            @Query("SELECT items FROM collections ORDER BY id")
            Promise<List<List<Tag>>> allItems();

            @Jsonb
            @Query("SELECT doc FROM loose_docs WHERE id = :id")
            Promise<Option<Map<String, List<Tag>>>> grouped(long id);

            @Query("SELECT id, doc FROM loose_docs WHERE id = :id")
            Promise<Option<Loose>> loose(long id);
        }
        """.formatted(TestCompilationHelper.rowRecord("CollectionRow", COMPONENTS.formatted("@Jsonb"))
                      + "\n" + TestCompilationHelper.rowRecord("Loose", "long id, @Jsonb List<String> doc"));

    static final String INFERRED = "package inferred;\n\n" + IMPORTS + """

        %s

        @PgSql
        public interface BagRepo {
            @Table(CollectionRow.class)
            Promise<Unit> insert(CollectionRow row);

            @Table(CollectionRow.class)
            Promise<Option<CollectionRow>> findById(long id);

            @Table(CollectionRow.class)
            Promise<List<CollectionRow>> findByTags(List<String> tags);

            @Query("SELECT count(*) AS count FROM collections WHERE labels = :labels")
            Promise<Long> countByLabels(Map<String, String> labels);
        }
        """.formatted(TestCompilationHelper.rowRecord("CollectionRow", COMPONENTS.formatted("")));
}
