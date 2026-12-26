# Your first Terra service

This page takes you from an empty directory to a running HTTP service with a PostgreSQL table and an API key. The `jbct` command line tool creates the project. It holds one slice, the unit Terra is built from: an interface with its operations, and a factory method that says what it needs.

**Terra is not on Maven Central yet.** Step 1 builds it from source and installs it into your local Maven repository. The version number in the sources is still `1.0.0-rc5`, so that is the version your project asks for.

You need:

- Java 25, with `JAVA_HOME` pointing at it
- Maven 3.9 or later
- Git
- Docker, from step 5 on, for PostgreSQL
- ports 8080 and 5432 free

In the outputs below, `...` stands for text that is different each time or left out.

## 1. Build Pragmatica

<!-- run -->
```sh
git clone --depth 1 --branch release-1.0.0-rc6 https://github.com/pragmaticalabs/pragmatica.git
cd pragmatica
```

The first command below builds `jbct`, the annotation processors and the Maven plugins. The second builds what this page needs from Terra.

<!-- run -->
```sh
mvn -q install -DskipTests -Djbct.skip=true -am -pl jbct/jbct-cli,jbct/jbct-maven-plugin,jbct/jbct-async-check,jbct/slice-processor,aether/pg-tools/pg-codegen
mvn -q install -DskipTests -am -pl terra/launcher,terra/maven-plugin,aether/resource/db-async,aether/slice-annotations
cd ..
```

This took under two minutes on a build server with a Maven mirror nearby; expect longer on a laptop with an empty Maven repository. You do it once. Your own project lives outside the clone.

Unpack `jbct` and put it on the path of this terminal:

<!-- run -->
```sh
tar -xzf pragmatica/jbct/jbct-cli/target/jbct-cli-1.0.0-rc5-dist.tar.gz
export PATH="$PWD/jbct-1.0.0-rc5/bin:$PATH"
jbct --version
```

<!-- output -->
```
1.0.0-rc5 (built ...)
```

## 2. Create the project

<!-- run -->
```sh
jbct init hello --terra --name Greeting --no-ai
cd hello
```

<!-- output -->
```
...
Created project files:
  pom.xml
  jbct.toml
  .gitignore
  README.md
  src/main/java/com/example/hello/greeting/Greeting.java
  src/test/java/com/example/hello/greeting/GreetingTest.java
  src/main/resources/com/example/hello/greeting/routes.toml
  src/main/terra/blueprint.toml
  src/main/terra/terra.toml
...
```

`--no-ai` leaves out the files for AI coding assistants. Keep it: these files are not published for this version yet, and without the option `jbct init` creates the project but ends with the error `AI tools not installed`.

The project is an ordinary Maven module and already works. In `pom.xml`, an annotation processor turns the slice into a Terra component and `terra-maven-plugin` packages the application. Look at the project before you start it.

`Greeting.java` is the slice. It has one operation, `greet`. `ValidGreetRequest` can only be created from a name that is not empty, so the code that makes the greeting never sees a bad one:

<!-- run -->
```sh
cat src/main/java/com/example/hello/greeting/Greeting.java
```

<!-- output -->
```
package com.example.hello.greeting;
...
    record ValidGreetRequest(String name) {
        public static Result<ValidGreetRequest> validGreetRequest(String name) {
            return Verify.ensure(name, Verify.Is::present, GreetError.InvalidName.EMPTY).map(ValidGreetRequest::new);
        }
    }
...
    Promise<GreetResponse> greet(String name);

    static Greeting greeting() {
        return Greeting::doGreet;
    }
...
```

`routes.toml` gives the operation its HTTP route. It also says who may call it and which HTTP status an error gets:

<!-- run -->
```sh
cat src/main/resources/com/example/hello/greeting/routes.toml
```

<!-- output -->
```
prefix = "/api"

# public: anyone may call; authenticated: the caller must be known (see security_mode in src/main/terra/terra.toml)
[security]
default = "public"

[routes]
greet = "GET /hello/{name}"

[errors]
default = 500
HTTP_422 = ["*Invalid*"]
```

`blueprint.toml` lists the slices this application runs. A slice's artifact is the project's artifact, a dash and the name of the slice:

<!-- run -->
```sh
cat src/main/terra/blueprint.toml
```

<!-- output -->
```
...
id = "com.example:hello:1.0.0-SNAPSHOT"

[[slices]]
artifact = "com.example:hello-greeting:1.0.0-SNAPSHOT"
```

`terra.toml` beside it holds the settings of the server: port 8080, and no authentication until step 6.

## 3. Build, check, start, call

<!-- run -->
```sh
mvn -q clean package
sh target/hello-terra/bin/terra --check
```

<!-- output -->
```
Terra check passed: 1 selected slices
```

