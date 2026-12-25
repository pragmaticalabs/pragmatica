### Changed (2026-12-25 — #4579: a documentation-only change runs only the document-reading tests in the test groups)
- **The four test groups ran in full on a change that touches documentation only**, and `build-and-test` waited for them.
- Under the documentation-only verdict each group now runs the tests listed in `tools/ci-doc-readers.txt` and reports that nothing else was tested; any other verdict runs everything. [verified: `tools/test_ci_docs_only.py`]
