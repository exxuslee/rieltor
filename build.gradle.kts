plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktor)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
    application
}

group = "com.rieltor"
version = "0.1.0"

val defaultTdlightNative = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
    "windows_amd64"
} else {
    "linux_amd64_gnu_ssl3"
}
val tdlightNativeClassifier = providers.gradleProperty("tdlightNativeClassifier")
    .orElse(defaultTdlightNative)

application {
    mainClass.set("com.rieltor.web.ApplicationKt")
}

tasks.register<JavaExec>("importTelegramHistory") {
    group = "application"
    description = "Import the last calendar month of monitored Telegram messages into the inbox once"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.rieltor.tools.TelegramHistoryMainKt")
    standardInput = System.`in`
}

tasks.register<JavaExec>("repostTikTok") {
    group = "application"
    description = "Repost one adsTab row through the shared queue: --args=\"<id> [iryna|kateryna]\""
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.rieltor.tools.TikTokRepostMainKt")
}

repositories {
    google()
    mavenCentral()
    maven { url = uri("https://mvn.mchv.eu/repository/mchv/") }
}

dependencies {
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.cors)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.auto.head.response)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.client.encoding)

    implementation(libs.logback.classic)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.sqlite.bundled)
    ksp(libs.androidx.room.compiler)
    implementation(libs.imageio.webp)
    implementation(libs.metadata.extractor)
    implementation(platform(libs.koin.bom))
    implementation(libs.koin.ktor)
    implementation(libs.koin.logger.slf4j)
    implementation(platform("it.tdlight:tdlight-java-bom:3.4.0+td.1.8.26"))
    implementation("it.tdlight:tdlight-java")
    implementation("it.tdlight:tdlight-natives") {
        artifact { classifier = tdlightNativeClassifier.get() }
    }
    implementation("org.telegram:telegrambots-longpolling:9.2.0")
    implementation("org.telegram:telegrambots-client:9.2.0")

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.kotlin.test.junit)
}

kotlin {
    jvmToolchain(21)
}

room {
    schemaDirectory("$projectDir/schemas")
}

tasks.register<Test>("databaseConcurrencyTest") {
    description = "Verify database access with the production limit of four shared IO workers"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { includeTestsMatching("com.rieltor.infrastructure.database.DatabaseDispatcherTest") }
    systemProperty("kotlinx.coroutines.io.parallelism", "4")
    jvmArgs("-XX:ActiveProcessorCount=1")
}