**Always build with `clean`.** `routes.toml` is turned into Java code during compilation, and when no Java file has changed Maven does not compile again. Without `clean`, the build then stops with `The generated code does not match the project files` and names the file you changed.

`--check` reads the slices, the settings and the migrations and starts nothing. Now start it:

<!-- start -->
```sh
sh target/hello-terra/bin/terra
```

<!-- output -->
```
...
Terra ready on port 8080: 1 slices
```

Leave it running and call it from a second terminal:

<!-- run -->
```sh
curl -s http://localhost:8080/api/hello/Ada
```

<!-- output -->
```
{"greeting":"Hello, Ada!"}
```

A blank name is refused before the greeting is made:

<!-- run -->
```sh
curl -s -i http://localhost:8080/api/hello/%20
```

<!-- output -->
```
HTTP/1.1 422 Unprocessable Entity
content-type: application/problem+json
...
{"type":"urn:pragmatica:problem:greet-error.invalid-name","title":"Unprocessable Entity","status":422,"detail":"Name cannot be empty","instance":"/api/hello/ ","requestId":"..."}
```

Stop the service with Ctrl+C.

<!-- stop -->

## 4. Make a mistake

Name a slice that does not exist:

<!-- file: src/main/terra/blueprint.toml -->
```toml
id = "com.example:hello:1.0.0-SNAPSHOT"

[[slices]]
artifact = "com.example:hello-greetings:1.0.0-SNAPSHOT"
```

<!-- fails -->
```sh
mvn -q clean package
```

<!-- output -->
```
[ERROR] Failed to execute goal org.pragmatica-lite:terra-maven-plugin:1.0.0-rc5:assemble (default) on project hello: Terra assembly check failed; see .../hello/target/.terra-stage-...-check.log -> [Help 1]
...
```

The build runs the same check on what it packages, so the mistake stops it here and not at startup. The log it names says what is wrong:

<!-- run -->
```sh
cat target/.terra-stage-*-check.log
```

<!-- output -->
```
Terra configuration failed: Missing artifact or duplicate slice type: com.example:hello-greetings:1.0.0-SNAPSHOT
```

Put the right name back:

<!-- file: src/main/terra/blueprint.toml -->
```toml
id = "com.example:hello:1.0.0-SNAPSHOT"

[[slices]]
artifact = "com.example:hello-greeting:1.0.0-SNAPSHOT"
```

## 5. Add a PostgreSQL table

The service will count how often it has greeted each name. Start a database:

<!-- run -->
```sh
docker run -d --name hello-db -p 5432:5432 -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=appdb postgres:16
until docker exec hello-db pg_isready -q -h 127.0.0.1; do sleep 1; done
```

Now let `jbct` add what a slice needs to use it: the modules in `pom.xml`, the settings, a first migration and an interface for the queries.

<!-- run -->
```sh
jbct add-persistence
```

<!-- output -->
```
...
Created/updated files:
  src/main/java/com/example/hello/greeting/io/SamplePersistence.java
  src/main/terra/schema/V001__initial.sql
  src/main/terra/resources.toml
...
```

`resources.toml` says where the database is, with the values of the container you have just started. That includes the password, which is fine for this container only. For a real database, take the password out of the file and set `TERRA_DATABASE__PASSWORD`.

Do not start the service yet: a migration that has been applied can no longer be changed, and you are about to change this one.

The migration creates the table. Terra applies the files in `schema/` in the order of their numbers, before it creates any slice.

<!-- file: src/main/terra/schema/V001__initial.sql -->
```sql
CREATE TABLE visitors (
    name TEXT PRIMARY KEY,
    visits BIGINT NOT NULL
);
```

The query is written as SQL and checked against the migrations when you compile. A misspelled column is a compile error, for example `Column 'nam' not found in table 'visitors'`.

<!-- file: src/main/java/com/example/hello/greeting/io/SamplePersistence.java -->
```java
package com.example.hello.greeting.io;

import org.pragmatica.aether.pg.codegen.annotation.Query;
import org.pragmatica.aether.resource.db.PgSql;
import org.pragmatica.lang.Promise;


@PgSql
public interface SamplePersistence {
    @Query("INSERT INTO visitors (name, visits) VALUES (:name, 1) ON CONFLICT (name) DO UPDATE SET visits = visitors.visits + 1 RETURNING visits")
    Promise<Long> countVisit(String name);
}
```

The slice asks for `SamplePersistence` in its factory method, and Terra supplies it. In `Greeting.java`, import it (the line for `Verify` is there already and shows the place):

<!-- insert: src/main/java/com/example/hello/greeting/Greeting.java, before: import org.pragmatica.aether.slice.annotation.Slice; -->
```java
import org.pragmatica.aether.resource.db.PgSql;
```

