# Distributed Storage (DHT)

**Status:** Current

This document describes the distributed hash table used for artifact storage and caching.

## DHT Architecture

```mermaid
graph TB
    subgraph DHT["DHTNode (Every Node)"]
        Ring["Consistent Hash Ring<br/>1024 partitions<br/>150 vnodes per node"]
        AS["ArtifactStore<br/>Maven-compatible"]
        DC["DHTCacheBackend<br/>Distributed cache"]
        AE["DHTAntiEntropy<br/>Digest exchange"]
        RB["DHTRebalancer<br/>Re-replicate on departure"]
    end

    subgraph Operations
        Put["Put(key, chunks)"]
        Get["Get(key)"]
        Repair["Anti-entropy repair"]
        Rebal["Rebalance on topology change"]
    end

    Put --> Ring
    Get --> Ring
    Repair --> AE
    Rebal --> RB

    Ring --> AS
    Ring --> DC
```

## Consistent Hashing

| Parameter | Value |
|-----------|-------|
| Partitions | 1024 |
| Virtual nodes per physical node | 150 |
| Hash function | MurmurHash3 |
| Replication modes | Full, Quorum, Single |

### Replication Modes

| Mode | Write quorum | Read quorum | Use case |
|------|-------------|------------|----------|
| **Full** | Majority of the cluster (N/2+1) | Majority of the cluster (N/2+1) | Development (Forge) |
| **Quorum** | W=2, R=2 (for RF=3) | W=2, R=2 | Production (default) |
| **Single** | 1 node | 1 node | Non-critical data |

Production default: 3 replicas with quorum consistency (W=2, R=2).

