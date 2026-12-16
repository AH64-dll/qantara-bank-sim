plugins { java }
group = "bank"
version = "0.1.0"

repositories {
    maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
    mavenCentral()
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }
sourceSets {
    main {
        java.setSrcDirs(listOf("contracts/generated/java", "core"))
    }
    test { java.setSrcDirs(listOf("acceptance", "contracts/samples/java")) }
}
dependencies {
    implementation("com.fasterxml.jackson.core:jackson-databind:2.20.1")
    implementation("org.postgresql:postgresql:42.7.8")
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
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("bank.samples.Decode")
}
tasks.register("printRuntimeClasspath") {
    dependsOn(tasks.named("classes"))
    doLast {
        println(sourceSets.main.get().runtimeClasspath.asPath)
    }
}
