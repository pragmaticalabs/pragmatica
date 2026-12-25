#!/usr/bin/env bash
# #4724: routes.toml becomes Java code in the annotation processor, and Maven does not compile again when only that file changes.
# A second `mvn package` must then refuse the old generated code, never package it with its old route security.
#
#   tools/ci/test-changed-processor-inputs.sh        (after `mvn install` of the repository)
#
# Builds one small two-module project (an app with a slice, and a slice module it depends on) with the real Maven, once for
# Terra and once for Aether, and edits its files between builds. MAVEN_REPO_LOCAL names another local repository; the projects
# are installed into repositories of their own on top of it, so it never receives them.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
VERSION="$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' "$ROOT/pom.xml" | head -1)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
# The retry options the repository itself uses for downloads.
# shellcheck disable=SC2207
RETRY=($(grep '^-Daether' "$ROOT/.mvn/maven.config"))
MVN=(mvn -B -ntp "${RETRY[@]}" "-Dmaven.repo.local.tail=${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}")

dependency() {  # <group> <artifact> <version> <scope>
    echo "<dependency><groupId>$1</groupId><artifactId>$2</artifactId><version>$3</version><scope>$4</scope></dependency>"
}

plugin() {  # <artifact> <goal...>
    local artifact="$1" goal goals=""
    shift
    for goal in "$@"; do goals+="<goal>$goal</goal>"; done
    echo "<plugin><groupId>org.pragmatica-lite</groupId><artifactId>$artifact</artifactId><version>$VERSION</version>"
    echo "<executions><execution><goals>$goals</goals></execution></executions></plugin>"
}

module_pom() {  # <module> <dependencies> <plugins>
    cat <<POM
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.example</groupId><artifactId>parent</artifactId><version>1.0.0</version></parent>
  <artifactId>$1</artifactId>
  <properties><slice.artifact>$1</slice.artifact></properties>
  <dependencies>$2</dependencies>
  <build><plugins>$3</plugins></build>
</project>
POM
}

parent_pom() {  # <dependencies> <compiler argument>
    cat <<POM
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>org.example</groupId><artifactId>parent</artifactId><version>1.0.0</version>
  <packaging>pom</packaging>
  <modules><module>stock</module><module>shop</module></modules>
  <properties>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <maven.compiler.release>25</maven.compiler.release>
  </properties>
  <dependencies>$1</dependencies>
  <build><plugins><plugin>
    <groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><version>3.15.0</version>
    <configuration>
      <proc>full</proc>
      <annotationProcessorPaths><path>
        <groupId>org.pragmatica-lite</groupId><artifactId>slice-processor</artifactId><version>$VERSION</version>
      </path></annotationProcessorPaths>
      <compilerArgs>
        $2
        <arg>-Aslice.groupId=org.example</arg>
        <arg>-Aslice.artifactId=\${slice.artifact}</arg>
        <arg>-Aslice.version=1.0.0</arg>
      </compilerArgs>
    </configuration>
  </plugin></plugins></build>
</project>
POM
}

slice() {  # <project dir> <module> <slice name>
    local java="$1/$2/src/main/java/org/example/$2" factory
    factory="$(echo "${3:0:1}" | tr '[:upper:]' '[:lower:]')${3:1}"
    mkdir -p "$java" "$1/$2/src/main/resources/org/example/$2"
    cat > "$java/$3.java" <<JAVA
package org.example.$2;

import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Promise;

@Slice
public interface $3 {
    record Status(String text) {}

    Promise<Status> status();

    static $3 $factory() {
        return () -> Promise.success(new Status("up"));
    }
}
JAVA
    routes "$1" "$2" public
}

routes() {  # <project dir> <module> <security>
    printf 'prefix = "/%s"\n\n[security]\ndefault = "%s"\n\n[routes]\nstatus = "GET /status"\n' "$2" "$3" \
        > "$(routes_file "$1" "$2")"
}

routes_file() { echo "$1/$2/src/main/resources/org/example/$2/routes.toml"; }

