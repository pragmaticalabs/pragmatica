### Fixed (2026-12-24 — #4524: transaction ordering test could read the held step before it existed)
- **`JooqR2dbcTransactionalOrderingTest` released a held step as soon as its event was recorded**, which can be before the fake publisher has stored it (NullPointerException in CI). Both held-step tests now wait for it. Test only.
