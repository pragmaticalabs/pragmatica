// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import org.pragmatica.aether.cli.AetherCli;
import org.pragmatica.aether.cli.OutputOptions;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import picocli.CommandLine;
import picocli.CommandLine.Command;


@Command(name = "cluster", description = "Cluster lifecycle management", subcommands = {ClusterInitCommand.class, ClusterBootstrapCommand.class, ClusterScaffoldCommand.class, ClusterListCommand.class, ClusterUseCommand.class, ClusterRemoveCommand.class, ClusterStatusCommand.class, ClusterProvisioningCommand.class, ClusterMembershipCommand.class, ClusterOwnershipCommand.class, ClusterCommunitiesCommand.class, ClusterExportCommand.class, ClusterApplyCommand.class, ClusterDrainCommand.class, ClusterClearUnconfirmedCommand.class, ClusterDrainAttestCommand.class, ClusterDeleteMachineCommand.class, ClusterClearPlacementCommand.class, ClusterDestroyCommand.class, ClusterScaleCommand.class, ClusterNodeIdsCommand.class, ClusterUpgradeCommand.class, ClusterUpgradeStatusCommand.class, ClusterUpgradePauseCommand.class, ClusterUpgradeResumeCommand.class, ClusterUpgradeAbortCommand.class, ClusterMigrateCommand.class, ClusterTopologyCommand.class, ClusterJournalCommand.class, ClusterGovernorsCommand.class, ClusterGenerationCommand.class, ClusterAwaitQuiescedCommand.class, ClusterCreateKeyCommand.class, ClusterRotateKeyCommand.class, ClusterRotateGossipKeyCommand.class, ClusterRevokeKeyCommand.class, ClusterListKeysCommand.class})
@Contract
public class ClusterCommand implements Runnable {
    @CommandLine.ParentCommand
    private AetherCli parent;

    OutputOptions outputOptions() {
        return parent.outputOptions();
    }

    /// The one check of the commands that work on a registered cluster ([TargetConflict]).
    Result<Unit> requireOneTarget(Option<String> cluster) {
        return TargetConflict.requireOneTarget(parent.connectAddress(), AetherCli.endpointVariable(), cluster);
    }

    /// For the commands where a given `--config` must not be ignored: `rotate-key`, which files what it gets back under a
    /// registered cluster, and `destroy`, which cannot be undone. A `--config` address must be the one registered for
    /// `--cluster`, and alone it is refused.
    Result<Unit> requireConfigAgrees(Option<String> cluster) {
        return TargetConflict.requireConfigAgrees(parent.configAddress(), cluster);
    }

    @Contract
    @Override
    public void run() {
        CommandLine.usage(this, System.out);
    }
}
