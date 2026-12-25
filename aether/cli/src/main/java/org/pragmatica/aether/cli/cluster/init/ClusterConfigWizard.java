// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster.init;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.pragmatica.aether.cli.CliEnvironment;
import org.pragmatica.aether.cli.Prompt;
import org.pragmatica.aether.cli.cluster.init.ClusterConfigAnswers.CloudAnswers;
import org.pragmatica.aether.cli.cluster.init.ClusterConfigAnswers.DatabaseAnswers;
import org.pragmatica.aether.cli.cluster.init.ClusterConfigAnswers.DatabaseAnswers.PasswordSource;
import org.pragmatica.aether.cli.cluster.init.ClusterConfigAnswers.SecretAnswers;
import org.pragmatica.aether.cli.cluster.init.ClusterConfigAnswers.SshAnswers;
import org.pragmatica.aether.cli.cluster.init.ClusterConfigAnswers.TlsAnswers;
import org.pragmatica.aether.config.cluster.CloudProviderName;
import org.pragmatica.aether.config.cluster.FirewallRule;
import org.pragmatica.aether.config.cluster.SourceType;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;


public class ClusterConfigWizard {
    private static final String DEFAULT_CLUSTER_VERSION = "1.0.0";
    private static final String BACK_KEYWORD = "back";
    private static final String ABORT_KEYWORD = "abort";

    private final Prompt prompt;

    public ClusterConfigWizard() {
        this(new Prompt());
    }

    public ClusterConfigWizard(Prompt prompt) {
        this.prompt = prompt;
    }

    public Result<ClusterConfigAnswers> run() {
        var steps = steps();
        var history = new ArrayDeque<ClusterConfigAnswers>();
        var state = blankState();
        var index = 0;

        while (index < steps.size()) {
            var step = steps.get(index);

            if (!step.applies().test(state)) {
                index++;
                continue;
            }

            var result = step.def().run(state, prompt);

            switch (result) {
                case StepResult.Continue cont -> {
                    history.push(state);
                    state = cont.answers();
                    index++;
                }
                case StepResult.Back _ -> {
                    var previousIndex = previousApplicableIndex(steps, index, history);

                    if (previousIndex < 0) {
                        return ClusterInitError.Aborted.INSTANCE.result();
                    }

                    state = history.pop();
                    index = previousIndex;
                }
                case StepResult.Abort abort -> {
                    return abort.cause()
                                .result();
                }
            }
        }

        return Result.success(state);
    }

    private static int previousApplicableIndex(List<NamedStep> steps,
                                               int currentIndex,
                                               Deque<ClusterConfigAnswers> history) {
        if (history.isEmpty()) {
            return -1;
        }

        var previousState = history.peek();

        for (int i = currentIndex - 1; i >= 0; i--) {
            if (steps.get(i).applies().test(previousState)) {
                return i;
            }
        }

        return -1;
    }

    private static ClusterConfigAnswers blankState() {
        return new ClusterConfigAnswers("",
                                        DEFAULT_CLUSTER_VERSION,
                                        SourceType.DOCKER,
                                        Option.none(),
                                        Option.none(),
                                        new CoreWorkerSplit(CoreWorkerSplit.MINIMUM_CORE_NODES, 0),
                                        Option.none(),
                                        FirewallPreset.STANDARD,
                                        Option.none(),
                                        Option.none(),
                                        List.of(),
                                        new TlsAnswers.Skipped(),
                                        new SecretAnswers.Skipped());
    }

    private List<NamedStep> steps() {
        return List.of(new NamedStep("Cluster name", _ -> true, ClusterConfigWizard::stepClusterName),
                       new NamedStep("Deployment target", _ -> true, ClusterConfigWizard::stepDeploymentTarget),
                       new NamedStep("Cloud provider", isTarget(SourceType.CLOUD), ClusterConfigWizard::stepCloud),
                       new NamedStep("SSH hosts", isTarget(SourceType.SSH), ClusterConfigWizard::stepSsh),
                       new NamedStep("Topology", _ -> true, ClusterConfigWizard::stepTopology),
                       new NamedStep("Database", _ -> true, ClusterConfigWizard::stepDatabase),
                       new NamedStep("Firewall", needsFirewall(), ClusterConfigWizard::stepFirewall),
                       new NamedStep("TLS and cluster secret", needsSecurity(), ClusterConfigWizard::stepSecurity),
                       new NamedStep("Review", _ -> true, ClusterConfigWizard::stepReview));
    }

    private static Predicate<ClusterConfigAnswers> isTarget(SourceType type) {
        return state -> state.target() == type;
    }

    private static Predicate<ClusterConfigAnswers> needsFirewall() {
        return state -> state.target() == SourceType.CLOUD || state.target() == SourceType.SSH;
    }

    private static Predicate<ClusterConfigAnswers> needsSecurity() {
        return state -> state.target() == SourceType.CLOUD || state.target() == SourceType.SSH;
    }

    private static StepResult stepClusterName(ClusterConfigAnswers state, Prompt prompt) {
        return guardedPrompt(prompt,
                             "Cluster name",
                             state.clusterName(),
                             raw -> validatedContinue(raw,
                                                      InputValidators::validateClusterName,
                                                      name -> stepClusterName(state, prompt),
                                                      name -> new StepResult.Continue(stateWithClusterName(state, name))));
    }

    private static ClusterConfigAnswers stateWithClusterName(ClusterConfigAnswers state, String name) {
        return new ClusterConfigAnswers(name,
                                        state.clusterVersion(),
                                        state.target(),
                                        state.cloud(),
                                        state.ssh(),
                                        state.topology(),
                                        state.database(),
                                        state.firewallPreset(),
                                        state.adminCidr(),
                                        state.internalCidr(),
                                        state.customFirewallRules(),
                                        state.tls(),
                                        state.secret());
    }

    private static StepResult stepDeploymentTarget(ClusterConfigAnswers state, Prompt prompt) {
        var target = prompt.choice("Deployment target",
                                   Arrays.asList(SourceType.values()),
                                   state.target());

        return new StepResult.Continue(stateWithTarget(state, target));
    }

