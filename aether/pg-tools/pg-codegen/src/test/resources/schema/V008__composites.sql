CREATE TABLE offers (
    id BIGINT PRIMARY KEY,
    price_amount NUMERIC(19, 2) NOT NULL,
    price_currency TEXT NOT NULL,
    discount_amount NUMERIC(19, 2),
    discount_currency TEXT
);

CREATE TABLE bookings (
    seat_number INTEGER NOT NULL,
    seat_label TEXT,
    spare_number INTEGER,
    spare_label TEXT
);

CREATE TABLE entries (
    id BIGINT PRIMARY KEY,
    seat JSONB NOT NULL
);

CREATE TABLE notes (
    note_title TEXT,
    note_text TEXT
);

CREATE TABLE tags (
    tag_name TEXT NOT NULL,
    tag_digest BYTEA NOT NULL
);

CREATE TABLE spans (
    span_low INTEGER NOT NULL,
    span_high INTEGER NOT NULL,
    other_low INTEGER,
    other_high INTEGER
);

CREATE TABLE invoices (
    id BIGINT PRIMARY KEY,
    total_amount NUMERIC(19, 4) NOT NULL,
    total_currency TEXT NOT NULL,
    refund_amount NUMERIC(19, 4),
    refund_currency TEXT
);
