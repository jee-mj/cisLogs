#!/usr/bin/env python3
"""Deterministic unsigned APK ZIP assembly; zipalign/sign afterwards."""
import json
import pathlib
import sys
import zipfile

base, dex, output, notices = map(pathlib.Path, sys.argv[1:5])
fixed = (1980, 1, 1, 0, 0, 0)
names = set()
with zipfile.ZipFile(base) as original, zipfile.ZipFile(output, "w") as apk:
    def put(name, data, compression):
        if name in names:
            raise ValueError("Duplicate archive entry: " + name)
        names.add(name)
        info = zipfile.ZipInfo(name, fixed)
        info.compress_type = compression
        info.create_system = 0
        apk.writestr(info, data)
    for item in sorted(original.infolist(), key=lambda i: i.filename):
        put(item.filename, original.read(item), item.compress_type)
    dex_files = sorted(dex.glob("classes*.dex"))
    if not dex_files:
        raise ValueError("Missing generated DEX")
    for item in dex_files:
        put(item.name, item.read_bytes(), zipfile.ZIP_STORED)
    for item in sorted(notices.rglob("*")):
        if item.is_file():
            put("assets/third-party-notices/" + item.relative_to(notices).as_posix(),
                item.read_bytes(), zipfile.ZIP_DEFLATED)
    # Additional Apache commons JARs ship their exact LICENSE and NOTICE.
    for dep in sorted(map(pathlib.Path, sys.argv[5:])):
        with zipfile.ZipFile(dep) as jar:
            for member in ("META-INF/LICENSE.txt", "META-INF/NOTICE.txt"):
                put("assets/third-party-notices/" + dep.stem + "/" + pathlib.Path(member).name,
                    jar.read(member), zipfile.ZIP_DEFLATED)

    lock = pathlib.Path(__file__).resolve().parent.parent / "privacy-candidate/dependencies.json"
    components = []
    for d in json.loads(lock.read_text()):
        if not d.get("runtime", True):
            continue
        purl = "pkg:maven/"+d["group"]+"/"+d["artifact"]+"@"+d["version"]
        components.append({"type":"library", "group":d["group"], "name":d["artifact"], "version":d["version"],
                           "bom-ref":purl, "purl":purl, "scope":"required",
                           "hashes":[{"alg":"SHA-256","content":d["sha256"]}],
                           "licenses":[{"expression":d["license"]}],
                           "externalReferences":[{"type":"distribution","url":d["url"]}]})
    components.append({"type":"library","group":"org.jetbrains.kotlin","name":"kotlin-stdlib","version":"2.0.21",
                       "bom-ref":"pkg:maven/org.jetbrains.kotlin/kotlin-stdlib@2.0.21",
                       "purl":"pkg:maven/org.jetbrains.kotlin/kotlin-stdlib@2.0.21","scope":"required",
                       "hashes":[{"alg":"SHA-256","content":"f31cc53f105a7e48c093683bbd5437561d1233920513774b470805641bedbc09"}],
                       "licenses":[{"expression":"Apache-2.0 AND BSL-1.0"}]})
    components.append({"type":"library","group":"com.google.protobuf","name":"protobuf-javalite","version":"4.33.6",
                       "bom-ref":"pkg:maven/com.google.protobuf/protobuf-javalite@4.33.6",
                       "purl":"pkg:maven/com.google.protobuf/protobuf-javalite@4.33.6","scope":"required",
                       "description":"Shaded into Tink Android 1.24.0; version from upstream MODULE.bazel; no separate binary",
                       "licenses":[{"expression":"BSD-3-Clause"}]})
    bom = {"bomFormat":"CycloneDX","specVersion":"1.5","version":1,"components":components}
    put("assets/third-party-notices/runtime-sbom.cdx.json",
        (json.dumps(bom, sort_keys=True, indent=2)+"\n").encode("utf-8"),zipfile.ZIP_DEFLATED)