    private static ClusterConfigAnswers stateWithTarget(ClusterConfigAnswers state, SourceType target) {
        var cloud = target == SourceType.CLOUD
                    ? state.cloud()
                    : Option.<CloudAnswers> none();
        var ssh = target == SourceType.SSH
                  ? state.ssh()
                  : Option.<SshAnswers> none();
        var firewallApplies = target == SourceType.CLOUD || target == SourceType.SSH;
        var firewallPreset = firewallApplies
                             ? state.firewallPreset()
                             : FirewallPreset.STANDARD;
        var adminCidr = firewallApplies
                        ? state.adminCidr()
                        : Option.<String> none();
        var internalCidr = firewallApplies
                           ? state.internalCidr()
                           : Option.<String> none();
        var customRules = firewallApplies
                          ? state.customFirewallRules()
                          : List.<FirewallRule> of();
        var tls = firewallApplies
                  ? state.tls()
                  : (TlsAnswers) new TlsAnswers.Skipped();
        var secret = firewallApplies
                     ? state.secret()
                     : (SecretAnswers) new SecretAnswers.Skipped();

        return new ClusterConfigAnswers(state.clusterName(),
                                        state.clusterVersion(),
                                        target,
                                        cloud,
                                        ssh,
                                        state.topology(),
                                        state.database(),
                                        firewallPreset,
                                        adminCidr,
                                        internalCidr,
                                        customRules,
                                        tls,
                                        secret);
    }

    private static StepResult stepCloud(ClusterConfigAnswers state, Prompt prompt) {
        var existing = state.cloud();
        var defaultProvider = existing.map(CloudAnswers::provider).or(CloudProviderName.HETZNER);
        var provider = prompt.choice("Cloud provider",
                                     Arrays.asList(CloudProviderName.values()),
                                     defaultProvider);

        return cloudRegionPrompt(state, provider, existing, prompt);
    }

    /// A rejected region re-asks the REGION, not the whole cloud step. Re-entering `stepCloud` would
    /// re-ask the provider as well and, on exhausted input, recurse without bound — a
    /// `StackOverflowError` for `aether cluster init < /dev/null`. Mirrors [#cloudInstancePrompt],
    /// which already retried only itself.
    private static StepResult cloudRegionPrompt(ClusterConfigAnswers state,
                                                CloudProviderName provider,
                                                Option<CloudAnswers> existing,
                                                Prompt prompt) {
        var defaultRegion = existing.filter(cloud -> cloud.provider() == provider).map(CloudAnswers::region).or("");

        return guardedPrompt(prompt,
                             regionQuestion(provider),
                             defaultRegion,
                             regionRaw -> validatedContinue(regionRaw,
                                                            raw -> requireRegion(provider, raw),
                                                            _ -> cloudRegionPrompt(state, provider, existing, prompt),
                                                            region -> cloudZonePrompt(state,
                                                                                      provider,
                                                                                      region,
                                                                                      existing,
                                                                                      prompt)));
    }

    /// gcp only: its integration requires a zone and there is NO default (see [ClusterInitError.ZoneRequired]). Every other
    /// provider continues with an empty zone.
    private static StepResult cloudZonePrompt(ClusterConfigAnswers state,
                                              CloudProviderName provider,
                                              String region,
                                              Option<CloudAnswers> existing,
                                              Prompt prompt) {
        if (provider != CloudProviderName.GCP) {
            return cloudInstancePrompt(state, provider, region, "", existing, prompt);
        }

        var defaultZone = existing.filter(cloud -> cloud.provider() == provider).map(CloudAnswers::zone).or("");

        return guardedPrompt(prompt,
                             "Zone (required — a gcp zone inside the region; no default)",
                             defaultZone,
                             zoneRaw -> validatedContinue(zoneRaw,
                                                          raw -> Verify.ensure(raw,
                                                                               Verify.Is::present,
                                                                               new ClusterInitError.ZoneRequired(provider.value()))
                                                                       .map(String::trim),
                                                          _ -> cloudZonePrompt(state, provider, region, existing, prompt),
                                                          zone -> cloudInstancePrompt(state,
                                                                                      provider,
                                                                                      region,
                                                                                      zone,
                                                                                      existing,
                                                                                      prompt)));
    }

    private static StepResult cloudInstancePrompt(ClusterConfigAnswers state,
                                                  CloudProviderName provider,
                                                  String region,
                                                  String zone,
                                                  Option<CloudAnswers> existing,
                                                  Prompt prompt) {
        var defaultInstance = existing.filter(cloud -> cloud.provider() == provider)
                                      .map(CloudAnswers::instanceType)
                                      .or("");

        return guardedPrompt(prompt,
                             instanceTypeQuestion(provider),
                             defaultInstance,
                             instanceRaw -> validatedContinue(instanceRaw,
                                                              raw -> requireInstanceType(provider, raw),
                                                              _ -> cloudInstancePrompt(state,
                                                                                       provider,
                                                                                       region,
                                                                                       zone,
                                                                                       existing,
                                                                                       prompt),
                                                              instance -> cloudCredentialPrompt(state,
                                                                                                provider,
                                                                                                region,
                                                                                                zone,
                                                                                                instance,
                                                                                                existing,
                                                                                                new LinkedHashMap<>(),
                                                                                                prompt)));
    }

    /// The provider is named in the question because no suggestion is offered: a region is a
    /// jurisdiction choice, and the operator has to make it deliberately. See
    /// [ClusterInitError.RegionRequired].
    private static String regionQuestion(CloudProviderName provider) {
        return "Region (required — a " + provider.value() + " location; decides where your data resides)";
    }

    /// There is NO region default, on purpose — see [ClusterInitError.RegionRequired]. Unlike the
    /// instance type, the argument is not catalogue rot: a defaulted region SUCCEEDS and silently
    /// places the cluster's data in a jurisdiction nobody chose.
    private static Result<String> requireRegion(CloudProviderName provider, String raw) {
        return Verify.ensure(raw,
                             Verify.Is::present,
                             new ClusterInitError.RegionRequired(provider.value()))
                     .map(String::trim);
    }

    /// The provider is named in the question because no suggestion is offered: the operator has to
    /// know WHOSE catalogue to consult before answering. Coming back to an already-answered wizard
    /// still re-offers the previous answer — that value came from the operator, not from us.
    private static String instanceTypeQuestion(CloudProviderName provider) {
        return "Instance type (required — use a type from " + provider.value() + "'s current catalogue)";
    }

