### Changed (2026-12-23 — #4378: rollout documentation states what each rollout path does)
- Guides, references and `aether deploy` help state that rollouts do not split traffic by percentage yet, and what HTTP, internal calls, scheduled tasks, topics and streams do during a rollout.
- Removed or corrected claims about automatic rollback, health thresholds, cleanup policy and `promote --traffic`; deploy request and response fields in the management API reference now match the server.
