# What the JBCT gate examines (and what it deliberately does not)

A green `JBCT format + lint gate` says nothing about a module the gate does not examine. This page is the list of
what it examines, and the reason for every module it does not. The table below is **generated from the poms** by
`tools/jbct-gate-coverage.py`; CI runs `python3 tools/jbct-gate-coverage.py check-docs`, which fails when the table is
stale or when a module is outside the gate with no reason in `tools/jbct-gate-exclusions.txt`. No module is outside the
gate merely because nobody noticed: an unexplained exclusion fails the build.

## What CI runs

| CI step (`.github/workflows/ci.yml`) | Command | Reaches |
|---|---|---|
| `JBCT format + lint gate` | `mvn org.pragmatica-lite:jbct-maven-plugin:check -B -pl '!jbct'` | the default reactor (step `default` below), minus the `jbct` aggregator pom itself |
| `JBCT format + lint gate, forge-tests` | `mvn ...:check -B -Pwith-e2e -pl aether/forge/forge-tests` | the one module the `with-e2e` profile adds that has sources (step `with-e2e`) |
| `JBCT check standalone test blueprints and examples` | `mvn -B jbct:check -f <pom>` per `aether/tests/blueprints/*/pom.xml`, `examples/url-shortener`, `examples/url-shortener-v2` | the poms no `<modules>` list reaches (step `standalone`) |

Three facts per module decide what a run does, and none of them is visible in the command line:

1. **`jbct.skip`**, effective down the parent chain. The root pom defaults it to `true` (the linter is built from this
   repository, so a gate inside the bootstrap of its own build would be a reactor cycle). Every module inherits that
   unless a pom on its chain sets `false`: `aether/pom.xml` and `integrations/pom.xml` do, so their trees are gated;
   a module outside them runs the goal, prints `Skipping JBCT check` and exits green.
2. **Main sources.** The goal examines `src/main/java`. A module with only test sources examines nothing unless
   `jbct.includeTests` is `true` (policy: it is not flipped globally, see #880: that would turn hundreds of known
   findings into a red gate at once). A not-skipped module with test files, no main files and `includeTests=false`
   logs `JBCT check examined NOTHING in <module>` and exits green: status **VACUOUS**.
3. **File filters.** The root `jbct.toml` `[files]` excludes and `maxFileSize` (default 1 MB) drop files before the count
   `Running JBCT check on N Java file(s)` is printed. Those files are examined by nobody; the second table lists
   them, and the reason for each is the comment beside it in `jbct.toml`.

Statuses in the table:

| Status | Meaning |
|---|---|
| GATED | the goal runs and examines the sources (column "Main" and "Test" say which; the counts are computed, never stored here) |
| SKIPPED | the module has Java files and `jbct.skip` is `true`: examined by nothing. Needs a reason below |
| VACUOUS | not skipped, but only test sources and `includeTests=false`: the goal runs and examines nothing. Needs a reason |
| PROFILE-ONLY | only a Maven profile that no CI step activates adds the module: the gate never sees it. Needs a reason |
| NO-SOURCES | an aggregator, or a module with no Java: nothing to examine, nothing to explain |

## The list

<!-- BEGIN GENERATED: python3 tools/jbct-gate-coverage.py table -->