> **Not all DHT-hosted data uses the quorum default.** The quorum modes above apply to the artifact repository and cache. `DHTConfig.FULL` (the Ember in-process harness) makes every node a replica: a write is confirmed by a majority and a read collects a majority (R = W = N/2+1, N = ring size at the operation); the read sees an acknowledged write across one membership change between the write and the read; two or more without repair (a jump such as 2 to 5 nodes) are not covered. It is not linearizable. Slice-node, HTTP-route and endpoint state are not DHT data — they are served by the consensus KV; see [Consistency and Durability](#consistency-and-durability).

## Artifact Storage

### Storage Model

Artifacts (slice JARs) are stored as chunked blobs:

```mermaid
graph LR
    subgraph Artifact["order-service-1.0.0.jar (5MB)"]
        C1["Chunk 1<br/>64KB"]
        C2["Chunk 2<br/>64KB"]
        C3["..."]
        CN["Chunk N<br/>64KB"]
    end

    subgraph Metadata["Artifact Metadata"]
        M["coordinates, size,<br/>chunk count, MD5, SHA-1"]
    end

    Artifact --> DHT["DHT Ring"]
    Metadata --> DHT
```

| Parameter | Value |
|-----------|-------|
| Chunk size | 64KB |
| Integrity check | MD5 + SHA-1 |
| Resolution order | Local Maven repo (dev) → DHT (production) |

### Upload Flow

```mermaid
sequenceDiagram
    participant CLI as aether CLI
    participant API as Management API
    participant DHT as DHTNode
    participant Peers as Peer DHT Nodes

    CLI->>API: Upload artifact JAR
    API->>API: Chunk into 64KB pieces
    API->>API: Compute MD5 + SHA-1

    loop For each chunk
        API->>DHT: Put(chunkKey, data)
        DHT->>DHT: Hash → partition → replicas
        par Replicate
            DHT->>Peers: Replicate to W-1 nodes
        end
    end

    API->>DHT: Put(metadataKey, metadata)
    API-->>CLI: Upload complete
```

### Download Flow

```mermaid
sequenceDiagram
    participant NDM as NodeFsm
    participant DHT as DHTNode
    participant Peers as Peer DHT Nodes

    NDM->>DHT: Get(metadataKey)
    DHT-->>NDM: Metadata (chunk count, checksums)

    loop For each chunk
        NDM->>DHT: Get(chunkKey)
        alt Local replica available
            DHT-->>NDM: Chunk data (local)
        else Remote read
            DHT->>Peers: Read from replica
            Peers-->>DHT: Chunk data
            DHT-->>NDM: Chunk data
        end
    end

    NDM->>NDM: Reassemble + verify checksums
    NDM->>NDM: Load into SliceClassLoader
```

## Anti-Entropy

`DHTAntiEntropy` ensures data consistency across replicas through periodic digest exchange:

```mermaid
sequenceDiagram
    participant A as Node A
    participant B as Node B

    Note over A,B: Periodic anti-entropy round

    A->>B: Send digest<br/>(partition → hash of contents)
    B->>B: Compare with local digest

    alt Digests match
        Note over B: No action needed
    else Digests differ
        B->>A: Request missing/different keys
        A-->>B: Send data for repair
        B->>B: Apply repairs
    end
```

- Digest: compact hash of partition contents
- Exchange: periodic (configurable interval)
- Repair: only missing or differing entries transferred
- Direction: bidirectional (both sides can repair)

## Rebalancer

`DHTRebalancer` handles data movement when topology changes:

### Node Departure

```mermaid
graph LR
    subgraph Before["3 replicas: A, B, C"]
        RA["Replica A"]
        RB["Replica B"]
        RC["Replica C ✗<br/>(departed)"]
    end

    Before -->|"Rebalance"| After

    subgraph After["3 replicas: A, B, D"]
        RA2["Replica A"]
        RB2["Replica B"]
        RD["Replica D<br/>(new replica)"]
    end
```

When a node departs, DHTRebalancer identifies under-replicated partitions and re-replicates data to new responsible nodes.

### Node Join

New nodes receive their partition assignments from the hash ring and pull data from existing replicas during the initial sync period.

## DHT Cache Backend

`DHTCacheBackend` provides a distributed cache for infrastructure slices:

| Operation | Description |
|-----------|-------------|
| `get(key)` | Read from DHT with configured consistency |
| `put(key, value, ttl)` | Write with time-to-live |
| `remove(key)` | Delete from DHT |

Used by CacheService infrastructure slice for cluster-wide caching.

## Consistency and Durability

The DHT hosts two classes of data with **different** guarantees. The distinction matters for operators, because one class is a deliberate downgrade from the consensus plane and is easy to mistake for a strongly-consistent store.

| Data class | Config | Consistency | Durability | Under partition |
|------------|--------|-------------|------------|-----------------|
| Artifact repository, cache | Quorum (default RF=3, W=R=2) | Quorum LWW by HLC — eventual, concurrent writes LWW-dropped; anti-entropy repairs replicas | In-memory, replicated; artifacts also resolvable from Maven | Majority |
| ~~**System maps** — slice-node, HTTP-route, endpoint~~ **REMOVED (#943, 2026-09-08)** | — | This class no longer exists. The `AetherMaps` plane it described had no production reader **and no production writer**, so it was permanently empty; it has been deleted. Slice-node state, HTTP routes and RPC endpoints are served by the **consensus KV** (`DeploymentMap` / `HttpRouteRegistry` / `EndpointRegistry`) and keep that plane's guarantees | — | — |

> ⚠️ **The paragraph that stood here described a downgrade that never took effect (#943, 2026-09-08).**
> It read: "The system-maps guarantee is a deliberate downgrade, not only a performance win" — slice-node,
> HTTP-route and endpoint state "was migrated *off* consensus (where it was CP and quorum-durable) *onto*
> the eventual DHT `ReplicatedMap`" for an O(3)-vs-O(N) trade (feature-catalog rows 94/95/152/281).
>
> **The read path never moved and the maps were never written**, so that state stayed on the consensus
> plane and kept its CP, quorum-durable guarantee the whole time. Operators who read this section and
> planned around stale routing reads or restart-lossy route state were planning around a downgrade that
> did not exist. The DHT plane's remaining, real use is the **artifact repository / cache** row above,
> plus the ownership fence described below.
>
> Note also that the deleted row cited `AetherNode.java:1069` for a wiring site that had already moved to
> `:1403` before this removal — a bare line number in prose goes stale silently. First recorded as #681
> (2026-08-29); see [`../reference/guarantees.md`](../reference/guarantees.md) §1.

The same DHT storage engine also **enforces** the cluster's ownership fence: `HighWaterOwnerEpochGate` rejects a deposed writer's entity-keyed put by reading a node-local high-water whose **authority is the consensus KV** — an enforcement point inside the engine, not a DHT keyspace (neither FULL nor quorum). See [`../reference/guarantees.md`](../reference/guarantees.md) §2 (`dht.epoch-gate`).

The precise per-operation rows (`dht.write` / `dht.read`, FULL replication vs. artifact repo) are in [`../reference/guarantees.md`](../reference/guarantees.md) §2 and §7; the architecture-level summary and the partition contract are in [`14-consistency-and-partitions.md`](14-consistency-and-partitions.md); the scope statement is in [`../reference/known-limitations.md`](../reference/known-limitations.md). This section does not restate those — it points to them. *Tracking: [#384](https://github.com/pragmaticalabs/pragmatica/issues/384); the `FULL` docstring honesty fix was [#380](https://github.com/pragmaticalabs/pragmatica/issues/380).*

## Related Documents

- [02-deployment.md](02-deployment.md) - Artifact resolution during slice loading
- [01-consensus.md](01-consensus.md) - KV-Store (separate from DHT)
- [04-networking.md](04-networking.md) - DHT messages via MessageRouter
- [14-consistency-and-partitions.md](14-consistency-and-partitions.md) - Per-operation consistency & partition contract (DHT rows summarized)
- [../reference/known-limitations.md](../reference/known-limitations.md) - Scope: the DHT downgrade as a stated boundary
