#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
SDK=${ANDROID_BUILD_TOOLS:?Set ANDROID_BUILD_TOOLS to your installed Android build-tools directory}
JAR=${ANDROID_JAR:?Set ANDROID_JAR to your installed Android platform android.jar}
: "${JAVA_HOME:?Set JAVA_HOME to your JDK installation}"
export PATH="$JAVA_HOME/bin:$PATH"
test -x "$SDK/aapt2" && test -f "$JAR" || { echo "Android SDK missing"; exit 1; }
out=build/protected
rm -rf -- "$out/classes" "$out/dex"
mkdir -p "$out/classes" "$out/dex"
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
deps=${DEPS_DIR:-"$tmp/deps"}
bash privacy-candidate/fetch-deps.sh "$deps"
mapfile -t protected_sources < <(find privacy-candidate -maxdepth 1 -name '*.java' ! -name '*Test.java' | sort)
mapfile -t dependency_jars < <(python3 -c 'import json,sys; print(*[sys.argv[1]+"/"+d["name"] for d in json.load(open("privacy-candidate/dependencies.json"))],sep="\n")' "$deps")
mapfile -t notice_jars < <(python3 -c 'import json,sys; print(*[sys.argv[1]+"/"+d["name"] for d in json.load(open("privacy-candidate/dependencies.json")) if d["embeddedNotice"]],sep="\n")' "$deps")
dep_cp=$(IFS=:;echo "${dependency_jars[*]}")
: "${KOTLIN_HOME:?Set KOTLIN_HOME to the Kotlin compiler installation}"
echo "f31cc53f105a7e48c093683bbd5437561d1233920513774b470805641bedbc09  $KOTLIN_HOME/lib/kotlin-stdlib.jar" | sha256sum --check --status
export JAVA_OPTS="${JAVA_OPTS:--Xmx512m -XX:ActiveProcessorCount=2}"
"$SDK/aapt2" compile --dir res -o "$out/res.zip"
"$SDK/aapt2" link --auto-add-overlay -I "$JAR" -R "$out/res.zip" --manifest AndroidManifest.xml -o "$out/base.apk"
"$KOTLIN_HOME/bin/kotlinc" report-core/*.kt src/local/couriertimes/cislogs/*.kt src/local/couriertimes/cislogs/*.java "${protected_sources[@]}" -classpath "$JAR:$dep_cp" -jvm-target 1.8 -d "$out/classes"
javac -source 8 -target 8 -classpath "$JAR:$out/classes:$KOTLIN_HOME/lib/kotlin-stdlib.jar:$dep_cp" -d "$out/classes" src/local/couriertimes/cislogs/*.java "${protected_sources[@]}"
jar --create --file "$out/classes.jar" --date=1980-01-01T00:00:02Z -C "$out/classes" .
mapfile -t runtime_jars < <(python3 -c 'import json,sys; print(*[sys.argv[1]+"/"+d["name"] for d in json.load(open("privacy-candidate/dependencies.json")) if d.get("runtime",True)],sep="\n")' "$deps")
mapfile -t compile_only_jars < <(python3 -c 'import json,sys; print(*[sys.argv[1]+"/"+d["name"] for d in json.load(open("privacy-candidate/dependencies.json")) if not d.get("runtime",True)],sep="\n")' "$deps")
d8_classpath=()
for dep in "${compile_only_jars[@]}"; do if [[ -n "$dep" ]]; then d8_classpath+=(--classpath "$dep"); fi; done
"$SDK/d8" --lib "$JAR" "${d8_classpath[@]}" --min-api 26 --output "$out/dex" "$out/classes.jar" "$KOTLIN_HOME/lib/kotlin-stdlib.jar" "${runtime_jars[@]}"
python3 scripts/package-apk.py "$out/base.apk" "$out/dex" "$out/unaligned.apk" third-party-notices "${notice_jars[@]}"
"$SDK/zipalign" -f 4 "$out/unaligned.apk" "$out/CIS-Logs-protected-candidate-unsigned.apk"
"$SDK/aapt2" dump badging "$out/CIS-Logs-protected-candidate-unsigned.apk" > "$out/badging.txt"
head -15 "$out/badging.txt"