    /// There is NO instance-type default, on purpose — see
    /// [ClusterInitError.InstanceTypeRequired] for why it was removed. An empty answer
    /// re-prompts with a message naming `--instance-type` and the provider whose catalogue governs
    /// the value, so the interactive and `--non-interactive` paths refuse for the same stated reason.
    private static Result<String> requireInstanceType(CloudProviderName provider, String raw) {
        return Verify.ensure(raw,
                             Verify.Is::present,
                             new ClusterInitError.InstanceTypeRequired(provider.value()))
                     .map(String::trim);
    }

    /// One env-var question per credential key the provider needs (#2059: aws, gcp and azure need several; hetzner one). Each
    /// answer is kept under its key, so what the operator types reaches the generated `${env:...}` reference.
    private static StepResult cloudCredentialPrompt(ClusterConfigAnswers state,
                                                    CloudProviderName provider,
                                                    String region,
                                                    String zone,
                                                    String instance,
                                                    Option<CloudAnswers> existing,
                                                    Map<String, String> collected,
                                                    Prompt prompt) {
        var remaining = CloudAnswers.credentialKeys(provider)
                                    .stream()
                                    .filter(key -> !collected.containsKey(key))
                                    .toList();

        if (remaining.isEmpty()) {
            return cloudSshKeyPrompt(state, provider, region, zone, instance, collected, existing, prompt);
        }

        var key = remaining.getFirst();
        var defaultEnvVar = existing.filter(cloud -> cloud.provider() == provider)
                                    .flatMap(cloud -> Option.option(cloud.credentialEnvVars().get(key)))
                                    .or(CloudAnswers.defaultEnvVar(provider, key));

        return guardedPrompt(prompt,
                             provider == CloudProviderName.HETZNER
                             ? "Credential env var name"
                             : "Env var holding " + provider.value() + " " + key,
                             defaultEnvVar,
                             envRaw -> validatedContinue(envRaw,
                                                         InputValidators::validateEnvVarName,
                                                         _ -> cloudCredentialPrompt(state,
                                                                                    provider,
                                                                                    region,
                                                                                    zone,
                                                                                    instance,
                                                                                    existing,
                                                                                    collected,
                                                                                    prompt),
                                                         envVar -> {
                                                             var next = new LinkedHashMap<>(collected);

                                                             next.put(key, envVar);

                                                             return cloudCredentialPrompt(state,
                                                                                          provider,
                                                                                          region,
                                                                                          zone,
                                                                                          instance,
                                                                                          existing,
                                                                                          next,
                                                                                          prompt);
                                                         }));
    }

    /// The last cloud answer, and the one whose absence used to make the generated config
    /// un-bootstrappable — see [ClusterInitError.SshPublicKeyRequired]. Required, and NOT inferred
    /// from `~/.ssh`: which identity may administer the cluster is the operator's decision.
    private static StepResult cloudSshKeyPrompt(ClusterConfigAnswers state,
                                                CloudProviderName provider,
                                                String region,
                                                String zone,
                                                String instance,
                                                Map<String, String> envVars,
                                                Option<CloudAnswers> existing,
                                                Prompt prompt) {
        var defaultKey = existing.map(CloudAnswers::sshPublicKeyPath).or("");

        return guardedPrompt(prompt,
                             "SSH public key path (required — injected into provisioned VMs, e.g. ~/.ssh/id_ed25519.pub)",
                             defaultKey,
                             keyRaw -> validatedContinue(keyRaw,
                                                         ClusterConfigWizard::requireSshPublicKey,
                                                         _ -> cloudSshKeyPrompt(state,
                                                                                provider,
                                                                                region,
                                                                                zone,
                                                                                instance,
                                                                                envVars,
                                                                                existing,
                                                                                prompt),
                                                         keyPath -> new StepResult.Continue(stateWithCloud(state,
                                                                                                           new CloudAnswers(provider,
                                                                                                                            region,
                                                                                                                            zone,
                                                                                                                            instance,
                                                                                                                            envVars,
                                                                                                                            keyPath)))));
    }

    private static Result<String> requireSshPublicKey(String raw) {
        return Verify.ensure(raw,
                             Verify.Is::present,
                             new ClusterInitError.SshPublicKeyRequired())
                     .map(String::trim);
    }

    private static ClusterConfigAnswers stateWithCloud(ClusterConfigAnswers state, CloudAnswers cloud) {
        return new ClusterConfigAnswers(state.clusterName(),
                                        state.clusterVersion(),
                                        state.target(),
                                        Option.some(cloud),
                                        state.ssh(),
                                        state.topology(),
                                        state.database(),
                                        state.firewallPreset(),
                                        state.adminCidr(),
                                        state.internalCidr(),
                                        state.customFirewallRules(),
                                        state.tls(),
                                        state.secret());
    }

    /// The credential env vars keep their conventional defaults while region, zone and instance type lost theirs, and the
    /// distinction is the FAILURE MODE, not the stability of the value: a default env var names only WHERE A SECRET IS READ
    /// FROM, and a wrong or unset one fails loud (the placeholder is left unresolved with a WARN, then the provider or the
    /// compose-time check refuses). A region or zone default SUCCEEDS while being wrong.
    private static StepResult stepSsh(ClusterConfigAnswers state, Prompt prompt) {
        var existing = state.ssh();
        var defaultHosts = existing.map(ssh -> String.join(",", ssh.hosts())).or("");

        return guardedPrompt(prompt,
                             "Hosts (comma-separated)",
                             defaultHosts,
                             hostsRaw -> sshHostsContinue(state, hostsRaw, existing, prompt));
    }

    private static StepResult sshHostsContinue(ClusterConfigAnswers state,
                                               String hostsRaw,
                                               Option<SshAnswers> existing,
                                               Prompt prompt) {
        return parseAndValidateHosts(hostsRaw).fold(cause -> reportAndRetryStep(cause, () -> stepSsh(state, prompt)),
                                                    hosts -> sshUserPrompt(state, hosts, existing, prompt));
    }

    private static StepResult reportAndRetryStep(Cause cause, Supplier<StepResult> retry) {
        System.out.println("  ✗ " + cause.message());

        return retry.get();
    }

