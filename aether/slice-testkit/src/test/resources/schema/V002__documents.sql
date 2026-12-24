CREATE TABLE IF NOT EXISTS documents (
    id     BIGINT PRIMARY KEY,
    tags   JSONB NOT NULL,
    ints   JSONB NOT NULL,
    longs  JSONB NOT NULL,
    flags  JSONB NOT NULL,
    items  JSONB NOT NULL,
    labels JSONB NOT NULL
);
