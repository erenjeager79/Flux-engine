#!/bin/bash
# one.sh <id> <client> <trace> <delay> <qKB> <loss> <seed> <secs> [caps]
cd /tmp/net; I=$1; C=$2; T=$3; DL=$4; Q=$5; L=$6; S=$7; SEC=$8; shift 8
NS=s$I; NC=c$I; for n in $NS $NC; do ip netns del $n 2>/dev/null; ip netns add $n; done
O=${RES:-res2}/$C.$T.$DL.$Q.$L.$S${1:+.cap$(echo $@|tr ' ' _)}${ALOSS:+.al$ALOSS}; mkdir -p ${RES:-res2}
./link2 $NS $NC tr/$T $DL $Q $L $S $SEC "$@" > $O.link 2>/dev/null & LK=$!; sleep 0.6
ip netns exec $NS ./srv $((DL*2)) & SV=$!; sleep 0.3
. /tmp/jt/env.sh; J2=/tmp/jt; D=$J2/out/okio:$J2/out/okhttp:$J2/out/astub:$J2/package/lib/kotlinx-coroutines-core-jvm.jar:$J2/android.jar
case $C in
 aria*) K=${C#aria}; X=$((S%4+1)); URL=""; [ $K = 1 ] && URL=http://10.9.0.$X:8099/f || URL=http://10.9.0.$X:8099/f
  timeout -s KILL $((SEC+4)) ip netns exec $NC ./aria2c/bin/aria2c -x$K -s$K -k1M --stop=$SEC --file-allocation=none --summary-interval=1 --console-log-level=warn --allow-overwrite=true -d /tmp/net/dl -o a$I "$URL" > $O.cli 2>&1; rm -f dl/a$I dl/a$I.aria2;;
 *) P=${C%%-*}; R=${C#*-}; W=${R%%-*}; ST=${R#*-}; ip netns exec $NC $J -Xmx300m -XX:TieredStopAtLevel=1 -cp $STD:$J2/out/net-$P:$J2/out/$P-m:$D com.flux.engine.CliKt $SEC $W /tmp/net/dl/f$I $ST 4 > $O.cli 2>&1;;
esac
kill $SV; pkill -KILL -P $SV 2>/dev/null; kill $LK 2>/dev/null; wait $LK 2>/dev/null; ip netns pids $NS | xargs -r kill -9; ip netns del $NS; ip netns del $NC
