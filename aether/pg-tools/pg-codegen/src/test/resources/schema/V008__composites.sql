CREATE TABLE offers (
    id BIGINT PRIMARY KEY,
    price_amount NUMERIC(19, 2) NOT NULL,
    price_currency TEXT NOT NULL,
    discount_amount NUMERIC(19, 2),
    discount_currency TEXT
);
