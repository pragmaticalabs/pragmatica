### Removed (2026-12-19 — #4209: one lint and one format entry point)
- **`JbctFormatter` and `JbctLinter` are gone**: they only delegated to `FlowFormatter` and `CstLinter`, which are now the single entry points (`FlowFormatter.flowFormatter(config)`, `CstLinter.cstLinter(context)`). [verified: jbct/jbct-format/src/test/java/org/pragmatica/jbct/format/FlowFormatterEntryPointTest.java]
