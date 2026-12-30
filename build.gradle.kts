plugins {
    java
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
    alias(libs.plugins.spotbugs)
    id("pmd")
    alias(libs.plugins.spotless)
}

// Tool versions - these are used for plugin configuration, not dependency resolution
// Keeping as constants since they configure build tools, not runtime dependencies
val spotbugsToolVersion = "4.9.8"
val pmdToolVersion = "7.20.0"
val palantirVersion = "2.85.0"
val sourceCommitEnvironmentVariable = "SOURCE_COMMIT"
val missingSourceCommit = "unknown"
val sourceCommit = providers.environmentVariable(sourceCommitEnvironmentVariable).orElse(missingSourceCommit)

springBoot {
    mainClass.set("com.williamcallahan.javachat.JavaChatApplication")
    buildInfo {
        properties {
            additional.put("commit", sourceCommit)
        }
    }
}

group = "com.williamcallahan"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(libs.versions.java.get().toInt())
        vendor = JvmVendorSpec.BELLSOFT
    }
}

val mockitoAgent = configurations.create("mockitoAgent") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.ai:spring-ai-bom:${libs.versions.spring.ai.get()}")
        mavenBom("io.grpc:grpc-bom:${libs.versions.grpc.get()}")
    }
}

dependencies {
    // Logging - ensure consistent Logback + SLF4J stack
    implementation(libs.spring.boot.starter.logging)
    implementation(libs.logback.classic)

    // Jackson - explicitly include for all run modes
    implementation(libs.jackson.databind)

    // Spring Boot starters
    implementation(libs.bundles.spring.boot.web)
    // SMTP delivery for the self-hosted contact form (kept out of the web bundle: not a web concern)
    implementation(libs.spring.boot.starter.mail)
    runtimeOnly(libs.micrometer.registry.prometheus)
    // OpenTelemetry tracing (W3C traceparent propagation + MDC traceId/spanId); OTLP span export activates only when an endpoint is configured.
    // Intentionally excludes micrometer-registry-otlp so Prometheus remains the sole metrics exporter in the 512MB container budget.
    implementation(libs.spring.boot.micrometer.tracing.opentelemetry)
    runtimeOnly(libs.micrometer.tracing.bridge.otel)
    runtimeOnly(libs.opentelemetry.exporter.otlp) {
        // Use the JDK HttpClient sender for HTTP/protobuf OTLP export so OpenTelemetry does not force
        // openai-java-client-okhttp onto OkHttp 5.x (major bump from 4.12.0).
        exclude(group = "io.opentelemetry", module = "opentelemetry-exporter-sender-okhttp")
    }
    runtimeOnly(libs.opentelemetry.exporter.sender.jdk)

    // Spring AI
    implementation(libs.bundles.spring.ai)

    // OpenAI Java SDK for reliable streaming
    implementation(libs.openai.java)

    // Spring Boot .env file support
    implementation(libs.spring.dotenv)

    // HTML parsing
    implementation(libs.jsoup)

    // High-performance collections
    implementation(libs.fastutil)

    // Token counting
    implementation(libs.jtokkit)
    implementation(libs.lucene.core)
    implementation(libs.lucene.analysis.common)

    // Markdown processing
    implementation(libs.bundles.flexmark.all)

    // Caching
    implementation(libs.caffeine)

    // Qdrant Java gRPC client for hybrid vector operations
    implementation(libs.qdrant.client)

    // Guava (transitive via Qdrant; declared for direct ListenableFuture bridging)
    implementation(libs.guava)

    // gRPC (version managed by BOM)
    implementation(libs.grpc.core)

    // PDF processing
    implementation(libs.pdfbox)

    // Configuration processor
    annotationProcessor(libs.spring.boot.configuration.processor)

    // Development tools
    developmentOnly(libs.spring.boot.devtools)

    // macOS DNS resolver to avoid Netty warning on Mac
    // Version managed by Spring Boot; classifier for Apple Silicon
    runtimeOnly(variantOf(libs.netty.resolver.dns.native.macos) { classifier("osx-aarch_64") })
    runtimeOnly(libs.netty.resolver.dns.classes.macos)

    // Testing
    testImplementation(libs.bundles.testing)
    testRuntimeOnly(libs.junit.platform.launcher)
    mockitoAgent(libs.mockito.core) {
        isTransitive = false
    }

    // SpotBugs FindSecBugs plugin
    spotbugsPlugins(libs.findsecbugs.plugin)
}

