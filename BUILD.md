# Build from source

Use JDK 21, Kotlin 2.0.21, Android SDK/API 35, Android build tools 35.0.0, Bash and Python 3. Install the Android SDK through an authorised distribution and accept applicable SDK terms yourself. Set `JAVA_HOME`, `KOTLIN_HOME`, `ANDROID_JAR` and `ANDROID_BUILD_TOOLS`, then run:

```sh
bash build.sh
```

The build checks SHA-256 hashes of dependencies and packages third-party notices and a CycloneDX runtime inventory. The output is an unsigned APK under `build/protected/`; it is not installable until signed. The GitHub Actions workflow runs when the `latest_build` branch is updated or when manually dispatched. It builds the unsigned APK, uploads only the source commit and SHA-256 checksum as verification metadata, and does not distribute APK binaries or sign releases. Release signing keys are not included in the repository. Each signed release will identify its exact source commit and include a source archive of that revision (including build scripts and licence notices), the signed APK checksum and signing-certificate fingerprint. The release source and APK must correspond, not merely point to a moving branch. See [third-party source references](THIRD_PARTY_SOURCES.md) for exact dependency source and build metadata. You can sign a locally built APK with your own Android signing key; it will not update an existing installation signed with a different key. Keep independent copies of your records before replacing an installation.

JSR305 3.0.2 is hash-pinned on the compilation and D8 classpath only; it is not a packaged runtime library. The applicable upstream attribution notices are retained. See [third-party source references](THIRD_PARTY_SOURCES.md) and [licence notices](third-party-notices/README.md).
