// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster.init;

import java.util.List;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;


public sealed interface ClusterInitError extends Cause {
    /// Names the CORE tier specifically. The old wording said "nodes", ambiguous in exactly the way
    /// #1019 was about: the number that matters for quorum is the consensus tier, not the fleet, and
    /// workers are not bounded by it.
    ///
    /// The message offers NO escape hatch, deliberately. Round 1 ended it with "For local
    /// single-process dev/test, use --target forge." — which the round-1 review refuted (S3):
    /// `ClusterInitCommand#buildAnswersForTarget` routes `case DOCKER, FORGE` through the same
    /// `requestedSplit()` and so through this same minimum, and `init --target forge --core-nodes 3`
    /// exits 1 quoting this very sentence. A remedy that re-triggers the error it is printed under is
    /// worse than none: it sends the reader round a loop and costs them the trust to believe the rest
    /// of the message. There is no supported sub-5 topology to point at (see `ClusterSizeGate` for the
    /// structural floor of 3, which is not a creation-time option), so the message stops at the real
    /// remedies — raise `--core-nodes`, or add the capacity as workers.
    record TooFewCoreNodes(int got) implements ClusterInitError {
        @Override
        public String message() {
            return "Aether requires at least " + CoreWorkerSplit.MINIMUM_CORE_NODES
                 + " core nodes (got " + got
                 + "). A smaller core has no fault budget during maintenance: a rolling restart takes "
                 + "one node down and any further fault then loses quorum. Use --core-nodes " + CoreWorkerSplit.MINIMUM_CORE_NODES
                 + ", 7 (recommended) or " + CoreWorkerSplit.MAXIMUM_CORE_NODES
                 + "; add further capacity with --worker-nodes, which this limit does not bound.";
        }
    }

    record InvalidTopology(String detail) implements ClusterInitError {
        @Override
        public String message() {
            return "Invalid topology: " + detail;
        }
    }

    /// #311 — the existing output cannot be merged into because it does not parse. Refused rather
    /// than overwritten: the operator's edits are what a merge exists to keep.
    record OutputUnreadable(String path, String detail) implements ClusterInitError {
        @Override
        public String message() {
            return "Output file " + path
                 + " exists and the merge cannot read it (" + detail
                 + "). Fix it, or re-run with --force to overwrite.";
        }

        @Override
        public String clientMessage() {
            return "The existing output file cannot be read";
        }
    }

    /// #311 — the existing output needs edits to match the new answers — init-generated keys
    /// whose values differ, or generated keys and `[[…]]` rules it lacks — and batch mode has no
    /// operator to ask. Refused with the list, file untouched: `--merge` applies exactly these
    /// edits, `--force` overwrites the file. A missing rule is listed because appending it can
    /// re-open a port the operator narrowed or removed.
    record OutputDiffers(String path, List<String> changes, List<String> additions) implements ClusterInitError {
        @Override
        public String message() {
            return "Output file " + path
                 + " exists: " + changes.size()
                 + " init-generated key(s) differ from the new answers and " + additions.size()
                 + " would be added:\n  " + String.join("\n  ", changes) + (changes.isEmpty() || additions.isEmpty()
                                                                            ? ""
                                                                            : "\n  ") + String.join("\n  ", additions)
                 + "\nRe-run with --merge to apply these edits, or --force to overwrite the whole file.";
        }
    }

    /// #311 — a refusal from inside the merge: the line index and the parser disagree, or the merged text
    /// does not parse. Either is a defect here, never in the operator's file — reported, and the
    /// file is left alone.
    ///
    /// `clientDetail` is the client-safe text of `detail` (#2108): a detail framed around another cause is built with
    /// [#framing], which derives it from that cause's `clientMessage()`, never its `message()`.
    record MergeError(String detail, String clientDetail) implements ClusterInitError {
        public MergeError(String detail) {
            this(detail, detail);
        }

        public static MergeError framing(Cause cause, Fn1<String, String> frame) {
            return new MergeError(frame.apply(cause.message()),
                                  frame.apply(cause.clientMessage()));
        }

        @Override
        public String message() {
            return describe(detail);
        }

        @Override
        public String clientMessage() {
            return describe(clientDetail);
        }

        private static String describe(String why) {
            return "Merge into the existing file was not attempted (" + why
                 + "). Re-run with --force to overwrite, and report this.";
        }
    }

    record MissingField(String name) implements ClusterInitError {
        @Override
        public String message() {
            return "Required field missing or invalid: " + name;
        }
    }