    private static StepResult sshUserPrompt(ClusterConfigAnswers state,
                                            List<String> hosts,
                                            Option<SshAnswers> existing,
                                            Prompt prompt) {
        var defaultUser = existing.map(SshAnswers::user).or("aether");

        return guardedPrompt(prompt,
                             "SSH user",
                             defaultUser,
                             userRaw -> validatedContinue(userRaw,
                                                          ClusterConfigWizard::nonEmpty,
                                                          _ -> sshUserPrompt(state, hosts, existing, prompt),
                                                          user -> sshKeyPrompt(state, hosts, user, existing, prompt)));
    }

    private static StepResult sshKeyPrompt(ClusterConfigAnswers state,
                                           List<String> hosts,
                                           String user,
                                           Option<SshAnswers> existing,
                                           Prompt prompt) {
        var defaultKey = existing.map(ssh -> ssh.keyPath()
                                                .toString()).or("~/.ssh/id_ed25519");

        return guardedPrompt(prompt,
                             "SSH private key path",
                             defaultKey,
                             keyRaw -> sshPortPrompt(state, hosts, user, expandHome(keyRaw), existing, prompt));
    }

    private static StepResult sshPortPrompt(ClusterConfigAnswers state,
                                            List<String> hosts,
                                            String user,
                                            Path keyPath,
                                            Option<SshAnswers> existing,
                                            Prompt prompt) {
        var defaultPort = existing.map(ssh -> String.valueOf(ssh.port())).or("22");

        return guardedPrompt(prompt,
                             "SSH port",
                             defaultPort,
                             portRaw -> validatedContinue(portRaw,
                                                          InputValidators::validatePort,
                                                          _ -> sshPortPrompt(state,
                                                                             hosts,
                                                                             user,
                                                                             keyPath,
                                                                             existing,
                                                                             prompt),
                                                          port -> new StepResult.Continue(stateWithSsh(state,
                                                                                                       new SshAnswers(hosts,
                                                                                                                      user,
                                                                                                                      keyPath,
                                                                                                                      port)))));
    }

    private static ClusterConfigAnswers stateWithSsh(ClusterConfigAnswers state, SshAnswers ssh) {
        return new ClusterConfigAnswers(state.clusterName(),
                                        state.clusterVersion(),
                                        state.target(),
                                        state.cloud(),
                                        Option.some(ssh),
                                        state.topology(),
                                        state.database(),
                                        state.firewallPreset(),
                                        state.adminCidr(),
                                        state.internalCidr(),
                                        state.customFirewallRules(),
                                        state.tls(),
                                        state.secret());
    }

    // RET-06: `raw` is raw user host input; the null/blank coalesce is parse-boundary validation.
    @SuppressWarnings("JBCT-RET-06")
    private static Result<List<String>> parseAndValidateHosts(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ClusterInitError.InvalidValue("hosts", "", "must not be empty").result();
        }

        var parts = raw.split(",");
        var validated = new ArrayList<String>(parts.length);

        for (var part : parts) {
            var trimmed = part.trim();

            if (trimmed.isEmpty()) {
                continue;
            }

            var validation = InputValidators.validateHostnameOrIp(trimmed);
            var stepOutcome = validation.fold(cause -> ((ClusterInitError) cause).<List<String>> result(),
                                              host -> appendHost(validated, host));

            if (!stepOutcome.isSuccess()) {
                return stepOutcome;
            }
        }

        if (validated.isEmpty()) {
            return new ClusterInitError.InvalidValue("hosts", raw, "must contain at least one host").result();
        }