project() {  # <terra|aether>
    local dir="$WORK/$1" a=org.pragmatica-lite.aether
    mkdir -p "$dir/shop" "$dir/stock"
    slice "$dir" shop ShopSlice
    slice "$dir" stock StockSlice
    if [ "$1" = terra ]; then
        parent_pom "$(dependency org.pragmatica-lite terra-launcher "$VERSION" compile
                      dependency $a slice-annotations "$VERSION" compile)" '<arg>-Aslice.target=terra</arg>' > "$dir/pom.xml"
        module_pom stock "" "" > "$dir/stock/pom.xml"
        module_pom shop "$(dependency org.example stock 1.0.0 compile)" "$(plugin terra-maven-plugin assemble)" > "$dir/shop/pom.xml"
        mkdir -p "$dir/shop/src/main/terra"
        printf '[http]\nport = 8080\nsecurity_mode = "none"\n' > "$dir/shop/src/main/terra/terra.toml"
        printf 'id = "org.example:shop:1.0.0"\n\n[[slices]]\nartifact = "%s"\n\n[[slices]]\nartifact = "%s"\n' \
            org.example:shop-shop-slice:1.0.0 org.example:stock-stock-slice:1.0.0 > "$dir/shop/src/main/terra/blueprint.toml"
    else
        parent_pom "$(dependency org.pragmatica-lite core "$VERSION" provided
                      for artifact in slice-annotations slice-api resource-api http-routing-adapter; do
                          dependency $a "$artifact" "$VERSION" provided
                      done)" "" > "$dir/pom.xml"
        module_pom stock "" "$(plugin jbct-maven-plugin collect-slice-deps package-slices)" > "$dir/stock/pom.xml"
        module_pom shop "$(dependency org.example stock 1.0.0 provided)" \
            "$(plugin jbct-maven-plugin collect-slice-deps package-slices generate-blueprint)" > "$dir/shop/pom.xml"
    fi
}

# Every check below ends its target's run on the first failure: the later cases build on the state of the earlier ones.
fail() {  # <target> <case>
    echo "FAIL $1: $2"
    grep -E 'ERROR|BUILD' "$WORK/$1.log" | cut -c1-300 | head -12 || true
    exit 1
}

build() {  # <target> <maven arguments...>
    local target="$1"
    shift
    "${MVN[@]}" "-Dmaven.repo.local=$WORK/repository-$target" -f "$WORK/$target/pom.xml" "$@" > "$WORK/$target.log" 2>&1
}

accepted() {  # <target> <case> <maven arguments...>
    local target="$1" name="$2"
    shift 2
    build "$target" "$@" || fail "$target" "$name: the build failed"
    echo "ok   $target: $name"
}

refused() {  # <target> <case> <module whose goal refuses> <expected finding> [maven arguments, default: package]
    local target="$1" name="$2" goal="jbct-maven-plugin:$VERSION:package-slices" finding="$4"
    if [ "$target" = terra ]; then goal="terra-maven-plugin:$VERSION:assemble"; fi
    goal="$goal (default) on project $3:"
    shift 4
    if [ "$#" = 0 ]; then set -- package; fi
    if build "$target" -o "$@"; then
        fail "$target" "$name: packaged; shop has the $(policy "$target" shop) policy, stock the $(policy "$target" stock) policy"
    fi
    # The goal counts too: a later goal can refuse the same file and hide that an earlier one packaged it.
    if ! grep -F "$goal" "$WORK/$target.log" | grep -F "$finding" | grep -qF 'mvn clean package'; then
        fail "$target" "$name: not refused by '$goal' naming '$finding'"
    fi
    echo "ok   $target: $name"
}

