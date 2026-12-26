### Added (2026-12-26 — #4778: an operator can delete the machine of a node that is no longer a member)
- **`aether cluster delete-machine <node> --confirm-data-loss`** (`POST /api/v1/nodes/machine/delete/{id}`, OPERATOR, served by the leader) records the
  delete in the node's capacity reservation, asks the provider, and closes the reservation once the provider shows the machine gone.
- The leader refuses it for a member, a node that shows life, a node with an open drain and a node an operator started. The check runs again right before
  the provider is asked. For a node an operator started, the refusal says to remove the machine where it was started, and that its place becomes free when
  the node has left.
- The command can be repeated, also after a leader change. Each answered delete raises `node-machine-delete` with the operator's name.
