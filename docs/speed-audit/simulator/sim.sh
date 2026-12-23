#!/bin/bash
# sim.sh labdir maindir args
cd /tmp/jt; A=$1; B=$2; shift 2
x_jdk4py/jdk4py/java-runtime/bin/java -Xmx500m -cp $A:$B:lib/kotlin-stdlib-1.9.23.jar:lib/okhttp-4.12.0.jar:lib/okio-jvm-3.6.0.jar:lib/coroutines.jar com.flux.engine.SimKt "$@"
