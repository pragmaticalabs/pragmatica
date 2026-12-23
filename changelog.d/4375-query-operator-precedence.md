### Fixed (2026-12-23 — #4375: `@Query` SQL with an operator after a `::type` cast was refused)
- **`x::jsonb @> y` and similar forms did not parse.** The SQL grammar now ranks operators as PostgreSQL does: `::` binds to its own operand, then unary signs, `^`, `* / %`, `+ -`, and one left-associative level for the other operators. [verified: `OperatorPrecedenceTest`, `JsonbCastOperatorGrammarTest`]
- **`||` binds looser than before**, as in PostgreSQL: `s || n + m` is `s || (n + m)`.
- **An operator the grammar does not support is named in the error** (for example `~` or `<<`), and so are `COLLATE`, `AT TIME ZONE` and `OPERATOR()`.
