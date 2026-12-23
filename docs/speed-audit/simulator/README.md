# Simulator

Drives the real `FluxScheduler` with a simulated clock and network. Not part of the app or its tests.

- `Sim.kt.txt`: 23 scenarios (A–W) and the network model. X, Y, Z and 1–6 were added for 0.8.1 and imitate mobile data; X and 4 follow the speeds of one real phone download.
- `New.kt.txt` connects it to the current scheduler, `Old.kt.txt` to the one of commit `06b282f`.
- `sim.sh`: the command. Arguments: file size in GB, runs, scenario letters or `all`, `fixed` to add fixed counts.

Remove `.txt`, then compile with the app's `com.flux.engine` sources and OkHttp 4.12.
