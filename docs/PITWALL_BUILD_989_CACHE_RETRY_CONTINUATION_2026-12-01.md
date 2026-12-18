# Build 989 continuation: bounded cache and retry ownership

Source parent b45ef10fcb1f900d83d0a5ded4141ac84ff0bef6. Build 989 Android build, M66, M75 and API36 passed; API31 phone/TV still running at authoring. No concurrent workflow dispatch.

B972-04/06: fix budget accounting so an evicted oversized checkpoint does not force deletion of smaller older checkpoints. Keep existing file and byte budgets, atomic format, deterministic ordering. Report failed eviction instead of treating it as reclaimed space. Added real file-backed regression.

B972-13: retain bounded per-origin retry deadlines with Media3 load task IDs; release future reservations when a load concludes, preserve already-due spacing and other previously assigned deadlines; network change still resets slots. Added two deterministic cancellation/replacement tests. This does not enforce actual one-in-flight network probes or fairness of socket dispatch.

Both changes need exact-source Android/JVM CI. No measured FPS/PSS improvement claimed, no renderer/default/DRM/cast change. All other open B972/R4 requirements remain as recorded in Build 989 handover; not a scope completion declaration.

Blobasaur (https://github.com/iamd3vil/blobasaur) and Zerodha article (https://zerodha.tech/blog/high-performance-distributed-blob-storage/) reviewed. Use bounded ordered IO and reader separation principles, not an AGPL Redis server, sharding or added compression on rendering path. Existing cache remains binary and bounded. Server benchmarks are not transferable to API31 2GB TV. No dependency added.
