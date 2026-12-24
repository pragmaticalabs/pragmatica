### Changed (2026-12-16 — #3752: bump external dependencies, one pin each, and a weekly pins report)
- **Dependencies moved to the newest stable of their line** (Maven Central, 2026-12-16): Netty 4.2.18 -> 4.2.22.Final (4.2.x
  only), Micrometer 1.16.1 -> 1.18.0, Jackson 3.1.0 -> 3.3.1 (jackson-annotations 2.21 -> 2.23), jOOQ 3.21.1 -> 3.21.10,
  PostgreSQL JDBC 42.7.5/42.7.8 -> 42.7.15, HikariCP 7.0.2 -> 7.1.0, kafka-clients 4.1.2 -> 4.4.0, log4j2 2.24.3 -> 2.26.1,
  SLF4J 2.0.17 -> 2.0.20, ASM 9.9.1 -> 9.11.1. Testcontainers 2.x, JUnit 6 and Netty 5 are majors and stay out.
- **Every version is pinned once**, in the root pom: `integrations/metrics` built against Micrometer 1.14.2 and jbct against ASM 9.8,
  picocli 4.7.6, JUnit 5.11.4, AssertJ 3.27.3 (and `aether/pom.xml` held picocli 4.7.6) while the rest of the reactor used the root's
  versions; the module-level duplicates are gone, as are the PostgreSQL and HikariCP literals. `compile-testing` is one pin (0.23.0).
- **A weekly `dependency-pins` workflow** (`tools/dependency-pins.py report`) lists the pins behind the newest stable release and
  fails when a dependency or version property is pinned at two versions. [verified: `tools/test_dependency_pins.py`; run
  against the pre-change base it reports 14 double pins and exits 1, against this head it exits 0]
- **Netty 4.2.21 fixed its UTF-8 encoder** for an unpaired high surrogate followed by a non-ASCII char; the slice wire bytes are
  unchanged (our encoder is the JDK's), and the codec test now pins that Netty agrees. [verified: `SliceCodecTest`]
- **Jackson 3.2 reads an absent primitive creator property as zero**, where 3.1 refused it like an explicit `null`; a request body
  that left out a primitive field (`expectedVersion` on scale and upgrade) would have decoded as `0`. The JSON mapper builder now adds
  `StrictPrimitivesModule` to every mapper it builds, so an absent `long`, `int` or `boolean` is refused again (wrapper types are
  untouched). [verified: `StrictPrimitivesTest`, `ApplyConfigRequestDecodeTest`, `ClusterConfigRoutesScaleFenceTest`, `ClusterConfigRoutesUpgradeFenceTest`]
- **Jackson 3.2 skips an unknown member of a final type without buffering it** (databind#5897), so Jackson no longer measures a skipped
  string at all, nor a skipped number's text before its text buffer grows (200 characters); the generated JSON codecs follow: a skipped
  number's text is no longer held to `maxStringLength` (its digits still are held to `maxNumberLength`), and a skipped string stays
  unmeasured at any length. The `OptionsConformanceTest` pin that Jackson refuses a 500-character skipped string is now an agreement.
  [verified: `OptionsConformanceTest`, `JsonReaderOptionsTest`]
