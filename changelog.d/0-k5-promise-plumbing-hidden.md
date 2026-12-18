### Removed (audit K5: ActionableThreshold and ResultCollector leave the public API)
- **`ActionableThreshold` and `ResultCollector` are no longer public.** Both moved from `org.pragmatica.lang.utils` to package-private types in `org.pragmatica.lang`; they were `Promise` plumbing (`Promise.any`/`allOf`). Preserved on `historical/promise-plumbing`.
