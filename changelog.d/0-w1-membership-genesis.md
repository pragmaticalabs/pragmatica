### Added
- Membership genesis (W1 L7-0, C-W1-GENESIS #4268): the committed leader of a fresh core cluster commits one `ACTIVE` voter
  `NodeRecordKey` (record epoch 1, role core, the member's live boot token, every optional field none) for each member of the
  Rabia epoch-0 voter roster, in one all-or-nothing transaction. The roster is read from the consensus layer's installed
  configuration, never computed by membership. The attempt waits until the leader holds `LeaderValue`, no `NodeRecordKey` is
  committed, the installed configuration is epoch 0 and a live boot token is known for every member; it is retried on every
  activation, seams refresh, newly known boot token and 30 s tick. A second or concurrent attempt commits nothing: every record
  write expects no row and the KV applier refuses it once one exists. With the records committed the leader is ready
  (`leaderReady()`), so the membership step's commits can go live as their lanes arm them.
