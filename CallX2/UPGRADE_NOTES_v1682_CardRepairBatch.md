# v1682 — CardRepair batching
- Repaired cards are written in one Room transaction (partial flush after 1.5 s if a reply is slow).
- Each card is requested once per app process; a cancelled read can retry.
- No Firebase rules change (v830 still applies). Not build- or device-tested.