| Module | Artifact | Step | Main sources examined | Test sources examined | Status | Why not (when not GATED) |
|---|---|---|---|---|---|---|
| . | pragmatica | default | - | - | NO-SOURCES |  |
| aether | aether | default | - | - | NO-SOURCES |  |
| aether/aether-config | aether-config | default | yes | no | GATED |  |
| aether/aether-control | aether-control | default | yes | no | GATED |  |
| aether/aether-deployment | aether-deployment | default | yes | no | GATED |  |
| aether/aether-dht | aether-dht | default | yes | no | GATED |  |
| aether/aether-invoke | aether-invoke | default | yes | no | GATED |  |
| aether/aether-management-api | aether-management-api | default | yes | no | GATED |  |
| aether/aether-metrics | aether-metrics | default | yes | no | GATED |  |
| aether/aether-setup | aether-setup | default | yes | no | GATED |  |
| aether/aether-storage | aether-storage | default | yes | no | GATED |  |
| aether/aether-stream | aether-stream | default | yes | no | GATED |  |
| aether/cli | cli | default | yes | no | GATED |  |
| aether/db-migrations | db-migrations | default | yes | no | GATED |  |
| aether/dead-surface-gate | dead-surface-gate | default | - | no | VACUOUS | Test-only (27 test files, no main): a scanner of other modules' code, it owns no production code. Its parent sets `jbct.skip=false`, so the goal runs and logs `examined NOTHING`; a green result says nothing about it. rc4 includeTests run (2026-12-16, plugin rc4 rules, not the head's): 27 files examined, 25 need formatting, 60 lint errors, 77 warnings; red. |
| aether/e2e-tests/echo-slice | echo-slice | default | yes | - | GATED |  |
| aether/e2e-tests/echo-slice-v2 | echo-slice-v2 | default | yes | - | GATED |  |
| aether/e2e-tests/versioned-slice | versioned-slice | default | yes | - | GATED |  |
| aether/ember | ember | default | yes | no | GATED |  |
| aether/environment | environment | default | - | - | NO-SOURCES |  |
| aether/environment-integration | environment-integration | default | yes | no | GATED |  |
| aether/environment/aws | environment-aws | default | yes | no | GATED |  |
| aether/environment/azure | environment-azure | default | yes | no | GATED |  |
| aether/environment/docker | environment-docker | default | yes | no | GATED |  |
| aether/environment/gcp | environment-gcp | default | yes | no | GATED |  |
| aether/environment/hetzner | environment-hetzner | default | yes | no | GATED |  |
| aether/forge | forge | default | - | - | NO-SOURCES |  |
| aether/forge/forge-api | forge-api | default | yes | no | GATED |  |
| aether/forge/forge-core | forge-core | default | yes | no | GATED |  |
| aether/forge/forge-load | forge-load | default | yes | no | GATED |  |
| aether/forge/forge-simulator | forge-simulator | default | yes | no | GATED |  |
| aether/http-handler-api | http-handler-api | default | yes | no | GATED |  |
| aether/http-routing-adapter | http-routing-adapter | default | yes | no | GATED |  |
| aether/http-security | http-security | default | yes | no | GATED |  |
| aether/node | node | default | yes | no | GATED |  |
| aether/pg-tools | aether-pg-tools | default | - | - | NO-SOURCES |  |
| aether/pg-tools/pg-codegen | pg-codegen | default | yes | no | GATED |  |
| aether/pg-tools/pg-maven-plugin | pg-maven-plugin | default | yes | - | GATED |  |
| aether/pg-tools/pg-parser | pg-parser | default | yes | no | GATED |  |
| aether/pg-tools/pg-schema | pg-schema | default | yes | no | GATED |  |
| aether/pg-tools/pg-test-corpus | pg-test-corpus | default | - | - | NO-SOURCES |  |
| aether/pg-tools/sql-splitter | sql-splitter | default | yes | no | GATED |  |
| aether/resource | resource | default | - | - | NO-SOURCES |  |
| aether/resource/api | resource-api | default | yes | no | GATED |  |
| aether/resource/db-async | resource-db-async | default | yes | no | GATED |  |
| aether/resource/db-jdbc | resource-db-jdbc | default | yes | no | GATED |  |
| aether/resource/db-jooq | resource-db-jooq | default | yes | no | GATED |  |
| aether/resource/db-jooq-api | resource-db-jooq-api | default | yes | - | GATED |  |
| aether/resource/db-jooq-async | resource-db-jooq-async | default | yes | no | GATED |  |
| aether/resource/db-jooq-r2dbc | resource-db-jooq-r2dbc | default | yes | no | GATED |  |
| aether/resource/db-r2dbc | resource-db-r2dbc | default | yes | no | GATED |  |
| aether/resource/durable-entity | resource-durable-entity | default | yes | no | GATED |  |
| aether/resource/durable-entity-pg | resource-durable-entity-pg | default | yes | no | GATED |  |
| aether/resource/http | resource-http | default | yes | no | GATED |  |
| aether/resource/interceptors | resource-interceptors | default | yes | no | GATED |  |
| aether/resource/json | resource-json | default | yes | no | GATED |  |
| aether/resource/notification | resource-notification | default | yes | no | GATED |  |
| aether/resource/scheduler-pg | resource-scheduler-pg | default | yes | no | GATED |  |
| aether/resource/services | resource-services | default | - | - | NO-SOURCES |  |
| aether/resource/services/artifact-repo | artifact-repo | default | yes | no | GATED |  |
| aether/slice | slice | default | yes | no | GATED |  |
| aether/slice-annotations | slice-annotations | default | yes | - | GATED |  |
| aether/slice-api | slice-api | default | yes | no | GATED |  |
| aether/slice-testkit | slice-testkit | default | yes | no | GATED |  |
| cli-docs-gate | cli-docs-gate | default | - | - | SKIPPED | Test-only (4 test files, no main): diffs the live CLI specs against the Markdown. `jbct.skip` is inherited `true` from the root pom, so the goal prints `Skipping JBCT check`. Not gated because `includeTests` is not flipped globally (#880). rc4 includeTests run (2026-12-16, plugin rc4 rules, not the head's): 4 files examined, 4 need formatting, 9 lint errors, 58 warnings; red. |
| core | core | default | yes | no | GATED |  |
| examples | examples | default | - | - | NO-SOURCES |  |
| examples/banking | banking | default | - | - | NO-SOURCES |  |
| examples/banking/account | banking-account | default | yes | no | GATED |  |
| examples/banking/exchange | banking-exchange | default | yes | - | GATED |  |
| examples/banking/fraud | banking-fraud | default | yes | - | GATED |  |
| examples/banking/shared | banking-shared | default | yes | - | GATED |  |
| examples/banking/transfer | banking-transfer | default | yes | no | GATED |  |
| examples/catalog | catalog | default | yes | no | GATED |  |
| examples/comprehensive-persistence | comprehensive-persistence | default | yes | no | GATED |  |
| examples/ecommerce | ecommerce | default | - | - | NO-SOURCES |  |
| examples/ecommerce/fulfillment | fulfillment | default | yes | - | GATED |  |
| examples/ecommerce/inventory | inventory | default | yes | - | GATED |  |
| examples/ecommerce/payment | payment | default | yes | - | GATED |  |
| examples/ecommerce/place-order | place-order | default | yes | no | GATED |  |
| examples/ecommerce/pricing | pricing | default | yes | - | GATED |  |
| examples/ecommerce/shared | shared | default | yes | - | GATED |  |
| examples/jooq-xml-showcase | jooq-xml-showcase | default | - | - | NO-SOURCES |  |
| examples/notification-hub | notification-hub | default | - | - | NO-SOURCES |  |
| examples/notification-hub/notification-analytics | notification-hub-notification-analytics | default | yes | - | GATED |  |
| examples/notification-hub/notification-emailer | notification-hub-notification-emailer | default | yes | - | GATED |  |
| examples/notification-hub/notification-service | notification-hub-notification-service | default | yes | - | GATED |  |
| examples/pg-showcase | pg-showcase | default | yes | - | GATED |  |
| examples/pragmatica-lite | examples-pragmatica-lite | default | - | - | SKIPPED | `jbct.skip` inherited `true` from the root pom. 9 main files; rc4 forced run: 31 lint errors in this module. Not gated until those are fixed. |
| examples/pricing-engine | pricing-engine | default | yes | - | GATED |  |
| examples/step-composition | step-composition | default | yes | - | GATED |  |
| generated-project-gate | generated-project-gate | default | - | - | SKIPPED | Test-only (3 test files, no main); `jbct.skip` inherited `true`. The module itself runs each generated project's own format-check and lint (#1998), which is the gate that matters for what it produces. Not gated because `includeTests` is not flipped globally. rc4 includeTests run (2026-12-16, plugin rc4 rules, not the head's): 3 files examined, 3 need formatting, 6 lint errors, 18 warnings; red. |
| integrations | integrations | default | - | - | NO-SOURCES |  |
| integrations/cloud | cloud | default | - | - | NO-SOURCES |  |
| integrations/cloud/aws | aws | default | yes | no | GATED |  |
| integrations/cloud/azure | azure | default | yes | no | GATED |  |
| integrations/cloud/gcp | gcp | default | yes | no | GATED |  |
| integrations/cloud/hetzner | hetzner | default | yes | no | GATED |  |
| integrations/cluster | cluster | default | yes | no | GATED |  |
| integrations/config | config | default | - | - | NO-SOURCES |  |
| integrations/config/config-service | config-service | default | yes | no | GATED |  |
| integrations/config/toml | toml | default | yes | no | GATED |  |
| integrations/consensus | consensus | default | yes | no | GATED |  |
| integrations/db | db | default | - | - | NO-SOURCES |  |
| integrations/db/jdbc | jdbc | default | yes | no | GATED |  |
| integrations/db/jooq | jooq | default | yes | no | GATED |  |
| integrations/db/jooq-r2dbc | jooq-r2dbc | default | yes | no | GATED |  |
| integrations/db/jpa | jpa | default | yes | no | GATED |  |
| integrations/db/postgres-async | postgres-async | default | yes | no | GATED |  |
| integrations/db/postgres-r2dbc-adapter | postgres-r2dbc-adapter | default | yes | no | GATED |  |
| integrations/db/r2dbc | r2dbc | default | yes | no | GATED |  |
| integrations/dht | dht | default | yes | no | GATED |  |
| integrations/dht-api | dht-api | default | yes | no | GATED |  |
| integrations/email-http | email-http | default | yes | no | GATED |  |
| integrations/http-routing | http-routing | default | yes | no | GATED |  |
| integrations/json | json | default | - | - | NO-SOURCES |  |
| integrations/json/jackson | jackson | default | yes | no | GATED |  |
| integrations/kafka-client | kafka-client | default | yes | no | GATED |  |
| integrations/messaging | messaging | default | yes | no | GATED |  |
| integrations/metrics | metrics | default | - | - | NO-SOURCES |  |
| integrations/metrics/micrometer | micrometer | default | yes | no | GATED |  |
| integrations/net | net | default | - | - | NO-SOURCES |  |
| integrations/net/http-client | http-client | default | yes | no | GATED |  |
| integrations/net/http-server | http-server | default | yes | no | GATED |  |
| integrations/net/http-types | http-types | default | yes | no | GATED |  |
| integrations/net/redis | redis | default | yes | no | GATED |  |
| integrations/net/smtp | smtp | default | yes | no | GATED |  |
| integrations/net/tcp | tcp | default | yes | no | GATED |  |
| integrations/serialization | serialization | default | - | - | NO-SOURCES |  |
| integrations/serialization/api | serialization-api | default | yes | no | GATED |  |
| integrations/serialization/codec-processor | serialization-codec-processor | default | yes | no | GATED |  |
| integrations/serialization/json | serialization-json | default | yes | no | GATED |  |
| integrations/serialization/json-codegen | serialization-json-codegen | default | yes | - | GATED |  |
| integrations/serialization/json-tests | serialization-json-tests | default | - | no | VACUOUS | Test-only (26 test files, no main) inside the gated integrations tree: the goal runs and logs `examined NOTHING`, so a green result says nothing about it. Left out because `includeTests` is not flipped globally (#880). rc4 includeTests run (2026-12-16, plugin rc4 rules, not the head's): 26 files examined, 21 need formatting, 32 lint errors, 270 warnings; red. |
| integrations/statemachine | statemachine | default | yes | no | GATED |  |
| integrations/storage | storage | default | yes | no | GATED |  |
| integrations/swim | swim | default | yes | no | GATED |  |
| integrations/utility | utility | default | yes | no | GATED |  |
| integrations/xml | xml | default | - | - | NO-SOURCES |  |
| integrations/xml/jackson-xml | jackson-xml | default | yes | no | GATED |  |
| jbct | jbct-parent | default | - | - | NO-SOURCES |  |
| jbct/jbct-async-check | jbct-async-check | default | yes | no | GATED |  |
| jbct/jbct-cli | jbct-cli | default | yes | no | GATED |  |
| jbct/jbct-core | jbct-core | default | yes | no | GATED |  |
| jbct/jbct-derive | jbct-derive | default | yes | no | GATED |  |
| jbct/jbct-format | jbct-format | default | yes | no | GATED |  |
| jbct/jbct-init | jbct-init | default | yes | no | GATED |  |
| jbct/jbct-lint | jbct-lint | default | yes | no | GATED |  |
| jbct/jbct-maven-plugin | jbct-maven-plugin | default | yes | no | GATED |  |
| jbct/jbct-parser | jbct-parser | default | yes | no | GATED |  |
| jbct/jbct-platform | jbct-platform | default | yes | no | GATED |  |
| jbct/slice-processor | slice-processor | default | yes | no | GATED |  |
| jbct/slice-processor-tests | slice-processor-tests | default | yes | no | GATED |  |
| port-bind-gate | port-bind-gate | default | - | - | SKIPPED | `jbct.skip` inherited `true` from the root pom. 4 main files; rc4 forced run: 1 file needs formatting, 0 lint errors. Not gated yet; formatting it is the whole distance. |
| script-gate | script-gate | default | - | yes | GATED |  |
| terra | terra | default | - | - | NO-SOURCES |  |
| terra/conduit-acceptance | conduit-terra | default | yes | no | GATED |  |
| terra/example-apps | terra-example-apps | default | - | - | NO-SOURCES |  |
| terra/example-apps/banking-account | terra-banking-account | default | - | - | NO-SOURCES |  |
| terra/example-apps/banking-app | terra-banking-app | default | - | - | NO-SOURCES |  |
| terra/example-apps/banking-exchange | terra-banking-exchange | default | - | - | NO-SOURCES |  |
| terra/example-apps/banking-fraud | terra-banking-fraud | default | - | - | NO-SOURCES |  |
| terra/example-apps/banking-shared | terra-banking-shared | default | - | - | NO-SOURCES |  |
| terra/example-apps/banking-transfer | terra-banking-transfer | default | - | - | NO-SOURCES |  |
| terra/example-apps/comprehensive-persistence | terra-comprehensive-persistence | default | - | - | NO-SOURCES |  |
| terra/example-apps/ecommerce-app | terra-ecommerce-app | default | - | - | NO-SOURCES |  |
| terra/example-apps/ecommerce-fulfillment | terra-ecommerce-fulfillment | default | - | - | NO-SOURCES |  |
| terra/example-apps/ecommerce-inventory | terra-ecommerce-inventory | default | - | - | NO-SOURCES |  |
| terra/example-apps/ecommerce-order | terra-ecommerce-order | default | - | - | NO-SOURCES |  |
| terra/example-apps/ecommerce-payment | terra-ecommerce-payment | default | - | - | NO-SOURCES |  |
| terra/example-apps/ecommerce-pricing | terra-ecommerce-pricing | default | - | - | NO-SOURCES |  |
| terra/example-apps/ecommerce-shared | terra-ecommerce-shared | default | - | - | NO-SOURCES |  |
| terra/example-apps/pg-showcase | terra-pg-showcase | default | - | - | NO-SOURCES |  |
| terra/example-apps/pricing-engine | terra-pricing-engine | default | - | - | NO-SOURCES |  |
| terra/example-apps/step-composition | terra-step-composition | default | - | - | NO-SOURCES |  |
| terra/example-apps/tests | terra-example-app-tests | default | - | - | SKIPPED | Test-only (1 test file, no main); `jbct.skip` inherited `true`. Its tests need the terra zip that only `package` builds. Not gated because `includeTests` is not flipped globally. rc4 includeTests run (2026-12-16, plugin rc4 rules, not the head's): 1 file examined (DatabaseApplicationsIT.java), 1 needs formatting, 23 lint errors, 32 warnings; red. |
| terra/example-apps/url-shortener | terra-url-shortener | default | - | - | NO-SOURCES |  |
| terra/example-apps/url-shortener-v2 | terra-url-shortener-v2 | default | - | - | NO-SOURCES |  |
| terra/examples | terra-examples | default | - | - | SKIPPED | `jbct.skip` inherited `true` from the root pom (the terra tree does not override it). 6 main files; rc4 forced run: 1 file needs formatting, 0 lint errors. Not gated yet. |
| terra/http | terra-http | default | - | - | SKIPPED | `jbct.skip` inherited `true` (the terra tree does not override it). 9 main files; rc4 forced run: 0 format issues, 0 lint errors (warnings only). Clean at rc4, so gating it is a one-line pom change; not done here because it changes what CI examines and the head's rules were not run on it. |
| terra/launcher | terra-launcher | default | - | - | SKIPPED | `jbct.skip` inherited `true` (the terra tree does not override it). 5 main files; rc4 forced run: 0 format issues, 0 lint errors (warnings only). Clean at rc4; gating is a one-line pom change, not done here (see terra/http). |
| terra/management | terra-management | default | yes | no | GATED |  |
| terra/maven-plugin | terra-maven-plugin | default | - | - | SKIPPED | `jbct.skip` inherited `true` (the terra tree does not override it). 2 main files; rc4 forced run: 1 file needs formatting, 0 lint errors. Not gated yet. |
| terra/runtime | terra-runtime | default | - | - | SKIPPED | `jbct.skip` inherited `true` (the terra tree does not override it). 8 main files; rc4 forced run: 0 format issues, 0 lint errors (warnings only). Clean at rc4; gating is a one-line pom change, not done here (see terra/http). |
| test-logging | test-logging | default | - | - | SKIPPED | `jbct.skip` inherited `true`. 1 examined main file (the other two are excluded in jbct.toml with reasons); rc4 forced run: 1 format issue, 3 lint errors. Not gated yet. |
| test-plan-witness | test-plan-witness | default | yes | - | GATED |  |
| testing | testing | default | yes | no | GATED |  |
| aether/e2e-tests | e2e-tests | with-e2e | - | - | NO-SOURCES |  |
| aether/forge/forge-tests | forge-tests | with-e2e | - | yes | GATED |  |
| aether/tests/blueprints/test-durable-topic | test-durable-topic | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-echo | test-echo | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-entity | test-entity | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-full | test-full | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-persistence | test-persistence | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-stream | test-stream | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-stream-acked | test-stream-acked | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-stream-consumer | test-stream-consumer | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-stream-multipart | test-stream-multipart | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-stream-repl | test-stream-repl | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-topic-tier-pub | test-topic-tier-pub | standalone | yes | - | GATED |  |
| aether/tests/blueprints/test-topic-tier-sub | test-topic-tier-sub | standalone | yes | - | GATED |  |
| examples/url-shortener | url-shortener | standalone | yes | no | GATED |  |
| examples/url-shortener-v2 | url-shortener | standalone | yes | no | GATED |  |
| aether/aether-stream-benchmark | aether-stream-benchmark | benchmark | - | - | PROFILE-ONLY | JMH benchmark (5 main files), only the `benchmark` profile adds it, which CI never activates; the aether tree sets `jbct.skip=false`, so the profile run would gate it, and pre-push-check formats and lints it on a build host (5 files, clean at ebaa..51eb8f0959). Outside the default reactor by design: it is built on demand, not by CI. |
| integrations/serialization/benchmark | serialization-benchmark | benchmark | - | - | PROFILE-ONLY | JMH benchmark (4 main files), only the `benchmark` profile adds it, which CI never activates; the integrations tree sets `jbct.skip=false`, so the profile run would gate it. Outside the default reactor by design: it is built on demand, not by CI. |
| aether/cloud-tests | cloud-tests | with-cloud-tests | - | - | PROFILE-ONLY | Test-only (7 test files, no main) and only the `with-cloud-tests` profile adds it, which CI never activates: its tests provision Hetzner cloud servers. Even with the profile the gate would examine nothing without `includeTests`. |

| jbct.toml `[files]` exclude | Module(s) it drops files from |
|---|---|
| `**/pg/codegen/processor/QueryAnnotationProcessor.java` | aether/pg-tools/pg-codegen |
| `**/pg/codegen/processor/TypeMirrorResolver.java` | aether/pg-tools/pg-codegen |
| `**/pg/codegen/processor/MethodNameParser.java` | aether/pg-tools/pg-codegen |
| `**/pg/maven/LintMojo.java` | aether/pg-tools/pg-maven-plugin |
| `**/pg/maven/GenerateMojo.java` | aether/pg-tools/pg-maven-plugin |
| `**/jbct/parser/Java25Parser.java` | jbct/jbct-parser |
| `**/src/main/java/org/pragmatica/jbct/parser/v6/**` | jbct/jbct-parser |
| `**/testlogging/RefusingHttpClient.java` | test-logging |
| `**/testlogging/SourceWalk.java` | test-logging |

<!-- END GENERATED -->

Regenerate with `python3 tools/jbct-gate-coverage.py write-docs`. Add or change a reason in
`tools/jbct-gate-exclusions.txt` (`module path | reason`); the generated table carries it.

## How the list was verified, and what it cannot do

The Maven output of the real gate matches the list. `tools/jbct-gate-coverage.py check-log LOG --only <module path>...`
compares a run's `Running JBCT check on N Java file(s)`, `Skipping JBCT check`, `examined NOTHING` and `No Java files
found` lines with what the poms and sources predict: the number of modules that examined files, the files examined, the
modules skipped, the modules that examined nothing. The CI gate runs module-parallel (`-T 1C`), so the plugin's log
lines are not adjacent to their module's banner and the comparison is on totals, not per module.

Two limits. First, the check goal built from this repository (`jbct/jbct-maven-plugin`) cannot be named on the command
line of the same invocation that builds it: Maven resolves a command-line goal's plugin before the reactor has built
it, so a run that tries to do both silently runs nothing. The verification runs used the published `1.0.0-rc4` plugin for
the file counts, skips and `examined NOTHING` lines (that machinery is the same); violation counts from such a run are
rc4's rules, not the head's. Second, the table says what is *examined*, not that the examined code is *clean*: a module
may be gated with its findings pinned to warnings in its own `jbct.toml`.

CI wiring: the `static-gates` job step `JBCT gate coverage list` runs `python3 -B -m unittest discover -s tools -p test_jbct_gate_coverage.py`
and `python3 -B tools/jbct-gate-coverage.py check-docs`, so a stale list or an exclusion without a reason fails the PR. Not wired:
piping the gate step's output into `check-log`, which would fail a run that stops examining what the list says.
