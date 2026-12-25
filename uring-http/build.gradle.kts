plugins { kotlin("multiplatform") }

// HTTP/1.1 on the uring core: request heads parsed where the kernel wrote them.
kotlin {
    jvm { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_22) }
    jvmToolchain(25)
    linuxX64()
    linuxArm64()
    sourceSets {
        commonMain.dependencies { api(project(":uring")) }
        // The fuzz targets' annotations and FuzzedDataProvider; scripts/fuzz.sh runs them with Jazzer's own jar.
        jvmTest.dependencies { compileOnly("com.code-intelligence:jazzer-api:0.30.0") }
    }
}

tasks.withType<JavaCompile>().configureEach { options.release.set(22) }

val fuzzHooks = "uring/http/fuzz/MemoryHooks.class"

tasks.register<Jar>("linuxChecksJar") {
    archiveClassifier.set("linux-checks")
    from(kotlin.targets.getByName("jvm").compilations.getByName("test").output.allOutputs)
    exclude(fuzzHooks)
}

// Jazzer loads custom hooks with the boot class loader, and adds the jar they come from to its path.
tasks.register<Jar>("fuzzHooksJar") {
    archiveClassifier.set("fuzz-hooks")
    from(kotlin.targets.getByName("jvm").compilations.getByName("test").output.allOutputs)
    include(fuzzHooks)
}
