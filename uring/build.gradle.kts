plugins { kotlin("multiplatform") }

// The io_uring core: rings, provided buffers, TCP, and a coroutine dispatcher that is the ring's event loop. Common
// Kotlin over two platform pieces, a syscall and native memory: JNI or FFM on the JVM, cinterop
// on Kotlin/Native.
kotlin {
    jvm { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    jvmToolchain(25)
    for (target in listOf(linuxX64(), linuxArm64())) {
        target.compilations.getByName("main").cinterops.create("sys") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/sys.def"))
        }
    }
    compilerOptions {
        freeCompilerArgs.addAll("-Xexpect-actual-classes")
        optIn.addAll("kotlin.concurrent.atomics.ExperimentalAtomicApi")
    }
    sourceSets {
        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
        }
        matching { it.name.startsWith("native") || it.name.startsWith("linux") }.all {
            languageSettings.optIn("kotlinx.cinterop.ExperimentalForeignApi")
            languageSettings.optIn("kotlin.experimental.ExperimentalNativeApi")
        }
    }
}

tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

val panama = tasks.register<JavaCompile>("compilePanama") {
    javaCompiler.set(javaToolchains.compilerFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    options.release.set(22)
    source("src/java22")
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("classes/panama"))
}

// Cross-compile both small JNI libraries without target headers or a sysroot.
val clang = providers.gradleProperty("uringClang").orNull
    ?: file("${System.getProperty("user.home")}/.konan/dependencies").listFiles()
        ?.filter { it.name.startsWith("llvm-") && it.resolve("bin/ld.lld").canExecute() }
        ?.maxByOrNull { it.lastModified() }?.resolve("bin/clang")?.absolutePath
    ?: "clang"

for (arch in listOf("x86_64", "aarch64")) {
    val shim = tasks.register<Exec>("compileJni_$arch") {
        val src = file("src/jni/syscall.c")
        val lib = layout.buildDirectory.file("jni/uring/linux-$arch.so").get().asFile
        inputs.file(src)
        inputs.property("clang", clang)
        outputs.file(lib)
        commandLine(clang, "--target=$arch-linux-gnu", "-fuse-ld=lld", "-nostdlib", "-shared",
            "-fPIC", "-O3", "-Wl,-z,now,-z,relro", src, "-o", lib)
    }
    tasks.named<Copy>("jvmProcessResources") { from(shim) { into("uring") } }
}

tasks.named<Jar>("jvmJar") {
    manifest.attributes("Multi-Release" to "true")
    from(panama) { into("META-INF/versions/22") }
}

tasks.register<Jar>("linuxChecksJar") {
    archiveClassifier.set("linux-checks")
    from(kotlin.targets.getByName("jvm").compilations.getByName("test").output.allOutputs)
}
