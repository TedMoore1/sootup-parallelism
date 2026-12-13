#!/bin/bash
# Downloads the benchmark input jars from Maven Central into ./bench-jars.
# Run from the SootUp folder, on a machine with internet (your laptop, or Lemhi's LOGIN node).
#   bash fetch_jars.sh
# Edit ARTIFACTS to add or remove projects. A version that doesn't exist is reported and skipped.

ARTIFACTS="
com.google.code.gson:gson:2.10.1
joda-time:joda-time:2.12.7
org.apache.commons:commons-lang3:3.14.0
org.apache.commons:commons-collections4:4.4
com.fasterxml.jackson.core:jackson-databind:2.17.0
org.apache.commons:commons-math3:3.6.1
com.h2database:h2:2.2.224
com.google.guava:guava:33.7.1-jre
org.apache.groovy:groovy:4.0.21
"

mkdir -p bench-jars
for a in $ARTIFACTS; do
  echo "== $a"
  mvn -q -N dependency:copy -Dartifact="$a" -DoutputDirectory=bench-jars || echo "   could not fetch $a (skipped)"
done

# SootUp's own core jar, as built on this machine
cp sootup.core/target/sootup.core-*-SNAPSHOT.jar bench-jars/ 2>/dev/null
rm -f bench-jars/*-sources.jar bench-jars/*-javadoc.jar bench-jars/*-tests.jar

echo; echo "Jars ready:"; ls -la bench-jars
