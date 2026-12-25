package org.pragmatica.aether.cli;

import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Lazy;


/// The CLI's one JSON mapper, built when a command first reads or writes JSON. Building it is a visible part of the
/// start of the process, and picocli initialises every command class before it runs any of them.
///
/// One instance serves every run in a JVM: the mapper is not changed after it is built.
public interface CliJson {
    Lazy<JsonMapper> MAPPER = Lazy.lazy(JsonMapper::defaultJsonMapper);

    static JsonMapper mapper() {
        return MAPPER.get();
    }
}
