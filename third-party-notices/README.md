# Third-party notices
These notices accompany the unsigned APK; they do not grant a licence to this application's own source.

- Kotlin standard library 2.0.21: notices from the exact compiler distribution (JetBrains); stdlib JVM/shared third-party notices are included.
- Tink Android 1.24.0: Apache 2.0; LICENSE from the exact upstream v1.24.0 tag (the Maven binary contains no notice file). Upstream: https://github.com/tink-crypto/tink-java/tree/v1.24.0 .
- Tink embeds shaded protobuf-javalite (4.33.6 according to Tink v1.24.0 MODULE.bazel); upstream licence at https://github.com/protocolbuffers/protobuf/blob/v33.6/LICENSE .
- Apache Commons Compress, IO, Lang, and Codec: their exact embedded META-INF/LICENSE.txt and NOTICE.txt are added automatically from the hash-verified binary JARs when packaging.

The published Tink Android 1.24.0 POM also declares four nonoptional compile
dependencies: androidx.annotation:annotation-jvm 1.8.2 from
Google Maven (Apache-2.0), com.google.code.findbugs:jsr305 3.0.2
(Apache-2.0 plus CC BY 2.5 for four concurrent annotations), Gson 2.13.2
(Apache-2.0, exact gson-parent-2.13.2 upstream tag), and Error Prone annotations
2.41.0 (Apache-2.0, exact upstream v2.41.0 tag). JSR305 is hash-pinned for compilation and the D8 classpath only; its annotation classes are not packaged into the runtime APK. Its original attribution and licence notices are retained. Other listed dependencies are packaged as runtime libraries. Gson also declares the same
Error Prone annotations version. AndroidX's Kotlin stdlib 1.7.10 dependency is
resolved by the already bundled backward-compatible 2.0.21 runtime.

Apache Commons Compress declares Zstandard JNI, Brotli, XZ and ASM optional;
these are not packaged. The importer explicitly accepts only ZIP STORE/DEFLATE
methods, not optional codecs, and performs no Pack200/ASM operations. The exact
runtime Maven coordinates, binary hashes and licence identifiers are recorded
in privacy-candidate/dependencies.json; note that this is an inventory, not a
claim that every library API or CVE has been independently audited.