policy() {  # <target> <module>: the security of the compiled route
    local classes="$WORK/$1/$2/target/classes/org/example/$2" public=no authenticated=no
    if grep -qa publicRoute "$classes"/*Routes.class; then public=yes; fi
    if grep -qa authenticated "$classes"/*Routes.class; then authenticated=yes; fi
    case "$public$authenticated" in yesno) echo public ;; noyes) echo authenticated ;; *) echo unknown ;; esac
}

expect_policy() {  # <target> <module> <policy>
    [ "$(policy "$1" "$2")" = "$3" ] || fail "$1" "the compiled route of $2 is $(policy "$1" "$2"), expected $3"
}

resources() {  # <project dir> <module> <settings of one declaration of src/main/resources...>
    local pom="$1/$2/pom.xml" saved="$1/pom.saved" declared="" settings
    shift 2
    for settings in "$@"; do declared+="<resource><directory>src/main/resources</directory>$settings</resource>"; done
    sed "s#<build>#<build><resources>$declared</resources>#" "$saved" > "$pom"
}

cases() {  # <target>, after its first build
    local target="$1" dir="$WORK/$1" edited other file path gate
    # The edits go to a module Maven does not compile again. In the Aether project it compiles shop in every build: the jar of
    # stock is new each time, because jbct:collect-slice-deps writes its file again.
    if [ "$target" = terra ]; then edited=shop other=stock; else edited=stock other=shop; fi
    gate="$edited"
    file="$(routes_file "$dir" "$edited")"
    path="$edited: org/example/$edited"

    touch "$dir/first-build"
    sleep 1
    accepted "$target" "unchanged project packaged again" -o package
    [ -z "$(find "$dir/$edited" -name '*.class' -newer "$dir/first-build")" ] || fail "$target" "unchanged $edited was compiled again"

    routes "$dir" "$edited" authenticated
    refused "$target" "public to authenticated" "$gate" "$path/routes.toml was changed"
    accepted "$target" "public to authenticated, clean" -o clean package
    expect_policy "$target" "$edited" authenticated
    expect_policy "$target" "$other" public

    routes "$dir" "$edited" public
    refused "$target" "authenticated to public" "$gate" "$path/routes.toml was changed"
    routes "$dir" "$edited" authenticated
    cd /
    accepted "$target" "the old contents again, from another directory" -o package

    # Maven copies a resource only when it is newer than the copy it has.
    routes "$dir" "$edited" public
    touch -t 202001010000 "$file"
    refused "$target" "changed, with an older time stamp" "$gate" "$path/routes.toml was changed"
    routes "$dir" "$edited" authenticated

    echo 'prefix = "/v1"' > "${file%/*}/routes-base.toml"
    refused "$target" "file added" "$gate" "$path/routes-base.toml was added"
    rm "${file%/*}/routes-base.toml"

    mv "$file" "$dir/routes.saved"
    refused "$target" "file removed" "$gate" "$path/routes.toml was removed"
    mv "$dir/routes.saved" "$file"
    # Maven keeps the copy of the deleted routes-base.toml, and a later compilation would read it.
    accepted "$target" "file restored, clean" -o clean package

    routes "$dir" "$other" authenticated
    if [ "$target" = terra ]; then
        # No goal of the slice module checks it, so its stale jar reaches the local repository.
        path="stock: org/example/stock/routes.toml was changed"
        refused "$target" "changed in the slice module" shop "$path"
        refused "$target" "changed in the slice module, install" shop "$path" install
        refused "$target" "changed in the slice module, resumed at the application" shop "$path" install -rf :shop
        accepted "$target" "the slice module installed alone" -o install -pl stock
        refused "$target" "the application packaged alone" shop "$path" package -pl shop
    else
        accepted "$target" "changed in the module Maven compiles again" -o package
        expect_policy "$target" shop authenticated
        routes "$dir" stock public
        refused "$target" "the dependent module packaged alone" shop "stock: org/example/stock/routes.toml was changed" package -pl shop
    fi

    cp "$dir/$edited/pom.xml" "$dir/pom.saved"
    resources "$dir" "$edited" '<filtering>true</filtering>'
    routes "$dir" "$edited" authenticated
    # Filtering must not change a file without placeholders, or a correct project is refused.
    printf '# caf\303\251\r\n' >> "$file"
    accepted "$target" "filtered resources, clean" -o clean package
    accepted "$target" "filtered resources, packaged again" -o package
    # Maven filters and copies again whatever the time stamps say.
    routes "$dir" "$edited" public
    touch -t 202001010000 "$file"
    refused "$target" "filtered, changed, with an older time stamp" "$gate" "$edited: org/example/$edited/routes.toml was changed"

    resources "$dir" "$edited" '<filtering>true</filtering><includes><include>**/*.properties</include></includes>' \
        '<excludes><exclude>**/*.properties</exclude></excludes>'
    routes "$dir" "$edited" authenticated
    accepted "$target" "resources declared twice, clean" -o clean package
    routes "$dir" "$edited" public
    touch -t 202001010000 "$file"
    refused "$target" "declared twice, changed, with an older time stamp" "$gate" "$edited: org/example/$edited/routes.toml was changed"
}

# The first builds may download plugins; all others are offline.
for target in terra aether; do
    project "$target"
    accepted "$target" "first build" clean install
    expect_policy "$target" shop public
done

cases terra & terra=$!
cases aether & aether=$!
failed=0
wait "$terra" || failed=1
wait "$aether" || failed=1
if [ "$failed" = 0 ]; then echo "PASS"; else echo "FAILED"; fi
exit "$failed"
