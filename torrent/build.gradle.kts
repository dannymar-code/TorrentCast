plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

val libtorrent: String by rootProject.extra
val desktopNative by configurations.creating

dependencies {
    api(project(":core"))
    api("org.libtorrent4j:libtorrent4j:$libtorrent")
    testImplementation("junit:junit:4.13.2")
    desktopNative("org.libtorrent4j:libtorrent4j-linux:$libtorrent")
}

/** The torrent client as built for the machine running the tests, plus native/piecememory.c. */
val unpackNative by tasks.registering(Copy::class) {
    from({ desktopNative.map { zipTree(it) } })
    include("**/x86_64/*.so")
    eachFile { path = name }
    includeEmptyDirs = false
    into(layout.buildDirectory.dir("native"))
}

tasks.test {
    dependsOn(unpackNative)
    val folder = layout.buildDirectory.dir("native").get().asFile.path
    systemProperty("java.library.path", listOfNotNull(folder, System.getenv("TORRENTCAST_NATIVE")).joinToString(":"))
    maxHeapSize = "2g"
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}
