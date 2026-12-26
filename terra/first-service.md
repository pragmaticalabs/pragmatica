# Your first Terra service

This page takes you from an empty directory to a running HTTP service with a PostgreSQL table and an API key. You write one slice, the unit Terra is built from: an interface with its operations, and a factory method that says what it needs.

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

The first command below builds the annotation processors and Maven plugins that the rest of the build uses. The second builds what this page needs from Terra.

<!-- run -->
```sh
mvn -q install -DskipTests -Djbct.skip=true -am -pl jbct/jbct-maven-plugin,jbct/slice-processor,aether/pg-tools/pg-codegen
mvn -q install -DskipTests -am -pl terra/launcher,terra/maven-plugin,aether/resource/db-async,aether/slice-annotations
cd ..
```

This took under two minutes on a build server with a Maven mirror nearby; expect longer on a laptop with an empty Maven repository. You do it once. Your own project lives outside the clone.

## 2. Write the service

<!-- run -->
```sh
mkdir hello
cd hello
```

The project is an ordinary Maven module. The annotation processor turns the slice into a Terra component during compilation, and `terra-maven-plugin` packages the result as an application you can start.

<!-- file: pom.xml -->
```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
    <modelVersion>4.0.0</modelVersion>
    <groupId>com.example</groupId>
    <artifactId>hello</artifactId>
    <version>1.0.0</version>
    <properties>
        <maven.compiler.release>25</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <pragmatica.version>1.0.0-rc5</pragmatica.version>
    </properties>
    <dependencies>
        <dependency>
            <groupId>org.pragmatica-lite</groupId>
            <artifactId>terra-launcher</artifactId>
            <version>${pragmatica.version}</version>
        </dependency>
        <dependency>
            <groupId>org.pragmatica-lite.aether</groupId>
            <artifactId>slice-annotations</artifactId>
            <version>${pragmatica.version}</version>
        </dependency>
    </dependencies>
    <build>
        <plugins>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-compiler-plugin</artifactId>
                <version>3.15.0</version>
                <configuration>
                    <annotationProcessorPaths>
                        <path>
                            <groupId>org.pragmatica-lite</groupId>
                            <artifactId>slice-processor</artifactId>
                            <version>${pragmatica.version}</version>
                        </path>
                    </annotationProcessorPaths>
                    <compilerArgs>
                        <arg>-Aslice.target=terra</arg>
                        <arg>-Aslice.groupId=${project.groupId}</arg>
                        <arg>-Aslice.artifactId=${project.artifactId}</arg>
                        <arg>-Aslice.version=${project.version}</arg>
                    </compilerArgs>
                </configuration>
            </plugin>
            <plugin>
                <groupId>org.pragmatica-lite</groupId>
                <artifactId>terra-maven-plugin</artifactId>
                <version>${pragmatica.version}</version>
                <executions>
                    <execution>
                        <goals>
                            <goal>assemble</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>
        </plugins>
    </build>
</project>
```

The slice has one operation. `GreetRequest` can only be created from a valid name, so `greet` never sees a bad one.

<!-- file: src/main/java/com/example/hello/Greeting.java -->
```java
package com.example.hello;

import java.util.regex.Pattern;

import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

@Slice
public interface Greeting {
    record GreetRequest(String name) {
        private static final Pattern NAME = Pattern.compile("[A-Za-z]{1,40}");

        public static Result<GreetRequest> greetRequest(String name) {
            return Verify.ensure(name, Verify.Is::notNull, GreetingError.InvalidName.INSTANCE)
                         .filter(_ -> GreetingError.InvalidName.INSTANCE, NAME.asMatchPredicate())
                         .map(GreetRequest::new);
        }
    }

    record GreetReply(String message) {}

    sealed interface GreetingError extends Cause {
        enum InvalidName implements GreetingError {
            INSTANCE;

            @Override
            public String message() {
                return "A name is 1 to 40 letters";
            }
        }
    }

    Promise<GreetReply> greet(GreetRequest request);

    static Greeting greeting() {
        return request -> Promise.success(new GreetReply("Hello, " + request.name() + "!"));
    }
}
```

