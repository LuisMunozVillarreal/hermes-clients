// Official parser/crypto distribution; local Java lifecycle and silent native adapter.
val nativeOutput = layout.buildDirectory.dir("wireguard/native")
val buildWireGuardNative by tasks.registering(Exec::class) {
    inputs.dir("wireguard-native")
    outputs.dir(nativeOutput)
    // The CI setup action only sets this after an exact input-key hit for all four ABIs.
    onlyIf {
        System.getenv("GITHUB_ACTIONS") != "true" || System.getenv("BRIDGE_CACHED_NATIVE") != "true"
    }
    val sdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
        ?: java.util.Properties().apply {
            rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
        }.getProperty("sdk.dir") ?: error("Set ANDROID_HOME for the WireGuard native build")
    commandLine("python3", file("wireguard-native/build.py"), nativeOutput.get().asFile, sdk)
}
val wireguardDistribution = configurations.create("wireguardDistribution") { isTransitive = false }
dependencies.add(wireguardDistribution.name, "com.wireguard.android:tunnel:1.0.20260102@aar")
val output = layout.buildDirectory.file("wireguard/tunnel-adapted.aar")
val adaptWireGuard by tasks.registering {
    dependsOn(buildWireGuardNative)
    inputs.dir(nativeOutput)
    inputs.files(wireguardDistribution)
    outputs.file(output)
    doLast {
        val input = wireguardDistribution.singleFile
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(input.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(hash == "2b9c16db026496123e4db695d26d03d1958a201096c7c4c89b21077dc70f3119") {
            "WireGuard distribution checksum mismatch"
        }
        val dest = output.get().asFile
        dest.parentFile.mkdirs()
        java.util.zip.ZipFile(input).use { aar ->
            java.util.zip.ZipOutputStream(dest.outputStream()).use { out ->
                aar.entries().asSequence().forEach { entry ->
                    // Hermes Clients never uses the root tools; do not distribute their binaries.
                    if (entry.name.startsWith("jni/") && !entry.isDirectory && !entry.name.endsWith("/libwg-go.so")) return@forEach
                    out.putNextEntry(java.util.zip.ZipEntry(entry.name).apply { time = 0 })
                    if (entry.name.endsWith("/libwg-go.so")) {
                        out.write(nativeOutput.get().file(entry.name.removePrefix("jni/")).asFile.readBytes())
                    } else if (entry.name == "classes.jar") {
                        val bytes = java.io.ByteArrayOutputStream()
                        java.util.zip.ZipInputStream(aar.getInputStream(entry)).use { jar ->
                            java.util.zip.ZipOutputStream(bytes).use { filtered ->
                                var item = jar.nextEntry
                                while (item != null) {
                                    if (!item.name.startsWith("com/wireguard/android/backend/GoBackend")) {
                                        filtered.putNextEntry(java.util.zip.ZipEntry(item.name).apply { time = 0 })
                                        jar.copyTo(filtered)
                                        filtered.closeEntry()
                                    }
                                    item = jar.nextEntry
                                }
                            }
                        }
                        out.write(bytes.toByteArray())
                    } else aar.getInputStream(entry).use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        }
    }
}
dependencies.add("implementation", files(output).builtBy(adaptWireGuard))
tasks.named("preBuild").configure { dependsOn(adaptWireGuard) }
