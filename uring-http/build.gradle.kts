plugins { kotlin("multiplatform") }

// HTTP/1.1 on the uring core: request heads parsed where the kernel wrote them.
kotlin {
    jvm { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_22) }
    jvmToolchain(25)
    linuxX64()
    linuxArm64()
    sourceSets {
        commonMain.dependencies { api(project(":uring")) }
    }
}

tasks.withType<JavaCompile>().configureEach { options.release.set(22) }

tasks.register<Jar>("linuxChecksJar") {
    archiveClassifier.set("linux-checks")
    from(kotlin.targets.getByName("jvm").compilations.getByName("test").output.allOutputs)
}
