import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.2.21"
    id("com.gradleup.shadow") version "9.2.2"
    java
}

group = "com.cobblemonpaper"
version = "1.0.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")

    implementation("io.ktor:ktor-server-core:3.3.3")
    implementation("io.ktor:ktor-server-netty:3.3.3")
    implementation("io.ktor:ktor-server-websockets:3.3.3")
    implementation("io.ktor:ktor-client-core:3.3.3")
    implementation("io.ktor:ktor-client-cio:3.3.3")
    implementation("io.ktor:ktor-client-websockets:3.3.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")

    implementation("org.bouncycastle:bcpkix-jdk18on:1.80")
    implementation("org.slf4j:slf4j-api:2.0.17")
    implementation("org.slf4j:slf4j-simple:2.0.17")

    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.test {
    useJUnitPlatform()
}

tasks.processResources {
    filesMatching("plugin.yml") {
        expand("version" to project.version)
    }
    filteringCharset = "UTF-8"
}

tasks.jar {
    enabled = false
}

tasks.shadowJar {
    archiveBaseName.set("CobblemonPaper")
    archiveClassifier.set("")
    archiveVersion.set(project.version.toString())
    mergeServiceFiles()
    relocate("io.ktor", "com.cobblemonpaper.shaded.ktor")
    relocate("io.netty", "com.cobblemonpaper.shaded.netty")
    relocate("kotlinx", "com.cobblemonpaper.shaded.kotlinx")
    relocate("org.bouncycastle", "com.cobblemonpaper.shaded.bouncycastle")
    relocate("org.slf4j", "com.cobblemonpaper.shaded.slf4j")
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    from("LICENSE") {
        into("META-INF")
        rename { "LICENSE-CobblemonPaper.txt" }
    }
    from("THIRD_PARTY_NOTICES.md") {
        into("META-INF")
        rename { "THIRD_PARTY_NOTICES-CobblemonPaper.md" }
    }
    from("third-party") {
        into("META-INF/third-party")
    }
    manifest {
        attributes["Implementation-Title"] = "CobblemonPaper"
        attributes["Implementation-Version"] = project.version
    }
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
