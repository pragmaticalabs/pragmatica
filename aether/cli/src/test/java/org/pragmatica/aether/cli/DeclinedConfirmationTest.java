package org.pragmatica.aether.cli;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;


/// #3942 — the confirmations outside `cluster`: a declined one exits 8. Nothing listens in these tests, so a command
/// that went on after the refusal would end with another code.
class DeclinedConfirmationTest {
    private PrintStream originalOut;
    private InputStream originalIn;

    @BeforeEach
    void declineEveryPrompt() {
        originalOut = System.out;
        originalIn = System.in;
        System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        System.setIn(new ByteArrayInputStream("n\n".getBytes(StandardCharsets.UTF_8)));
    }

    @AfterEach
    void restore() {
        System.setOut(originalOut);
        System.setIn(originalIn);
    }

    @Test
    void streamDelete_declined_exitsCancelled() {
        assertThat(execute("stream", "delete", "shop:orders:1.0.0")).isEqualTo(ExitCode.CANCELLED);
    }

    @Test
    void streamGroupDelete_declined_exitsCancelled() {
        assertThat(execute("stream", "group", "delete", "shop:orders:1.0.0", "billing")).isEqualTo(ExitCode.CANCELLED);
    }

    @Test
    void blueprintDelete_declined_exitsCancelled() {
        assertThat(execute("blueprints", "delete", "org.example:app:1.0.0")).isEqualTo(ExitCode.CANCELLED);
    }

    private static int execute(String... args) {
        return new CommandLine(new AetherCli()).execute(args);
    }
}