    /// A cloud target reached config generation with no instance type, and there is deliberately
    /// NO default to fall back on.
    ///
    /// Cloud providers RETIRE instance types. `ClusterConfigWizard.defaultInstanceFor` used to
    /// answer this with `cx21` (Hetzner), `t3.medium` (AWS), `e2-medium` (GCP) and `Standard_B2s`
    /// (Azure), and Hetzner has since deleted `cx21` from its catalogue — so pressing Enter through
    /// the wizard produced a config that could not provision in ANY region.
    ///
    /// The defect is LATENT, not observed. An earlier draft of this comment blamed the `cx21`
    /// default for three `422 (invalid_input): unsupported location for server type` failures on
    /// 2026-09-10; that attribution was wrong and is corrected here. Those runs passed `cpx11`
    /// explicitly, and their cause remains undiagnosed. Only the interactive wizard could ever
    /// reach the default — the `--non-interactive` path already refused a missing
    /// `--instance-type` — so no batch invocation was ever exposed to it.
    ///
    /// A baked-in default is a snapshot of someone else's catalogue and rots with no signal on
    /// this side, so the operator is required to supply the value. The message names the flag and
    /// the provider because the catalogue that has to be consulted is the provider's, not ours.
    record InstanceTypeRequired(String provider) implements ClusterInitError {
        @Override
        public String message() {
            return "No instance type given for cloud provider '" + provider
                 + "', and Aether ships no default on purpose: supply --instance-type. "
                 + "Providers retire instance types and vary availability by location, so the value "
                 + "must come from " + provider
                 + "'s CURRENT catalogue for the chosen region.";
        }
    }

    /// A cloud target reached config generation with no region, and there is deliberately NO
    /// default to fall back on.
    ///
    /// The reason is NOT catalogue rot — provider location sets are comparatively stable. It is
    /// that a defaulted region silently decides WHERE THE OPERATOR'S DATA PHYSICALLY LIVES, which
    /// is a data-residency and jurisdiction question (GDPR, sovereignty, latency, egress cost) that
    /// a tool must not answer on someone's behalf by falling through to a literal.
    ///
    /// Note the failure modes differ, and the safer-looking one is the dangerous one: a wrong
    /// instance type FAILS LOUD at the provider API, whereas a wrong region PROVISIONS PERFECTLY
    /// and is discovered by an auditor. "We put your cluster in Helsinki because you did not say"
    /// is the worse outcome precisely because it succeeds.
    record RegionRequired(String provider) implements ClusterInitError {
        @Override
        public String message() {
            return "No region given for cloud provider '" + provider
                 + "', and Aether ships no default on purpose: supply --region. "
                 + "The region decides which jurisdiction your cluster's data physically resides in, "
                 + "so it must be chosen deliberately for your residency, latency and egress "
                 + "requirements — never inherited from a default.";
        }
    }

    /// A gcp target reached config generation with no zone. gcp's integration requires one, and there is NO
    /// default: a defaulted `<region>-a` names a zone that does not exist for some regions (europe-west1 has
    /// b, c and d), passes validation, and fails only at VM create.
    record ZoneRequired(String provider) implements ClusterInitError {
        @Override
        public String message() {
            return "No zone given for cloud provider '" + provider
                 + "', and Aether ships no default on purpose: supply --zone. "
                 + "A zone name derived from the region can name one that does not exist.";
        }
    }

    /// A cloud target selected a preset that carries admin-scoped rules but supplied no admin CIDR.
    ///
    /// `FirewallPresets.addAdminScoped` opens port 22 (bootstrap SSH) and the management port to
    /// the operator's network, and is reached from BOTH `standardRules` and `restrictiveRules`.
    /// Only RESTRICTIVE was ever given the CIDR, so `--firewall=standard` — THE DEFAULT — generated
    /// a config with neither rule. Bootstrap deploys the runtime over SSH and its Phase 7 readiness
    /// gate polls the management API on each node's public address, so that config cannot bootstrap
    /// even against perfectly healthy nodes.
    ///
    /// The CIDR is REQUIRED rather than auto-detected. Detecting the operator's current address and
    /// baking it in silently is the same class of failure as a defaulted region: it succeeds, and
    /// the wrong network is discovered later — behind NAT, on a dynamic address, or when the
    /// cluster is administered from somewhere else entirely, the detected value is simply wrong.
    record AdminCidrRequired(String preset) implements ClusterInitError {
        @Override
        public String message() {
            return "Firewall preset " + preset
                 + " scopes bootstrap SSH (port 22) and the management API to an admin network, "
                 + "but no admin CIDR was given: supply --admin-cidr. "
                 + "Without it neither rule is emitted and `aether cluster bootstrap` cannot reach "
                 + "the nodes it provisions. It is not auto-detected on purpose — a detected address "
                 + "is silently wrong behind NAT, on a dynamic IP, or when you administer the "
                 + "cluster from elsewhere. Use --firewall=open only if you secure the network yourself.";
        }
    }

