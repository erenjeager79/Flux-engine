#!/bin/bash
# tailb.sh repo out : simulator of the end, with acquire() that never waits
rm -rf /tmp/j/ts; mkdir -p /tmp/j/ts; cp -r $1/Flux /tmp/j/ts/
python3 - <<'P'
p='/tmp/j/ts/Flux/app/src/main/java/com/flux/engine/FluxCore.kt'; s=open(p).read()
a=s.index("    fun acquire(worker: Int"); b=s.index("\n    }\n",a)
s=s[:a]+s[a:b].replace("gate.wait(","noWait(")+s[b:]
s=s[:a]+'''    class NoWork : RuntimeException()
    private fun noWait(ms: Long = 0L): Nothing = throw NoWork()
    fun tryAcquire(worker: Int): FluxLease? = try { acquire(worker, true) } catch (_: NoWork) { null }
'''+s[a:]
s=s.replace("    /**\n     * Gives [worker] a range.","    /*\n     * Gives [worker] a range.")
open(p,'w').write(s)
P
NOTEST=1 /tmp/j/b.sh /tmp/j/ts $2
. /tmp/j/env.sh; O=/tmp/j/out/$2; mkdir -p $O/s
kc -cp $O/m:$LIB:/tmp/j/lib/android.jar -Xfriend-paths=$O/m -d $O/s /tmp/j/Tail.kt | grep error | head