        return Result.success(List.copyOf(validated));
    }

    private static Result<List<String>> appendHost(ArrayList<String> validated, String host) {
        validated.add(host);

        return Result.success(validated);
    }

    private static Path expandHome(String raw) {
        if (raw.startsWith("~/")) {
            return CliEnvironment.current()
                                 .home()
                                 .resolve(raw.substring(2));
        }

        if ("~".equals(raw)) {
            return CliEnvironment.current().home();
        }

        return Path.of(raw);
    }

    private static StepResult stepTopology(ClusterConfigAnswers state, Prompt prompt) {
        if (state.target() == SourceType.SSH) {
            return sshTopology(state, prompt);
        }

        return promptedCore(state, prompt);
    }

    /// #1019 — the wizard asks for BOTH tiers rather than a total it then splits. The single-number
    /// question was the interactive face of the same modelling mismatch the CLI flags removed: the
    /// config models core and worker independently, so a total has to be un-inferred again, and the
    /// inference is where `--nodes 5` became a three-node consensus tier.
    private static StepResult sshTopology(ClusterConfigAnswers state, Prompt prompt) {
        return state.ssh()
                    .map(ssh -> promptedSshCore(state,
                                                prompt,
                                                ssh.hosts().size()))
                    .or(ClusterConfigWizard::sshHostsMissing);
    }

    private static StepResult sshHostsMissing() {
        System.out.println("  ✗ SSH hosts not yet collected");

        return new StepResult.Back();
    }

    /// An ssh target's fleet is the host list, so only the CORE size is a question here; the worker
    /// tier is the remainder.
    private static StepResult promptedSshCore(ClusterConfigAnswers state, Prompt prompt, int hostCount) {
        return guardedPrompt(prompt,
                             "Core (consensus) node count, of " + hostCount + " SSH host(s)",
                             defaultCore(state),
                             raw -> parseSshCore(raw, prompt, state, hostCount));
    }

    private static StepResult parseSshCore(String raw, Prompt prompt, ClusterConfigAnswers state, int hostCount) {
        return parseCount(raw).fold(() -> retrySshCore(state, prompt, hostCount),
                                    core -> sshSplitOrFail(state, prompt, core, hostCount));
    }

    private static StepResult retrySshCore(ClusterConfigAnswers state, Prompt prompt, int hostCount) {
        System.out.println("  ✗ expected integer >= " + CoreWorkerSplit.MINIMUM_CORE_NODES);

        return promptedSshCore(state, prompt, hostCount);
    }

    private static StepResult sshSplitOrFail(ClusterConfigAnswers state, Prompt prompt, int core, int hostCount) {
        if (hostCount < core) {
            System.out.println("  ✗ core " + core + " exceeds the " + hostCount + " host(s) given");

            return new StepResult.Back();
        }

        return CoreWorkerSplit.coreWorkerSplit(core, hostCount - core).fold(ClusterConfigWizard::sshTopologyFailure,
                                                                            split -> announceTopology(state, split));
    }

    private static StepResult sshTopologyFailure(Cause cause) {
        System.out.println("  ✗ " + cause.message());

        return new StepResult.Back();
    }

    private static String defaultCore(ClusterConfigAnswers state) {
        return state.topology()
                    .core() >= CoreWorkerSplit.MINIMUM_CORE_NODES
               ? String.valueOf(state.topology().core())
               : String.valueOf(CoreWorkerSplit.MINIMUM_CORE_NODES);
    }

    private static StepResult promptedCore(ClusterConfigAnswers state, Prompt prompt) {
        return guardedPrompt(prompt,
                             "Core (consensus) node count",
                             defaultCore(state),
                             raw -> parseCore(raw, prompt, state));
    }

    private static StepResult parseCore(String raw, Prompt prompt, ClusterConfigAnswers state) {
        return parseCount(raw).fold(() -> retryCore(state, prompt), core -> coreOrRetry(state, prompt, core));
    }

    /// The core answer is checked BEFORE the worker question is asked (#1019 round-1 review, N2).
    /// Previously any integer was accepted here, the worker prompt ran, and `splitOrFail` reported the
    /// core problem only after BOTH answers — sending the operator back through both prompts to fix
    /// one of them.
    ///
    /// Validating with a worker count of ZERO is what isolates the core rules rather than duplicating
    /// them: `coreWorkerSplit` refuses a negative worker and nothing else about the tier, so 0 can
    /// never be the reason this call fails, and every failure it returns is about the core. That keeps
    /// the minimum, the odd rule and the maximum in [CoreWorkerSplit] as the single source — a second
    /// copy here would be free to drift.
    private static StepResult coreOrRetry(ClusterConfigAnswers state, Prompt prompt, int core) {
        return CoreWorkerSplit.coreWorkerSplit(core, 0).fold(cause -> reportCoreFailure(state, prompt, cause),
                                                             _ -> promptedWorker(state, prompt, core));
    }

    private static StepResult reportCoreFailure(ClusterConfigAnswers state, Prompt prompt, Cause cause) {
        System.out.println("  ✗ " + cause.message());

        return promptedCore(state, prompt);
    }

    private static StepResult retryCore(ClusterConfigAnswers state, Prompt prompt) {
        System.out.println("  ✗ expected integer >= " + CoreWorkerSplit.MINIMUM_CORE_NODES);

        return promptedCore(state, prompt);
    }

    private static StepResult promptedWorker(ClusterConfigAnswers state, Prompt prompt, int core) {
        return guardedPrompt(prompt,
                             "Worker node count",
                             String.valueOf(state.topology().worker()),
                             raw -> parseWorker(raw, prompt, state, core));
    }

    private static StepResult parseWorker(String raw, Prompt prompt, ClusterConfigAnswers state, int core) {
        return parseCount(raw).fold(() -> retryWorker(state, prompt, core),
                                    worker -> splitOrFail(state, prompt, core, worker));
    }

    private static StepResult retryWorker(ClusterConfigAnswers state, Prompt prompt, int core) {
        System.out.println("  ✗ expected integer >= 0");

        return promptedWorker(state, prompt, core);
    }

    private static StepResult splitOrFail(ClusterConfigAnswers state, Prompt prompt, int core, int worker) {
        return CoreWorkerSplit.coreWorkerSplit(core, worker).fold(cause -> reportTopologyFailure(state, prompt, cause),
                                                                  split -> announceTopology(state, split));
    }

    private static StepResult reportTopologyFailure(ClusterConfigAnswers state, Prompt prompt, Cause cause) {
        System.out.println("  ✗ " + cause.message());

        return promptedCore(state, prompt);
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Option<Integer> parseCount(String raw) {
        try {
            return Option.some(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException _) {
            return Option.none();
        }
    }

    private static StepResult announceTopology(ClusterConfigAnswers state, CoreWorkerSplit split) {
        System.out.println("  → topology: " + split.core() + " core + " + split.worker() + " worker");

        return new StepResult.Continue(new ClusterConfigAnswers(state.clusterName(),
                                                                state.clusterVersion(),
                                                                state.target(),
                                                                state.cloud(),
                                                                state.ssh(),
                                                                split,
                                                                state.database(),
                                                                state.firewallPreset(),
                                                                state.adminCidr(),
                                                                state.internalCidr(),
                                                                state.customFirewallRules(),
                                                                state.tls(),
                                                                state.secret()));
    }

    private static StepResult stepDatabase(ClusterConfigAnswers state, Prompt prompt) {
        var configure = prompt.confirm("Configure database?",
                                       state.database().isPresent());

        if (!configure) {
            return new StepResult.Continue(stateWithDatabase(state, Option.none()));
        }

        var existing = state.database();
        var defaultHost = existing.map(DatabaseAnswers::host).or("localhost");

        return guardedPrompt(prompt,
                             "Database host",
                             defaultHost,
                             hostRaw -> validatedContinue(hostRaw,
                                                          InputValidators::validateHostnameOrIp,
                                                          _ -> stepDatabase(state, prompt),
                                                          host -> dbPortPrompt(state, host, existing, prompt)));
    }

    private static StepResult dbPortPrompt(ClusterConfigAnswers state,
                                           String host,
                                           Option<DatabaseAnswers> existing,
                                           Prompt prompt) {
        var defaultPort = existing.map(db -> String.valueOf(db.port())).or("5432");

        return guardedPrompt(prompt,
                             "Database port",
                             defaultPort,
                             portRaw -> validatedContinue(portRaw,
                                                          InputValidators::validatePort,
                                                          _ -> dbPortPrompt(state, host, existing, prompt),
                                                          port -> dbNamePrompt(state, host, port, existing, prompt)));
    }

    private static StepResult dbNamePrompt(ClusterConfigAnswers state,
                                           String host,
                                           int port,
                                           Option<DatabaseAnswers> existing,
                                           Prompt prompt) {
        var defaultName = existing.map(DatabaseAnswers::name).or("aether_app");

        return guardedPrompt(prompt,
                             "Database name",
                             defaultName,
                             nameRaw -> validatedContinue(nameRaw,
                                                          ClusterConfigWizard::nonEmpty,
                                                          _ -> dbNamePrompt(state, host, port, existing, prompt),
                                                          name -> dbUserPrompt(state, host, port, name, existing, prompt)));
    }

    private static StepResult dbUserPrompt(ClusterConfigAnswers state,
                                           String host,
                                           int port,
                                           String name,
                                           Option<DatabaseAnswers> existing,
                                           Prompt prompt) {
        var defaultUser = existing.map(DatabaseAnswers::user).or("aether");

        return guardedPrompt(prompt,
                             "Database user",
                             defaultUser,
                             userRaw -> validatedContinue(userRaw,
                                                          ClusterConfigWizard::nonEmpty,
                                                          _ -> dbUserPrompt(state, host, port, name, existing, prompt),
                                                          user -> dbPasswordPrompt(state,
                                                                                   host,
                                                                                   port,
                                                                                   name,
                                                                                   user,
                                                                                   existing,
                                                                                   prompt)));
    }

    private static StepResult dbPasswordPrompt(ClusterConfigAnswers state,
                                               String host,
                                               int port,
                                               String name,
                                               String user,
                                               Option<DatabaseAnswers> existing,
                                               Prompt prompt) {
        var defaultEnv = defaultPasswordIsEnv(existing);
        var useEnv = prompt.confirm("Use environment variable for password?", defaultEnv);

        if (useEnv) {
            var defaultEnvVar = existing.flatMap(db -> extractEnvVar(db.password())).or("DB_PASSWORD");

            return guardedPrompt(prompt,
                                 "Password env var name",
                                 defaultEnvVar,
                                 envRaw -> validatedContinue(envRaw,
                                                             InputValidators::validateEnvVarName,
                                                             _ -> dbPasswordPrompt(state,
                                                                                   host,
                                                                                   port,
                                                                                   name,
                                                                                   user,
                                                                                   existing,
                                                                                   prompt),
                                                             envVar -> new StepResult.Continue(stateWithDatabase(state,
                                                                                                                 Option.some(new DatabaseAnswers(host,
                                                                                                                                                 port,
                                                                                                                                                 name,
                                                                                                                                                 user,
                                                                                                                                                 new PasswordSource.FromEnv(envVar)))))));
        }

        System.out.println("  ⚠  WARNING: plaintext passwords are stored in the generated TOML file.");
        System.out.println("              For production, prefer the environment-variable option.");
        var defaultPlain = existing.flatMap(db -> extractPlaintext(db.password())).or("");

        return guardedPrompt(prompt,
                             "Password (plaintext)",
                             defaultPlain,
                             passRaw -> new StepResult.Continue(stateWithDatabase(state,
                                                                                  Option.some(new DatabaseAnswers(host,
                                                                                                                  port,
                                                                                                                  name,
                                                                                                                  user,
                                                                                                                  new PasswordSource.Plaintext(passRaw))))));
    }

    private static boolean defaultPasswordIsEnv(Option<DatabaseAnswers> existing) {
        return existing.map(db -> db.password() instanceof PasswordSource.FromEnv)
                       .or(true);
    }

    private static Option<String> extractEnvVar(PasswordSource source) {
        return switch (source) {
            case PasswordSource.FromEnv fromEnv -> Option.some(fromEnv.envVar());
            case PasswordSource.Plaintext _ -> Option.none();
        };
    }

    private static Option<String> extractPlaintext(PasswordSource source) {
        return switch (source) {
            case PasswordSource.FromEnv _ -> Option.none();
            case PasswordSource.Plaintext plain -> Option.some(plain.value());
        };
    }

    private static ClusterConfigAnswers stateWithDatabase(ClusterConfigAnswers state,
                                                          Option<DatabaseAnswers> database) {
        return new ClusterConfigAnswers(state.clusterName(),
                                        state.clusterVersion(),
                                        state.target(),
                                        state.cloud(),
                                        state.ssh(),
                                        state.topology(),
                                        database,
                                        state.firewallPreset(),
                                        state.adminCidr(),
                                        state.internalCidr(),
                                        state.customFirewallRules(),
                                        state.tls(),
                                        state.secret());
    }

    private static StepResult stepFirewall(ClusterConfigAnswers state, Prompt prompt) {
        var preset = prompt.choice("Firewall preset",
                                   Arrays.asList(FirewallPreset.values()),
                                   state.firewallPreset());

        return switch (preset) {
            case STANDARD -> firewallStandard(state, prompt);
            case RESTRICTIVE -> firewallRestrictive(state, prompt);
            case CUSTOM -> firewallCustom(state, prompt);
            case OPEN -> firewallOpen(state, prompt);
        };
    }

    /// STANDARD opens bootstrap SSH and the management API to the admin network exactly as
    /// RESTRICTIVE does (`FirewallPresets.addAdminScoped` is called from both), so it must collect
    /// the CIDR. It previously did not, and STANDARD is the DEFAULT preset — see
    /// [ClusterInitError.AdminCidrRequired]. No internal CIDR is collected: `standardRules` never
    /// reads one.
    private static StepResult firewallStandard(ClusterConfigAnswers state, Prompt prompt) {
        return guardedPrompt(prompt,
                             adminCidrQuestion(),
                             state.adminCidr().or(""),
                             adminRaw -> validatedContinue(adminRaw,
                                                           InputValidators::validateCidr,
                                                           _ -> firewallStandard(state, prompt),
                                                           admin -> new StepResult.Continue(stateWithFirewall(state,
                                                                                                              FirewallPreset.STANDARD,
                                                                                                              Option.some(admin),
                                                                                                              Option.none(),
                                                                                                              List.of()))));
    }

    /// The detected address is shown as INFORMATION, never as an accept-on-Enter default. Baking in
    /// a detected address is the same silent-decision failure as a defaulted region: behind NAT, on
    /// a dynamic IP, or when the cluster is administered from elsewhere, it is simply wrong — and
    /// pressing Enter would make that the answer without anyone choosing it.
    private static String adminCidrQuestion() {
        var detected = IpDetector.suggestAdminCidr();

        return detected.isEmpty()
               ? "Admin CIDR (required — the network allowed to reach SSH and the management API)"
               : "Admin CIDR (required — the network allowed to reach SSH and the management API; this host appears to be " + detected
                + ")";
    }

    private static StepResult firewallRestrictive(ClusterConfigAnswers state, Prompt prompt) {
        return guardedPrompt(prompt,
                             adminCidrQuestion(),
                             state.adminCidr().or(""),
                             adminRaw -> validatedContinue(adminRaw,
                                                           InputValidators::validateCidr,
                                                           _ -> firewallRestrictive(state, prompt),
                                                           admin -> firewallInternalCidr(state, admin, prompt)));
    }

    private static StepResult firewallInternalCidr(ClusterConfigAnswers state, String admin, Prompt prompt) {
        var defaultInternal = state.internalCidr().or(FirewallPresets.DEFAULT_INTERNAL_CIDR);

        return guardedPrompt(prompt,
                             "Internal CIDR",
                             defaultInternal,
                             internalRaw -> validatedContinue(internalRaw,
                                                              InputValidators::validateCidr,
                                                              _ -> firewallInternalCidr(state, admin, prompt),
                                                              internal -> new StepResult.Continue(stateWithFirewall(state,
                                                                                                                    FirewallPreset.RESTRICTIVE,
                                                                                                                    Option.some(admin),
                                                                                                                    Option.some(internal),
                                                                                                                    List.of()))));
    }

    private static StepResult firewallCustom(ClusterConfigAnswers state, Prompt prompt) {
        var rules = collectCustomRules(prompt);

        return new StepResult.Continue(stateWithFirewall(state,
                                                         FirewallPreset.CUSTOM,
                                                         Option.none(),
                                                         Option.none(),
                                                         rules));
    }

    private static List<FirewallRule> collectCustomRules(Prompt prompt) {
        var rules = new ArrayList<FirewallRule>();

        do {
            rules.add(readSingleRule(prompt));
        } while (prompt.confirm("Add another rule?", false));

        return List.copyOf(rules);
    }

    private static FirewallRule readSingleRule(Prompt prompt) {
        var port = prompt.promptValidated("Rule port", "8080", InputValidators::validatePort);
        var protocolRaw = prompt.prompt("Rule protocol (tcp/udp)", "tcp").trim().toLowerCase(Locale.ROOT);
        var protocol = "udp".equals(protocolRaw)
                       ? "udp"
                       : "tcp";
        var cidr = prompt.promptValidated("Source CIDR", "0.0.0.0/0", InputValidators::validateCidr);
        var description = prompt.prompt("Description (optional)", "");
        var descOption = description.isEmpty()
                         ? Option.<String> none()
                         : Option.some(description);

        return FirewallRule.firewallRule(port, protocol, cidr, descOption);
    }

    private static StepResult firewallOpen(ClusterConfigAnswers state, Prompt prompt) {
        System.out.println("  ⚠  WARNING: OPEN preset emits no firewall rules at all. Network-level security is your responsibility.");
        var confirmed = prompt.confirm("Are you sure? OPEN means no firewall rules at all.", false);

        if (!confirmed) {
            return stepFirewall(state, prompt);
        }

        return new StepResult.Continue(stateWithFirewall(state,
                                                         FirewallPreset.OPEN,
                                                         Option.none(),
                                                         Option.none(),
                                                         List.of()));
    }

    private static ClusterConfigAnswers stateWithFirewall(ClusterConfigAnswers state,
                                                          FirewallPreset preset,
                                                          Option<String> adminCidr,
                                                          Option<String> internalCidr,
                                                          List<FirewallRule> customRules) {
        return new ClusterConfigAnswers(state.clusterName(),
                                        state.clusterVersion(),
                                        state.target(),
                                        state.cloud(),
                                        state.ssh(),
                                        state.topology(),
                                        state.database(),
                                        preset,
                                        adminCidr,
                                        internalCidr,
                                        customRules,
                                        state.tls(),
                                        state.secret());
    }

    private static StepResult stepSecurity(ClusterConfigAnswers state, Prompt prompt) {
        var tlsChoices = List.of("Auto-generate at bootstrap (recommended)", "Provide cert/key paths via env vars");
        var tlsChoice = prompt.choice("TLS configuration", tlsChoices, tlsChoices.getFirst());
        var tls = tlsChoice.equals(tlsChoices.getFirst())
                  ? autoGenTls()
                  : manualTls(prompt);

        return secretChoice(state, tls, prompt);
    }

    private static TlsAnswers autoGenTls() {
        return new TlsAnswers.AutoGenerate();
    }

    private static TlsAnswers manualTls(Prompt prompt) {
        var certEnv = prompt.promptValidated("TLS cert path env var",
                                             "TLS_CERT_PATH",
                                             InputValidators::validateEnvVarName);
        var keyEnv = prompt.promptValidated("TLS key path env var", "TLS_KEY_PATH", InputValidators::validateEnvVarName);

        return new TlsAnswers.Manual(certEnv, keyEnv);
    }

    private static StepResult secretChoice(ClusterConfigAnswers state, TlsAnswers tls, Prompt prompt) {
        var secretChoices = List.of("Auto-generate at bootstrap (recommended)", "Read from environment variable");
        var secretChoice = prompt.choice("Cluster secret source", secretChoices, secretChoices.getFirst());
        SecretAnswers secret;

        if (secretChoice.equals(secretChoices.getFirst())) {
            secret = new SecretAnswers.AutoGenerate();
        } else {
            var envVar = prompt.promptValidated("Cluster secret env var name",
                                                "AETHER_CLUSTER_SECRET",
                                                InputValidators::validateEnvVarName);

            secret = new SecretAnswers.FromEnv(envVar);
        }

        return new StepResult.Continue(stateWithSecurity(state, tls, secret));
    }

    private static ClusterConfigAnswers stateWithSecurity(ClusterConfigAnswers state,
                                                          TlsAnswers tls,
                                                          SecretAnswers secret) {
        return new ClusterConfigAnswers(state.clusterName(),
                                        state.clusterVersion(),
                                        state.target(),
                                        state.cloud(),
                                        state.ssh(),
                                        state.topology(),
                                        state.database(),
                                        state.firewallPreset(),
                                        state.adminCidr(),
                                        state.internalCidr(),
                                        state.customFirewallRules(),
                                        tls,
                                        secret);
    }

    private static StepResult stepReview(ClusterConfigAnswers state, Prompt prompt) {
        printSummary(state);
        var generate = prompt.confirm("Generate config?", true);
        // A docker or forge target passes no REQUIRED prompt, so nothing before this point can
        // notice exhausted input — and `confirm` answers its own default at EOF. Without this check
        // `aether cluster init < truncated-file` wrote a config assembled from defaults and exited
        // SUCCESS, contradicting InputExhausted's own contract.
        if (prompt.isInputExhausted()) {
            return new StepResult.Abort(ClusterInitError.InputExhausted.INSTANCE);
        }

        if (!generate) {
            return new StepResult.Abort(ClusterInitError.Aborted.INSTANCE);
        }

        return new StepResult.Continue(state);
    }

    private static void printSummary(ClusterConfigAnswers state) {
        System.out.println("");
        System.out.println("--- Review ---");
        System.out.println("  Cluster:    " + state.clusterName() + " v" + state.clusterVersion());
        System.out.println("  Target:     " + state.target().value());
        state.cloud().onPresent(ClusterConfigWizard::printCloudSummary);
        state.ssh().onPresent(ClusterConfigWizard::printSshSummary);
        System.out.println("  Topology:   " + state.topology().core()
                          + " core + " + state.topology().worker()
                          + " worker");
        state.database().onPresent(ClusterConfigWizard::printDatabaseSummary);
        if (state.target() == SourceType.CLOUD || state.target() == SourceType.SSH) {
            printSecuritySummary(state);
        }

        System.out.println("");
    }

    private static void printCloudSummary(CloudAnswers cloud) {
        System.out.println("  Provider:   " + cloud.provider().value());
        System.out.println("  Region:     " + cloud.region());
        if (!cloud.zone().isEmpty()) {
            System.out.println("  Zone:       " + cloud.zone());
        }

        System.out.println("  Instance:   " + cloud.instanceType());
        cloud.credentialEnvVars()
             .forEach((key, envVar) -> System.out.println("  Credential: " + key + " = ${env:" + envVar + "}"));
    }

    private static void printSshSummary(SshAnswers ssh) {
        System.out.println("  Hosts:      " + String.join(", ", ssh.hosts()));
        System.out.println("  SSH user:   " + ssh.user());
        System.out.println("  SSH key:    " + ssh.keyPath());
        System.out.println("  SSH port:   " + ssh.port());
    }

    private static void printDatabaseSummary(DatabaseAnswers db) {
        System.out.println("  Database:   " + db.user() + "@" + db.host() + ":" + db.port() + "/" + db.name());
        System.out.println("  Password:   " + summarizePassword(db.password()));
    }

    private static void printSecuritySummary(ClusterConfigAnswers state) {
        System.out.println("  Firewall:   " + state.firewallPreset());
        state.adminCidr().onPresent(c -> System.out.println("    admin:    " + c));
        state.internalCidr().onPresent(c -> System.out.println("    internal: " + c));
        if (state.firewallPreset() == FirewallPreset.CUSTOM) {
            System.out.println("    custom rules: " + state.customFirewallRules().size());
        }

        System.out.println("  TLS:        " + summarizeTls(state.tls()));
        System.out.println("  Secret:     " + summarizeSecret(state.secret()));
    }

    private static String summarizePassword(PasswordSource source) {
        return switch (source) {
            case PasswordSource.FromEnv fromEnv -> "${env:" + fromEnv.envVar() + "}";
            case PasswordSource.Plaintext _ -> "<plaintext, hidden>";
        };
    }

    private static String summarizeTls(TlsAnswers tls) {
        return switch (tls) {
            case TlsAnswers.AutoGenerate _ -> "auto-generate";
            case TlsAnswers.Manual manual -> "env: " + manual.certPathEnvVar() + " / " + manual.keyPathEnvVar();
            case TlsAnswers.Skipped _ -> "skipped";
        };
    }

    private static String summarizeSecret(SecretAnswers secret) {
        return switch (secret) {
            case SecretAnswers.AutoGenerate _ -> "auto-generate";
            case SecretAnswers.FromEnv fromEnv -> "${env:" + fromEnv.envVar() + "}";
            case SecretAnswers.Skipped _ -> "skipped";
        };
    }

    private static StepResult guardedPrompt(Prompt prompt,
                                            String question,
                                            String defaultValue,
                                            Function<String, StepResult> onValue) {
        var raw = prompt.prompt(question, defaultValue);

        if (BACK_KEYWORD.equalsIgnoreCase(raw)) {
            return new StepResult.Back();
        }

        if (ABORT_KEYWORD.equalsIgnoreCase(raw)) {
            return new StepResult.Abort(ClusterInitError.Aborted.INSTANCE);
        }
        // Every required prompt re-asks on an empty answer, and at EOF each re-ask reads "" again.
        // Stopping here is what keeps that from recursing without bound.
        if (prompt.isInputExhausted()) {
            return new StepResult.Abort(ClusterInitError.InputExhausted.INSTANCE);
        }

        return onValue.apply(raw);
    }

    private static <T> StepResult validatedContinue(String raw,
                                                    Function<String, Result<T>> validator,
                                                    Function<Cause, StepResult> onFailure,
                                                    Function<T, StepResult> onSuccess) {
        var result = validator.apply(raw);

        return result.fold(cause -> reportAndRetry(cause, onFailure), onSuccess::apply);
    }

    private static StepResult reportAndRetry(Cause cause, Function<Cause, StepResult> onFailure) {
        System.out.println("  ✗ " + cause.message());

        return onFailure.apply(cause);
    }

    // RET-06: `raw` is raw user input; the null coalesce is parse-boundary validation.
    @SuppressWarnings("JBCT-RET-06")
    private static Result<String> nonEmpty(String raw) {
        var trimmed = raw == null
                      ? ""
                      : raw.trim();

        if (trimmed.isEmpty()) {
            return new ClusterInitError.InvalidValue("value", "", "must not be empty").result();
        }

        return Result.success(trimmed);
    }

    sealed interface StepResult {
        record Continue(ClusterConfigAnswers answers) implements StepResult {}

        record Back() implements StepResult {}

        record Abort(Cause cause) implements StepResult {}
    }

    @FunctionalInterface
    interface StepDef {
        StepResult run(ClusterConfigAnswers state, Prompt prompt);
    }

    private record NamedStep(String name, Predicate<ClusterConfigAnswers> applies, StepDef def) {}
}