    /// A cloud target reached config generation with no SSH public key.
    ///
    /// `aether cluster init --target cloud` used to write NO SSH reference anywhere, while
    /// `SshKeyResolver.resolveOrFailIfCloud` refuses any cloud cluster that cannot resolve one. So
    /// `init` printed "Next: run bootstrap" and `bootstrap` then rejected the very file `init` had
    /// just produced. The two halves were each correct and their composition was not.
    ///
    /// Nothing is inferred here: a key could have been guessed from `~/.ssh/id_*.pub`, but picking
    /// which identity may administer a cluster is the operator's decision, not a default.
    record SshPublicKeyRequired() implements ClusterInitError {
        @Override
        public String message() {
            return "A cloud target needs an SSH public key and none was given: supply "
                 + "--ssh-public-key <path>. Provisioned VMs get this key injected at create time, "
                 + "and `aether cluster bootstrap` refuses a cloud cluster whose key it cannot "
                 + "resolve — without it the config this command writes cannot be bootstrapped. "
                 + "It is not inferred from ~/.ssh on purpose: which identity may administer the "
                 + "cluster is your decision.";
        }
    }

    /// A flag that does nothing for the chosen target is refused rather than silently swallowed.
    /// `--ssh-key` names the PRIVATE key used to reach existing SSH hosts; a cloud target provisions
    /// new VMs and needs the PUBLIC key instead, so accepting it here only looked like it worked.
    record FlagNotApplicable(String flag, String target, String instead) implements ClusterInitError {
        @Override
        public String message() {
            return flag + " does not apply to a " + target + " target and would be ignored: " + instead;
        }
    }

    /// #1199 — the config `init` generated fails the parser or validator `aether cluster bootstrap`
    /// runs, so writing it would hand the operator a file bootstrap then refuses. Nothing is written.
    record GeneratedConfigInvalid(String detail) implements ClusterInitError {
        @Override
        public String message() {
            return "Generated config would be rejected by 'aether cluster bootstrap', so it was not written: " + detail;
        }

        @Override
        public String clientMessage() {
            return "Generated cluster configuration is invalid";
        }
    }

    record InvalidValue(String field, String got, String expected) implements ClusterInitError {
        @Override
        public String message() {
            return "Invalid " + field + " '" + got + "': " + expected;
        }
    }

    /// [InvalidValue] for a field that carries a secret or names its variable: what was typed is not repeated.
    record InvalidSecretField(String field, String expected) implements ClusterInitError {
        @Override
        public String message() {
            return "Invalid " + field + ": " + expected;
        }
    }

    /// Standard input ran out while a required question was still unanswered.
    ///
    /// Distinct from [Aborted]: nobody typed `abort`, the input simply ended. Reported rather than
    /// silently completing from defaults — assembling the unanswered half of a cluster config from
    /// fallbacks is the failure this whole change removes.
    enum InputExhausted implements ClusterInitError {
        INSTANCE;
        @Override
        public String message() {
            return "Input ended before every required answer was given. "
                 + "Run `aether cluster init` on a terminal, or use --non-interactive with the "
                 + "required flags (--region, --instance-type, --ssh-public-key, --admin-cidr).";
        }
    }

    /// The merge into an existing file was offered and refused; the file is as it was.
    enum EditsDeclined implements ClusterInitError {
        INSTANCE;
        @Override
        public String message() {
            return "Edits declined; the file was left untouched.";
        }
    }

    enum Aborted implements ClusterInitError {
        INSTANCE;
        @Override
        public String message() {
            return "Wizard aborted by operator.";
        }
    }

    record ConfigValidationFailed(String detail) implements ClusterInitError {
        @Override
        public String message() {
            return "Generated configuration failed validation: " + detail;
        }
    }

    record IoFailure(String path, String reason) implements ClusterInitError {
        @Override
        public String message() {
            return "Failed to write " + path + ": " + reason;
        }

        @Override
        public String clientMessage() {
            return "Failed to write the output file";
        }
    }
}
