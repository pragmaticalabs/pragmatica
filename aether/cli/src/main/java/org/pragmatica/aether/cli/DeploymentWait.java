// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import java.util.List;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.option;


/// Poll-until-terminal gate behind `aether blueprints deploy --wait` (#522) and `aether deploy --wait` (#4577),
/// [#awaitOutcome].
///
/// The gate reads the blueprint deployment status endpoint (`BLUEPRINT_STATUS`). The node derives
/// `overallStatus` from the same replicated `DeploymentMap` that backs `aether slices status` and the
/// `DEPLOYMENT_COMPLETED` event, so the three surfaces cannot report different answers about whether a
/// deployment finished. Matching the requested coordinates against the slice list instead — what this gate
/// used to do — compares a blueprint artifact against the derived slice artifacts and never observes completion.
///
/// Only `DEPLOYED` ends the wait successfully. A failure the node has recorded ends it with [ExitCode#ERROR];
/// everything else keeps polling until the deadline and exits with [ExitCode#TIMEOUT].
public sealed interface DeploymentWait {
    String DEPLOYED = "DEPLOYED";
    String UNKNOWN = "UNKNOWN";

    /// Authoritative blueprint id, read from the deploy response instead of being
    /// re-derived from the requested coordinates — a blueprint declares its own id,
    /// so deriving it is a guess.
    static Option<String> blueprintId(String deployResponse) {
        return CliJson.mapper()
                      .extractField(deployResponse, "blueprint")
                      .option();
    }

    static boolean isComplete(String overallStatus) {
        return DEPLOYED.equalsIgnoreCase(overallStatus);
    }

    /// Polls until the status response reports the deployment complete ([ExitCode#SUCCESS]) or records it as failed
    /// ([ExitCode#ERROR], the reason on stderr), or `deadlineMillis` passes ([ExitCode#TIMEOUT]). The response is
    /// sampled before the deadline is examined, so an already-finished deployment is observed even when no time is
    /// left. Progress goes to stderr.
    // PAT-01: a poll-sleep-until-deadline gate is inherently a loop over wall-clock time,
    // not over a collection — there is nothing to iterate functionally.
    @SuppressWarnings("JBCT-PAT-01")
    static int awaitOutcome(Fn0<String> responseSource, long deadlineMillis, long pollIntervalMillis) {
        while (true) {
            var sample = StatusSample.statusSample(responseSource.apply());

            if (sample.isRecordedFailure()) {
                return reportFailure(sample);
            }

            if (isComplete(sample.overallStatus())) {
                return ExitCode.SUCCESS;
            }

            if (System.currentTimeMillis() >= deadlineMillis) {
                return reportDeadline(sample);
            }

            reportWaiting(sample.overallStatus());
            sleepQuietly(pollIntervalMillis);
        }
    }

    private static int reportFailure(StatusSample sample) {
        System.err.printf("Deployment failed (%s): %s; failing slices: %s%n",
                          sample.overallStatus(),
                          sample.cause(),
                          sample.failingSlices());

        return ExitCode.ERROR;
    }

    private static int reportDeadline(StatusSample sample) {
        System.err.printf("Timeout: the deployment was not reported complete in time (last status: %s).%n",
                          sample.overallStatus());

        return ExitCode.TIMEOUT;
    }

    @Contract
    private static void reportWaiting(String status) {
        System.err.printf("  Deployment status: %s%n", status);
    }

    @Contract
    @SuppressWarnings("JBCT-EX-01")
    private static void sleepQuietly(long pollIntervalMillis) {
        try {
            Thread.sleep(pollIntervalMillis);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /// What [#awaitOutcome] reads of one status response. The node fills `timestampMs` only from a recorded
    /// `FAILED`/`ROLLED_BACK` outcome. A live `FAILED` without one is not final: a single failed instance produces
    /// it while the node retries.
    record StatusSample(String overallStatus, String cause, List<String> failingSlices, Long timestampMs) {
        /// The node omits empty values, so every component may arrive absent.
        public StatusSample {
            overallStatus = option(overallStatus).or(UNKNOWN);
            cause = option(cause).or("");
            failingSlices = option(failingSlices).or(List.of());
            timestampMs = option(timestampMs).or(0L);
        }

        static StatusSample statusSample(String response) {
            return OutputFormatter.isErrorResponse(response)
                   ? unreadable()
                   : CliJson.mapper()
                            .readString(response, StatusSample.class)
                            .or(unreadable());
        }

        private static StatusSample unreadable() {
            return new StatusSample(UNKNOWN, "", List.of(), 0L);
        }

        boolean isRecordedFailure() {
            return timestampMs != 0 && !isComplete(overallStatus);
        }
    }

    record unused() implements DeploymentWait {}
}
