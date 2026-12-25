plugins { kotlin("jvm") }

kotlin { jvmToolchain(25) }

val netty = "4.2.20.Final"
dependencies {
    implementation("io.netty:netty-codec-http:$netty")
    for (classifier in listOf("linux-aarch_64", "linux-x86_64")) {
        implementation("io.netty:netty-transport-native-epoll:$netty:$classifier")
        implementation("io.netty:netty-transport-native-io_uring:$netty:$classifier")
    }
}

tasks.register<Jar>("fatJar") {
    archiveBaseName.set("netty-app")
    archiveClassifier.set("all")
    archiveVersion.set("")
    manifest { attributes("Main-Class" to "bench.MainKt", "Enable-Native-Access" to "ALL-UNNAMED") }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    val jar = tasks.named<Jar>("jar")
    dependsOn(jar)
    from(jar.map { zipTree(it.archiveFile) })
    from(configurations.named("runtimeClasspath").map { cp -> cp.map { if (it.isDirectory) it else zipTree(it) } })
}