<!-- replace: src/main/java/com/example/hello/greeting/Greeting.java, line: import org.pragmatica.lang.Verify; -->
```java
import org.pragmatica.lang.Verify;

import com.example.hello.greeting.io.SamplePersistence;
```

then replace the reply, and everything from the factory method to the end:

<!-- replace: src/main/java/com/example/hello/greeting/Greeting.java, line: record GreetResponse(String greeting) {} -->
```java
    record GreetResponse(String greeting, long visits) {}
```

<!-- replace: src/main/java/com/example/hello/greeting/Greeting.java, from: static Greeting greeting() { -->
```java
    static Greeting greeting(@PgSql SamplePersistence persistence) {
        return name -> doGreet(persistence, name);
    }

    private static Promise<GreetResponse> doGreet(SamplePersistence persistence, String name) {
        return ValidGreetRequest.validGreetRequest(name)
                                .async()
                                .flatMap(request -> countVisit(persistence, request));
    }

    private static Promise<GreetResponse> countVisit(SamplePersistence persistence, ValidGreetRequest request) {
        return persistence.countVisit(request.name())
                          .map(visits -> new GreetResponse("Hello, " + request.name() + "!",
                                                           visits));
    }
}
```

The test needs no database. In `GreetingTest.java`, give the slice an answer in place of the query (the import of `Test` is there already and shows the place):

<!-- replace: src/test/java/com/example/hello/greeting/GreetingTest.java, line: import org.junit.jupiter.api.Test; -->
```java
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.Test;
```

<!-- replace: src/test/java/com/example/hello/greeting/GreetingTest.java, line: private final Greeting slice = Greeting.greeting(); -->
```java
    private final Greeting slice = Greeting.greeting(_ -> Promise.success(1L));
```

<!-- run -->
```sh
mvn -q clean package
```

<!-- start -->
```sh
sh target/hello-terra/bin/terra
```

<!-- output -->
```
...
Terra ready on port 8080: 1 slices
```

Call the service twice:

<!-- run -->
```sh
curl -s http://localhost:8080/api/hello/Ada
```

<!-- output -->
```
{"greeting":"Hello, Ada!","visits":1}
```

<!-- run -->
```sh
curl -s http://localhost:8080/api/hello/Ada
```

<!-- output -->
```
{"greeting":"Hello, Ada!","visits":2}
```

Stop it with Ctrl+C. The count is in the database, so it goes on from there after a restart.

<!-- stop -->

## 6. Ask for an API key

Two files change. The route now asks for a caller who is known. In `routes.toml`, replace the default:

<!-- replace: src/main/resources/com/example/hello/greeting/routes.toml, line: default = "public" -->
```toml
default = "authenticated"
```

The server knows callers by API key. The key itself is not in the file:

<!-- file: src/main/terra/terra.toml -->
```toml
[http]
port = 8080
security_mode = "api-key"

[api_keys.client]
roles = ["service"]
```

<!-- run -->
```sh
mvn -q clean package
sh target/hello-terra/bin/terra --check
```

<!-- output -->
```
Terra check passed: 1 selected slices
Runtime input not supplied (required at launch): api_keys.client.key
```

The check names the key you still have to supply. An environment variable can set any setting: `TERRA_`, then the section and the key with two underscores between them. Start the service with a key:

<!-- start -->
```sh
export TERRA_API_KEYS__CLIENT__KEY=my-first-key
sh target/hello-terra/bin/terra
```

<!-- output -->
```
...
Terra ready on port 8080: 1 slices
```

Without the key the call is refused:

<!-- run -->
```sh
curl -s -i http://localhost:8080/api/hello/Ada
```

<!-- output -->
```
HTTP/1.1 401 Unauthorized
content-type: application/problem+json
...
WWW-Authenticate: ApiKey realm="Terra"

{"type":"urn:pragmatica:problem:security-error.missing-credentials","title":"Unauthorized","status":401,"detail":"X-API-Key header required","instance":"/api/hello/Ada","requestId":"..."}
```

With the key it is answered:

<!-- run -->
```sh
curl -s -H 'X-API-Key: my-first-key' http://localhost:8080/api/hello/Ada
```

<!-- output -->
```
{"greeting":"Hello, Ada!","visits":3}
```

Stop the service and remove the database:

<!-- stop -->

<!-- run -->
```sh
docker rm -f hello-db
```

## Where to go next

- [Launcher guide](launcher/README.md): every setting, JWT, TLS, health endpoints, signing tokens
- [HTTP host](http/README.md): API versions, authentication, shutdown
- [Example applications](example-apps/README.md): eight applications with several slices, events and databases
- [Persistence guide](../aether/docs/slice-developers/persistence-guide.md): queries, generated methods, result types
- [Terra or Aether](README.md#which-runtime): what each runtime does, and what stays the same when you move
