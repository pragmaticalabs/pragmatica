### Added (2026-12-22 — #3969: `@Jsonb` accepts `List` and `Map` roots)
- **`@Jsonb` accepts `List<E>` and `Map<String, V>`** (#3969): record components, method parameters and method results mapped to `json`/`jsonb` may be lists or maps, marked or inferred from the schema. Decoded lists, sets and maps inside stored documents are now unmodifiable.
