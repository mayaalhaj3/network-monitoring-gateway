# Requirement mapping

| Requirement | Implementation | Verification |
|---|---|---|
| FR-01 Registration | Engine.onFrame, Protocol validation, active registry | valid/invalid registration, duplicate ID, re-registration |
| FR-02 Heartbeats | Engine.tick, monotonic timestamp, known device view | OFFLINE then heartbeat recovery; simulator pause/resume |
| FR-03 Metrics | Protocol.metrics, Engine device view | valid metrics; range/type/missing-field errors; last valid preserved |
| FR-04 Alerts | simulator threshold transitions and reconnection; Engine alert view | threshold profile, valid alert retained, reconnect scenario |
| FR-05 Commands | Engine.command/complete, per-connection pending records | targeted request, wrong-connection/duplicate ACK, timeout, cancellation, simulated restart |
| FR-06 Lifecycle | shared Context + Peer close, transport cleanup, historical device state | explicit close, EOF, TCP reset, bad frames, idle registration, reconnect |
| FR-07 Many devices | configurable FleetSimulator, all three transports | concurrent fleet and configurable benchmark counts |
| FR-08 Statistics | Stats and Engine.snapshot | clean EOF vs protocol errors, connection identity, active cleanup and message counters |
| Shared framing | common Frames; incremental NIO Decoder | UTF-8 byte-by-byte, 30 KB fragmented request, coalesced messages |
| Partial writes | NioGateway output queue, retained ByteBuffer position | NIO integration forces 3-byte write calls; delayed-reader response pipeline |
| Functional equivalence | one Engine and protocol used by all transports | same integration scenario runs once per model |
| Comparison | TestRunner benchmark, isolated child JVMs | CSV and raw logs generated from actual execution |

No tests are marked passed in this bundle before execution.
The automated suite does not prove correctness for every possible network schedule.
For the final submission retain runtime output and compare the actual results, including failures.

