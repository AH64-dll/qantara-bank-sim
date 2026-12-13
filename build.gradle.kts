plugins { java }
group = "bank"
version = "0.1.0"

repositories { mavenCentral() }

java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }
sourceSets {
    main {
        java.setSrcDirs(listOf("contracts/generated/java", "contracts/samples/java", "core"))
    }
    test { java.setSrcDirs(listOf("acceptance")) }
}
dependencies {
    implementation("com.fasterxml.jackson.core:jackson-databind:2.20.1")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
dependencyLocking { lockAllConfigurations() }
tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "failed", "skipped") }
}
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
tasks.register<JavaExec>("contractSample") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("bank.samples.Decode")
}
