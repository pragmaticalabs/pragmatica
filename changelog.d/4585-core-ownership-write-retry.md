### Fixed (2026-12-25 — #4585: a failed core ownership write was never retried on a quiet cluster)
- **A leader whose core-partition ownership write failed waited for the next membership or KV event to write it again.** A quiet cluster, a single node above all, delivers none, so the node stayed not ready.
- The leader now retries the write on a timer, 500 ms doubling to 30 s, with at most one retry pending. There is no attempt limit and every failure cause is retried, known or not. The retries end when the leadership ends, when the node stops, or when the committed record, read again before each write, needs nothing. [verified: `BootstrapRetryTimerTest`]
- Leadership loss and node stop cancel the pending retry, and a retry that has not yet passed its term check writes nothing after either. [verified: `BootstrapRetryTimerTest`]
- A write of an earlier leadership that answers success late no longer counts as the current leadership's write. [verified: `BootstrapRetryTimerTest`]
- A lasting failure logs a WARN at once and then at most one a minute, with the cause and the number of failed attempts; the success that ends it logs one INFO. [verified: `BootstrapRetryTimerTest`]
- The limit of three now applies only to provisional records that were written successfully before the cluster incarnation commits. [verified: `BootstrapModuleTest`]
