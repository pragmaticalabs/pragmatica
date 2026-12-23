-- #3969: json/jsonb columns mapped to List and Map (JsonbCollectionRootTest, JsonbCollectionPostgresRoundTripTest).
CREATE TABLE collections (
    id BIGINT PRIMARY KEY,
    tags JSONB NOT NULL,
    ints JSONB NOT NULL,
    longs JSONB NOT NULL,
    flags JSON NOT NULL,
    items JSONB NOT NULL,
    labels JSONB NOT NULL,
    extra JSONB
);

-- The live test creates `doc` without NOT NULL, to read the NULL a drifted database could hold into a plain List.
CREATE TABLE loose_docs (
    id BIGINT PRIMARY KEY,
    doc JSONB NOT NULL
);