// SpotBugs configuration
spotbugs {
    toolVersion.set(spotbugsToolVersion)
    ignoreFailures.set(false)
    // Keep SpotBugs in the explicit lint lane instead of attaching it to every build.
    runOnCheck.set(false)
    effort.set(com.github.spotbugs.snom.Effort.MAX)
    reportLevel.set(com.github.spotbugs.snom.Confidence.LOW)
    excludeFilter.set(file("config/spotbugs/spotbugs-exclude.xml"))
}

tasks.withType<com.github.spotbugs.snom.SpotBugsTask> {
    // Disable buggy FindSecBugs CORS detector that crashes on Spring config
    omitVisitors.add("CorsRegistryCORSDetector")
    excludeFilter.set(file("config/spotbugs/spotbugs-exclude.xml"))
    reports.create("html") {
        required.set(true)
    }
    reports.create("xml") {
        required.set(false)
    }
}

// PMD configuration
pmd {
    toolVersion = pmdToolVersion
    ruleSetFiles = files("config/pmd/pmd-ruleset.xml")
    isIgnoreFailures = false
}

tasks.withType<Pmd>().configureEach {
    reports {
        xml.required.set(false)
        html.required.set(true)
    }
}

spotless {
    java {
        target("src/main/java/**/*.java", "src/test/java/**/*.java")
        palantirJavaFormat(palantirVersion)
        removeUnusedImports()
    }
}

// Test configuration - base settings for all Test tasks
tasks.withType<Test> {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStackTraces = true
    }
    systemProperty("spring.profiles.active", "test")
    environment("OPENAI_MODEL", "claude-haiku-5-5")
    useJUnitPlatform()
    maxHeapSize = "1024m"
    jvmArgs(
        "-javaagent:${mockitoAgent.asPath}",
        "-XX:-OmitStackTraceInFastThrow",
        "-Xshare:off",
        "--enable-native-access=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "--add-opens", "java.base/java.util=ALL-UNNAMED",
        // Suppress sun.misc.Unsafe deprecation warnings from gRPC/Netty (Qdrant client dependency)
        // See: https://netty.io/wiki/java-24-and-sun.misc.unsafe.html
        "--sun-misc-unsafe-memory-access=allow"
    )
}

// Unit test task - exclude integration tests
tasks.test {
    environment("OPENAI_API_KEY", "test-token")
    environment("OPENAI_BASE_URL", "https://gateway.example.com/v1")
    useJUnitPlatform {
        excludeTags("integration")
    }
}

// Integration test task - only run integration-tagged tests
tasks.register<Test>("integrationTest") {
    description = "Runs integration tests."
    group = "verification"
    useJUnitPlatform {
        includeTags("integration")
    }
    shouldRunAfter(tasks.test)
}

// bootRun JVM configuration
// Note: -Dorg.gradle.jvmargs in Makefile configures Gradle daemon, not the app.
// These jvmArgs configure the actual Spring Boot application process.
tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
    jvmArgs(
        "-Xmx2g",
        "-Dio.netty.handler.ssl.noOpenSsl=true",
        "-Dio.grpc.netty.shaded.io.netty.handler.ssl.noOpenSsl=true",
        // Suppress sun.misc.Unsafe deprecation warnings from gRPC/Netty (Qdrant client dependency)
        // See: https://netty.io/wiki/java-24-and-sun.misc.unsafe.html
        "--sun-misc-unsafe-memory-access=allow"
    )
    systemProperty("java.net.preferIPv4Stack", "true")
    // spring.devtools.restart.enabled is controlled by devtools presence on classpath
}

// Custom helper tasks for scripts
tasks.register("buildForScripts") {
    description = "Build application JAR for use in scripts (skips tests)"
    group = "build"
    dependsOn(tasks.bootJar)
    doLast {
        val jarFile = tasks.bootJar.get().archiveFile.get().asFile
        println("Built JAR: ${jarFile.absolutePath}")
    }
}

tasks.register<JavaExec>("runDocumentProcessor") {
    description = "Run DocumentProcessor CLI for batch ingestion"
    group = "application"
    mainClass.set("com.williamcallahan.javachat.cli.DocumentProcessor")
    classpath = sourceSets["main"].runtimeClasspath
    systemProperty("spring.profiles.active", "cli")
    
    // Pass DOCS_DIR from environment or use default
    val docsDir = System.getenv("DOCS_DIR") ?: "${project.rootDir}/data/docs"
    environment("DOCS_DIR", docsDir)
    environment("SPRING_PROFILE", System.getenv("SPRING_PROFILE") ?: "local")
    args("--spring.main.web-application-type=none", "--server.port=0")
}

val bootJarPath = tasks.bootJar.get().outputs.files.singleFile.absolutePath

tasks.register("printJarPath") {
    description = "Print the path to the built boot JAR"
    group = "help"
    dependsOn(tasks.bootJar)
    doLast {
        println(bootJarPath)
    }
}