`routes.toml` lies in the resources under the same package and gives the operation its HTTP route. It also says which HTTP status an error gets.

<!-- file: src/main/resources/com/example/hello/routes.toml -->
```toml
prefix = "/hello"

[security]
default = "public"

[routes]
greet = "GET /{name}"

[errors]
default = 500
HTTP_400 = ["*Invalid*"]
```

`blueprint.toml` lists the slices this application runs. A slice's artifact is the project's artifact, a dash and the name of the slice.

<!-- file: src/main/terra/blueprint.toml -->
```toml
id = "com.example:hello:1.0.0"

[[slices]]
artifact = "com.example:hello-greeting:1.0.0"
```

`terra.toml` holds the settings of the server. API keys are the default; `none` turns them off until step 6.

<!-- file: src/main/terra/terra.toml -->
```toml
[http]
port = 8080
security_mode = "none"
```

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
curl -s http://localhost:8080/hello/Ada
```

<!-- output -->
```
{"message":"Hello, Ada!"}
```

A name that is not made of letters is refused before `greet` runs:

<!-- run -->
```sh
curl -s -i http://localhost:8080/hello/R2D2
```

<!-- output -->
```
HTTP/1.1 400 Bad Request
content-type: application/problem+json
...
{"type":"urn:pragmatica:problem:greeting-error.invalid-name","title":"Bad Request","status":400,"detail":"A name is 1 to 40 letters","instance":"/hello/R2D2","requestId":"..."}
```

Stop the service with Ctrl+C.

<!-- stop -->

## 4. Make a mistake

Name a slice that does not exist:

<!-- file: src/main/terra/blueprint.toml -->
```toml
id = "com.example:hello:1.0.0"

[[slices]]
artifact = "com.example:hello-greetings:1.0.0"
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
Terra configuration failed: Missing artifact or duplicate slice type: com.example:hello-greetings:1.0.0
```

Put the right name back:

<!-- file: src/main/terra/blueprint.toml -->
```toml
id = "com.example:hello:1.0.0"

[[slices]]
artifact = "com.example:hello-greeting:1.0.0"
```

## 5. Add a PostgreSQL table

The service will count how often it has greeted each name. Start a database:

<!-- run -->
```sh
docker run -d --name hello-db -p 5432:5432 -e POSTGRES_USER=hello -e POSTGRES_PASSWORD=hello -e POSTGRES_DB=hello postgres:16
until docker exec hello-db pg_isready -q -h 127.0.0.1; do sleep 1; done
```

A migration creates the table. Terra applies the files in `schema/` in the order of their numbers, before it creates any slice.

<!-- file: src/main/terra/schema/V001__create_visitors.sql -->
```sql
CREATE TABLE visitors (
    name TEXT PRIMARY KEY,
    visits BIGINT NOT NULL
);
```

In `pom.xml`, add the database modules before `</dependencies>`:

<!-- insert: pom.xml, before: </dependencies> -->
```xml
        <dependency>
            <groupId>org.pragmatica-lite.aether</groupId>
            <artifactId>resource-db-async</artifactId>
            <version>${pragmatica.version}</version>
        </dependency>
        <dependency>
            <groupId>org.pragmatica-lite.aether</groupId>
            <artifactId>pg-codegen</artifactId>
            <version>${pragmatica.version}</version>
            <scope>provided</scope>
        </dependency>
```

add the processor that generates the database code before `</annotationProcessorPaths>`:

<!-- insert: pom.xml, before: </annotationProcessorPaths> -->
```xml
                        <path>
                            <groupId>org.pragmatica-lite.aether</groupId>
                            <artifactId>pg-codegen</artifactId>
                            <version>${pragmatica.version}</version>
                        </path>
