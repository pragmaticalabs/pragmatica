# Test Port Allocation

## forge-tests take their ports from the shared allocator

A `forge-tests` class holds a `ForgePorts` block and passes its `cluster()`, `mgmt()` and `appHttp()` bases to the cluster:

```java
private final ForgePorts portBlock = ForgePorts.forgePorts();

var cluster = emberCluster(3, portBlock.cluster(), portBlock.mgmt(), portBlock.appHttp(), "prefix");
```

The block comes from `EmberPortAllocator` (range 20000-31999): claimed under a file lock and probed, so two runs on one
host get different blocks. It belongs to the test instance, so a cluster restarted on the same ports keeps it, and
`ForgePortsRelease` returns it when the instance is destroyed. A new `forge-tests` class needs no row here.

The flake scan (`testing`, `FlakeScanTest`) refuses a new port constant (`int basePort = 5000`) and a literal base
handed to `emberCluster`. It reads names and call shapes: a constant whose name has no `port` in it, passed on
through a variable, is not seen.

### Port numbers that `forge-tests` still writes

None of these is bound.

- `ClusterSnapshotTest` (`MGMT_PORT` = 6100 and 6000-range values): data of a snapshot, no socket.
- `EquivalenceRound.FIRST_BASE` = 33000, asserted by `EquivalenceInstrumentTest` as 33000 and 33400: the arm bases are
  values the instrument records; each arm binds the block it takes from the allocator.
- `EquivalencePorts` and `EquivalencePortsTest` (5000-5602): inputs of an injected port predicate; the class has no
  other user.
- `LifecycleAwaitTest` (27700-27741, 3003): node records and a failure message the test renders; no node is started.

## Fixed ranges in other modules

These are still fixed or scanned outside the allocator, and must not overlap. `tools/check-test-ports.py` checks them at
the pull request's merge ref: cluster/QUIC and SWIM (cluster + 100) are UDP; management and app-http are TCP. Keep the
Notes column parseable: it must state `N nodes`, and may state `app-http N` or `app-http base+N`, and `SWIM UDP a-b`.

| Test Class                    | Base Port | Base Mgmt Port | Max Offset | Notes |
|-------------------------------|-----------|----------------|------------|-------|
| Ember shared probed pool (aether/ember: EmberAmnesiacRestartTest, EmberColdStartSingleDialerTest, EmberHeldPartitionPublishTest, EmberIncarnationWiringTest, EmberPartitionedCoreSelfFenceTest, EmberKvBackupRestoreTest, EmberGenesisRecoveryTest, EmberWorkerDeadSeedTest, EmberClusterForeignAdmissionTest, EmberClusterPartialStartFailureTest, EmberClusterSwimStartFailureTest, EmberClusterHeldBackSwimStartFailureTest, EmberPacedBurstTest, EmberFollowerLinkLossKeepsLeaderTest, EmberRabiaPartialPartitionTest (5 nodes), EmberTestPortsTest, EmberClusterDefaultEngineTest, EmberSameIdentityRelaunchTest (moved here from its own 23000-23300 scan, step 100, whose blocks overlapped through SWIM's +100 offset), and the #2201 tripwires EmberConsumerPathTripwireTest, EmberSealedTierRetentionTripwireTest, EmberMemoryBudgetTripwireTest, EmberReplicationBatchingTest, EmberReplicationBatchingWalMeasurementTest, EmberForwardedPublishLoopTripwireTest, EmberForwardLaneTripwireTest, EmberCursorCheckpointLoadTripwireTest, EmberOwnerRestartAckedTailTripwireTest, EmberWalFailStopNodeTripwireTest (3 nodes) and EmberColdRestartAckedLossTripwireTest (5 nodes, 10 slots)) | 1030-1830 scan | base+40 | 0 | 10 nodes (largest block is 10 slots, EmberPartitionedCoreSelfFenceTest, so the pool reaches 1939; mgmt base+40, app-http base+80, dead seed base+30; `EmberTestPorts.POOL_*`, step 50: the probe binds every port of a candidate, so a candidate overlapping a live cluster is skipped (two clusters at once is safe); the module runs these tests one after another; replaces ranges between 33700 and 52900, all inside the Linux ephemeral range 32768-60999) |
| M1MeasureTest (aether/ember, @Tag("Benchmark"), manual only) | 36000 | 37000 | 750 | 5 nodes initially, up to 256 more at port stride 3 (app-http 38000, SWIM UDP 36100-36899); never run by CI; above the Linux ephemeral floor |
| M1StreamLoadTest (aether/ember, @Tag("Benchmark"), manual only) | 44000 | 45000 | 60 | 5 nodes initially, up to 16 more at port stride 3 (app-http 46000, SWIM UDP 44100-44164); never run by CI; #2741: moved off 63000, inside the ClusterTestPorts window (61000+); below that window and above the Linux ephemeral floor like M1MeasureTest, which is also a manual benchmark |
| ForgePortPreflightTest (forge-core) | 2910 | 2910 | 85 | 5 nodes (UDP only: a random base 2910-2995 whose 5 ports are probed and released; the band 2910-2999 is this test's alone; SWIM UDP 2910-2910 is a placeholder, the test binds nothing at +100; below the Linux ephemeral floor 32768) |
