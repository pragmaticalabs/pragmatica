// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface.inputfixture;

import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;


/// Self-test input of the #4545 check: each declaration is named for what the check must say about it.
public class OptionFixture {
    @Option(names = "--read")
    String read;

    @Option(names = "--unread")
    String unread = "default";

    @Option(names = "--identity")
    String readOnlyByIdentity;

    @Parameters(index = "0")
    String stored;

    @Option(names = "--discarded")
    String discarded;

    @Option(names = "--help", usageHelp = true)
    boolean answeredByPicocli;

    @Option(names = "--quiet", usageHelp = false)
    boolean helpSwitchedOff;

    @Mixin
    Mixed mixed = new Mixed();

    @Option(names = "--by-uncalled")
    String readByUncalled;

    @Option(names = "--by-dead-chain")
    String readByDeadChain;

    @Option(names = "--by-dispatch")
    String readThroughDispatch;

    private String kept;

    @Option(names = "--storing")
    void storing(String value) {
        kept = value;
    }

    @Option(names = "--ignoring")
    void ignoring(String value) {}

    @Command(name = "run")
    void run(@Option(names = "--first") String first, @Option(names = "--second") String second) {
        System.out.println(read + stored + kept + first + mixed.mixedRead);
        Source source = new Dispatched();

        System.out.println(source.value());
    }

    void uncalled() {
        System.out.println(readByUncalled);
        calledOnlyByUncalled();
    }

    private void calledOnlyByUncalled() {
        System.out.println(readByDeadChain);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof OptionFixture fixture && fixture.readOnlyByIdentity.equals(readOnlyByIdentity);
    }

    @Override
    public int hashCode() {
        return readOnlyByIdentity.hashCode();
    }

    interface Source {
        String value();
    }

    class Dispatched implements Source {
        @Override
        public String value() {
            return readThroughDispatch;
        }
    }

    static class Mixed {
        @Option(names = "--mixed-read")
        String mixedRead;

        @Option(names = "--mixed-unread")
        String mixedUnread;
    }
}