```

and let the compiler see the migrations, by adding this before `<plugins>`:

<!-- insert: pom.xml, before: <plugins> -->
```xml
        <resources>
            <resource>
                <directory>src/main/resources</directory>
            </resource>
            <resource>
                <directory>src/main/terra</directory>
                <includes>
                    <include>schema/**</include>
                </includes>
            </resource>
        </resources>
```

The query is written as SQL and checked against the migrations when you compile. A misspelled column is a compile error, for example `Column 'nam' not found in table 'visitors'`.

<!-- file: src/main/java/com/example/hello/Visitors.java -->
```java
package com.example.hello;

import org.pragmatica.aether.pg.codegen.annotation.Query;
import org.pragmatica.aether.resource.db.PgSql;
import org.pragmatica.lang.Promise;

@PgSql
public interface Visitors {
    @Query("INSERT INTO visitors (name, visits) VALUES (:name, 1) ON CONFLICT (name) DO UPDATE SET visits = visitors.visits + 1 RETURNING visits")
    Promise<Long> countVisit(String name);
}
```

The slice asks for `Visitors` in its factory method, and Terra supplies it. In `Greeting.java`, replace the reply and the factory method:

<!-- replace: src/main/java/com/example/hello/Greeting.java, line: record GreetReply(String message) {} -->
```java
    record GreetReply(String message, long visits) {}
```

<!-- replace: src/main/java/com/example/hello/Greeting.java, from: static Greeting greeting() { -->
```java
    static Greeting greeting(Visitors visitors) {
        return request -> visitors.countVisit(request.name())
                                  .map(visits -> new GreetReply("Hello, " + request.name() + "!", visits));
    }
}
```

`resources.toml` says where the database is. The password stays out of the file and comes from the environment.

<!-- file: src/main/terra/resources.toml -->
```toml
[database]
type = "POSTGRESQL"
async_url = "postgresql://localhost:5432/hello"
username = "hello"
```

<!-- run -->
```sh
mvn -q clean package
```

<!-- start -->
```sh
export TERRA_DATABASE__PASSWORD=hello
sh target/hello-terra/bin/terra
```

<!-- output -->
```
...
Terra ready on port 8080: 1 slices
```

An environment variable can set any setting: `TERRA_`, then the section and the key with two underscores between them. Call the service twice:

<!-- run -->
```sh
curl -s http://localhost:8080/hello/Ada
```

<!-- output -->
```
{"message":"Hello, Ada!","visits":1}
```

<!-- run -->
```sh
curl -s http://localhost:8080/hello/Ada
```

<!-- output -->
```
{"message":"Hello, Ada!","visits":2}
```

Stop it with Ctrl+C. The count is in the database, so it goes on from there after a restart.

<!-- stop -->

## 6. Ask for an API key

Two files change. The route now asks for a caller who is known:

<!-- file: src/main/resources/com/example/hello/routes.toml -->
```toml
prefix = "/hello"

[security]
default = "authenticated"

[routes]
greet = "GET /{name}"

[errors]
default = 500
HTTP_400 = ["*Invalid*"]
```

and the server knows callers by API key. The key itself is not in the file:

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

The check names the key you still have to supply. Start the service with a key, in the terminal where you set the database password:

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
curl -s -i http://localhost:8080/hello/Ada
```

<!-- output -->
```
HTTP/1.1 401 Unauthorized
content-type: application/problem+json
...
WWW-Authenticate: ApiKey realm="Terra"

{"type":"urn:pragmatica:problem:security-error.missing-credentials","title":"Unauthorized","status":401,"detail":"X-API-Key header required","instance":"/hello/Ada","requestId":"..."}
```

With the key it is answered:

<!-- run -->
```sh
curl -s -H 'X-API-Key: my-first-key' http://localhost:8080/hello/Ada
```

<!-- output -->
```
{"message":"Hello, Ada!","visits":3}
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
