# Simulator

Drives the real `FluxScheduler` with a simulated clock and network. Not part of the app or its tests.

- `Sim.kt.txt`: 23 scenarios (A–W) and the network model. X, Y, Z and 1–6 were added for 0.8.1 and imitate mobile data; X and 4 follow the speeds of one real phone download.
- `New.kt.txt` connects it to the current scheduler, `Old.kt.txt` to the one of commit `06b282f`.
- `sim.sh`: the command. Arguments: file size in GB, runs, scenario letters or `all`, `fixed` to add fixed counts.

Remove `.txt`, then compile with the app's `com.flux.engine` sources and OkHttp 4.12.

For 0.9.1:

- `Weak091.kt.txt`: weak-signal cases L0–L10. `Weak091-New.kt.txt` connects them to the current code, `Weak091-V090.kt.txt` to commit `23ae16d` (only there, it reads private fields).
- `Two091.kt.txt`: Wi-Fi and mobile data together, L11–L13b.
- `Big091Server.kt.txt`, `Big091Run.kt.txt`: the real engine with a 6 GB file from a local server. `Run` needs a function `mk(client, addressChoice)` that builds the `FluxEngine`.
- `Audit090.kt.txt`, `Audit090More.kt.txt`: the audit of 0.9.0, for its commit only.

For 0.9.2, `tcp/`: the real engine and the TCP of Linux over a weak line between two network namespaces. Needs root.

- `link2.c`: the line, with queue, delay, loss, a speed that follows a trace, and a limit or loss for each of four addresses. `srv.c`: the server.
- `Cli.kt.txt`: runs the engine. `one2.sh`: one run, `matrix2.sh`: a list of runs. The paths in them are those of the laboratory.
- `jump.trace`: 2 MB/s, and 30 MB/s after 50 s.
