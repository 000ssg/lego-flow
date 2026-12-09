import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.jvm.tasks.Jar
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

group = "ssg"
version = property("legoFlowVersion") as String

// Centralize version constants from gradle.properties (using non-deprecated API for Gradle 9.x)
val javaRelease = project.property("javaRelease") as String
val slf4jVersion = project.property("slf4jVersion") as String
val slf4jSimpleVersion = project.property("slf4jSimpleVersion") as String
val junitVersion = project.property("junitVersion") as String
val junitPlatformVersion = project.property("junitPlatformVersion") as String
val mockitoVersion = project.property("mockitoVersion") as String
val assertjVersion = project.property("assertjVersion") as String

// Parent-only projects (no Java sources — equivalent to Maven pom-packaging)
val parentProjects = setOf("lego-flow-auth", "lego-flow-http-auth", "lego-flow-web", "lego-flow-iot", "lego-flow-messaging", "lego-flow-rpc", "lego-flow-database", "lego-flow-email", "lego-flow-network", "lego-flow-media")

repositories {
    mavenCentral()
}

subprojects {
    // Set group and version for ALL subprojects (including pom-style aggregators)
    group = "ssg"
    version = rootProject.version

    // Skip Java plugin for parent-only (pom-packaging) projects
    if (name in parentProjects) return@subprojects

    apply(plugin = "java-library")

    // Java toolchain — tells Gradle (and IntelliJ) which JDK to use
    configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(javaRelease.toInt()))
        }
    }

    tasks.withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.release.set(javaRelease.toInt())
    }

    // ── Test configuration ─────────────────────────────────────────────
    // Mirrors Maven surefire configuration.

    tasks.withType<Test> {
        useJUnitPlatform()

        // ── Disable parallel test execution within each module.
        //    Many tests use Thread.sleep() and shared network resources
        //    (servers, sockets) that aren't safe for parallel execution.
        //    Re-enable only after all timing tests are made parallel-safe
        //    with proper synchronization or resource isolation.
        //    Mirrors Maven surefire <parallel>none</parallel>. ──────────
        maxParallelForks = 1
        dependsOn(tasks.named("jar"))

        // JVM args for test forks
        jvmArgs("-XX:+UseG1GC")

        // ── CI observability (run 130688521811) ────────────────────────
        // The Test job's silent tail (4.5 min with no log lines) read as a
        // hang: under --parallel, only failure events stream by default and
        // passing tests are invisible until their task finishes. On CI,
        // stream every test start (progress) and full failure stacks
        // (the console one-line summary "java.io.IOException at
        // FtpServiceBranchE2ETest.java:81" carries no message — the next
        // failure must be diagnosable from the log alone).
        if (System.getenv("CI") != null) {
            testLogging {
                events = setOf(TestLogEvent.STARTED, TestLogEvent.FAILED)
                exceptionFormat = TestExceptionFormat.FULL
            }
        }

        // ── transport-eval exclusion on CI (D-3 clause, run 130688521811) ─
        // The A/B TransportEvaluationTest classes are the WIP.md evidence
        // base — measurements are produced LOCALLY per phase (R-3: decisions
        // cite the machine). On CI they are regression weight without
        // evidentiary value (~17% of total test time; the per-class tail
        // outliers on the 4-core agent). Exclude them on CI unless a phase
        // explicitly needs the CI-runner numbers (-PrunTransportEval).
        if (System.getenv("CI") != null && findProperty("runTransportEval") == null) {
            useJUnitPlatform {
                excludeTags("transport-eval")
            }
        }
    }

    repositories {
        mavenCentral()
    }

    // Common test dependencies for all modules
    dependencies {
        "testImplementation"("org.junit.jupiter:junit-jupiter:$junitVersion")
        "testImplementation"("org.assertj:assertj-core:$assertjVersion")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher:$junitPlatformVersion")
        "testImplementation"("org.slf4j:slf4j-api:${project.property("slf4jVersion")}")
        "testRuntimeOnly"("org.slf4j:slf4j-simple:$slf4jSimpleVersion")
    }

    // ── Infrastructure module special handling (benchmarks, interop-tests) ──

    when (name) {
        "benchmarks" -> setupBenchmarkModule()
        "interop-tests" -> setupInteropTestsModule()
    }
}

// ── JaCoCo coverage configuration ─────────────────────────────────────
// Gradle 9.x removed the built-in jacoco plugin.  This section provides
// equivalent functionality using the org.jacoco:org.jacoco.agent artifact.
//
// Enable with: ./gradlew test -PenableCoverage=true
// After tests, .exec files will be in each module's build/jacoco/ directory.
// For full XML/HTML reports, Maven is still needed (jacoco-coverage profile).

val enableCoverage = project.findProperty("enableCoverage")?.toString() == "true"

if (enableCoverage) {
    val jacocoAgentCfg = configurations.create("jacocoAgent")
    dependencies.add("jacocoAgent", "org.jacoco:org.jacoco.agent:0.8.14:runtime")
    
    // Resolve agent during configuration phase (safe — no parallel execution at this point)
    val agentJar = jacocoAgentCfg.files.firstOrNull()
        ?: run {
            logger.warn("JaCoCo agent not found; coverage instrumentation will be skipped")
            null
        }

    if (agentJar != null) {
        subprojects.forEach { subproject ->
            if (subproject.name !in parentProjects) {
                subproject.tasks.withType<Test> {
                    val destFile = "${subproject.layout.buildDirectory.get().asFile}/jacoco/test.exec"
                    jvmArgs("-javaagent:${agentJar.absolutePath}=includes=ssg.legoflow.**,output=file,destfile=${destFile}")
                }
            }
        }
    }
}

// ── CI warm-cache priming: download every test-RUNTIME dependency ─────
// `classes testClasses` resolves only the COMPILE classpaths. The
// testRuntimeOnly dependencies (junit-platform-launcher, slf4j-simple,
// each module's test-runtime extras) and the interop reference
// implementations are downloaded by the first job that RUNS tests. In
// CI that is the per-platform/ssh/protocol jobs — in parallel, on the
// Maven Central HTTP 429 surface (run 130410383915: the ssh-tests job
// 429'd three times on junit-platform-launcher while the warm cache
// held everything else). The build-once job runs the root
// resolveTestRuntime aggregator (per-module tasks below, the declared
// input makes the resolution safe under Gradle 9) so the warm cache
// holds every test-time artifact before any test job starts.
subprojects {
    if (name in parentProjects) return@subprojects
    tasks.register("resolveTestRuntime") {
        group = "build"
        description = "Resolve (download) this module's test runtime classpath"
        val cfg = configurations.named("testRuntimeClasspath")
        inputs.files(cfg)
        doLast {
            logger.lifecycle("resolveTestRuntime: ${project.path} -> ${cfg.get().files.size} artifacts")
        }
    }
}
tasks.register("resolveTestRuntime") {
    group = "build"
    description = "Resolve (download) every module's test runtime classpath (CI warm-cache priming)"
    dependsOn(subprojects.filter { it.name !in parentProjects }.map { it.tasks.named("resolveTestRuntime") })
}

// Configure benchmarks module: JMH + dependencies (mirrors benchmarks/pom.xml)
fun Project.setupBenchmarkModule() {
    val jmhVersion = "1.37"
    
    dependencies {
        "implementation"("org.openjdk.jmh:jmh-core:$jmhVersion")
        "annotationProcessor"("org.openjdk.jmh:jmh-generator-annprocess:$jmhVersion")
        // Core modules
        "implementation"(project(":lego-flow-blocks"))
        "implementation"(project(":lego-flow-service"))
        // Protocol modules under test (mirrors benchmarks/pom.xml dependencies)
        "implementation"(project(":lego-flow-http"))
        "implementation"(project(":lego-flow-mqtt"))
        "implementation"(project(":lego-flow-http-auth-core"))
        "implementation"(project(":lego-flow-http-auth-basic-digest"))
        "implementation"(project(":lego-flow-redis"))
        "implementation"(project(":lego-flow-dns"))
        "implementation"(project(":lego-flow-smtp"))
        "implementation"(project(":lego-flow-coap"))
        "implementation"("org.slf4j:slf4j-simple:" + property("slf4jSimpleVersion"))
    }

    // Exclude from publish lifecycle (mirrors Maven install/deploy skip config)
    tasks.withType<Jar>().configureEach { enabled = false }
    
    // Run benchmarks: ./gradlew :benchmarks:runBenchmarks --args=".*HttpThroughputBenchmark.*"
    // Note: Uses runtimeClasspath directly — mirrors Maven shade plugin execution
    tasks.register<JavaExec>("runBenchmarks") {
        group = "verification"
        description = "Run JMH performance benchmarks (mirrors Maven shade plugin execution)"
        dependsOn("classes")
        mainClass.set("org.openjdk.jmh.Main")
        classpath = configurations["runtimeClasspath"]
    }
}

// Configure interop-tests module: protocol deps + Docker system properties (mirrors interop-tests/pom.xml)
//
// BUILD POLICY: interop-tests is NOT part of the normal build. It compiles and
// runs only with explicit opt-in: -PskipInteropTests=false (CI interop jobs,
// or a deliberate local periodic run). A plain `./gradlew test` never touches
// it. (The 2026-12-04 CI failure — interop test sources compiled in the normal
// build against an incomplete classpath — must not be able to recur.)
//
// DEPENDENCY MIRROR: the list below must stay in sync with interop-tests/pom.xml
// (same lego modules + same external reference implementations). Adding an
// interop test against a new protocol requires updating BOTH files.
fun Project.setupInteropTestsModule() {
    val interopEnabled = findProperty("skipInteropTests") == "false"

    // Protocol modules under test (mirrors interop-tests/pom.xml dependencies)
    dependencies {
        // Core
        "testImplementation"(project(":lego-flow-service"))
        // P1 protocol modules
        "testImplementation"(project(":lego-flow-http"))
        "testImplementation"(project(":lego-flow-mqtt"))
        "testImplementation"(project(":lego-flow-redis"))
        "testImplementation"(project(":lego-flow-mysql"))
        "testImplementation"(project(":lego-flow-postgresql"))
        "testImplementation"(project(":lego-flow-ssh"))
        "testImplementation"(project(":lego-flow-http2"))
        "testImplementation"(project(":lego-flow-http3"))
        "testImplementation"(project(":lego-flow-telnet-base"))
        "testImplementation"(project(":lego-flow-telnet-negotiation"))
        "testImplementation"(project(":lego-flow-telnet-gateway"))
        "testImplementation"(project(":lego-flow-vt100"))
        "testImplementation"(project(":lego-flow-xterm"))
        "testImplementation"(project(":lego-flow-tn3270"))
        "testImplementation"(project(":lego-flow-tn5250"))
        // P2/P3 protocol modules (P2: AMQP, NATS, XMPP, IMAP; P3: STOMP, LDAP, SYSLOG)
        "testImplementation"(project(":lego-flow-amqp"))
        "testImplementation"(project(":lego-flow-nats"))
        "testImplementation"(project(":lego-flow-xmpp"))
        "testImplementation"(project(":lego-flow-imap"))
        "testImplementation"(project(":lego-flow-stomp"))
        "testImplementation"(project(":lego-flow-syslog"))
        "testImplementation"(project(":lego-flow-dns"))
        "testImplementation"(project(":lego-flow-smtp"))
        "testImplementation"(project(":lego-flow-ftp"))
        "testImplementation"(project(":lego-flow-ldap"))
        // P2 media + RPC modules
        "testImplementation"(project(":lego-flow-coap"))
        "testImplementation"(project(":lego-flow-rtsp"))
        "testImplementation"(project(":lego-flow-rtp"))
        "testImplementation"(project(":lego-flow-sip"))
        "testImplementation"(project(":lego-flow-grpc"))
        // Kafka and WAMP
        "testImplementation"(project(":lego-flow-kafka"))
        "testImplementation"(project(":lego-flow-wamp"))
        // External reference implementations (mirrors interop-tests/pom.xml)
        "testImplementation"("org.apache.sshd:sshd-core:2.14.0")
        "testImplementation"("org.apache.sshd:sshd-mina:2.14.0")
        "testImplementation"("com.rabbitmq:amqp-client:5.22.0")
        "testImplementation"("org.apache.qpid:proton-j:0.34.0")
        // Required by MINA SSHD's generator host-key provider (in-process SSH server)
        "testImplementation"("org.bouncycastle:bcprov-jdk18on:1.80")
        // SLF4J for interop test logging
        "testRuntimeOnly"("org.slf4j:slf4j-simple:$slf4jSimpleVersion")
    }

    // Excluded from the normal build unless explicitly enabled (see BUILD POLICY)
    tasks.named("compileTestJava") { enabled = interopEnabled }

    // Filter by group: -Pinterop.group=interop-messaging-core
    tasks.withType<Test> {
        enabled = interopEnabled

        // JUnit 5 tag filtering for interop groups
        val interopGroup = findProperty("interop.group")?.toString()
        if (interopGroup != null) {
            useJUnitPlatform {
                includeTags(interopGroup)
            }
        }

        // Groups without tests yet (e.g. interop-kafka, interop-wamp) must not
        // fail the build on "no tests discovered": -Pinterop.failIfNoTests=false
        val failIfNoTests = findProperty("interop.failIfNoTests")?.toString() ?: "true"
        filter { failOnNoDiscoveredTests = failIfNoTests.toBoolean() }

        // System properties for Docker targets (mirrors Maven failsafe plugin config)
        systemProperty("interop.nginx.host", findProperty("interop.nginx.host") ?: "localhost")
        systemProperty("interop.nginx.port", findProperty("interop.nginx.port") ?: "8080")
        systemProperty("interop.mosquitto.host", findProperty("interop.mosquitto.host") ?: "localhost")
        systemProperty("interop.mosquitto.port", findProperty("interop.mosquitto.port") ?: "1883")
        systemProperty("interop.redis.host", findProperty("interop.redis.host") ?: "localhost")
        systemProperty("interop.redis.port", findProperty("interop.redis.port") ?: "6379")
        systemProperty("interop.pg.host", findProperty("interop.pg.host") ?: "localhost")
        systemProperty("interop.pg.port", findProperty("interop.pg.port") ?: "5432")
        systemProperty("interop.pg.user", findProperty("interop.pg.user") ?: "legoflow")
        systemProperty("interop.pg.password", findProperty("interop.pg.password") ?: "legoflow")
        systemProperty("interop.pg.db", findProperty("interop.pg.db") ?: "legoflow_test")
        systemProperty("interop.xmpp.host", findProperty("interop.xmpp.host") ?: "localhost")
        systemProperty("interop.xmpp.port", findProperty("interop.xmpp.port") ?: "5222")
        systemProperty("interop.xmpp.domain", findProperty("interop.xmpp.domain") ?: "localhost")
        systemProperty("interop.xmpp.username", findProperty("interop.xmpp.username") ?: "test")
        systemProperty("interop.xmpp.password", findProperty("interop.xmpp.password") ?: "test")
        systemProperty("interop.amqp.host", findProperty("interop.amqp.host") ?: "localhost")
        systemProperty("interop.amqp.port", findProperty("interop.amqp.port") ?: "5672")
        systemProperty("interop.amqp.username", findProperty("interop.amqp.username") ?: "guest")
        systemProperty("interop.amqp.password", findProperty("interop.amqp.password") ?: "guest")
        systemProperty("interop.nats.host", findProperty("interop.nats.host") ?: "localhost")
        systemProperty("interop.nats.port", findProperty("interop.nats.port") ?: "4222")
        systemProperty("interop.stomp.host", findProperty("interop.stomp.host") ?: "localhost")
        systemProperty("interop.stomp.port", findProperty("interop.stomp.port") ?: "61613")
        systemProperty("interop.ldap.host", findProperty("interop.ldap.host") ?: "localhost")
        systemProperty("interop.ldap.port", findProperty("interop.ldap.port") ?: "389")
        systemProperty("interop.ldap.bindDn", findProperty("interop.ldap.bindDn") ?: "cn=admin,dc=example,dc=com")
        systemProperty("interop.ldap.bindPassword", findProperty("interop.ldap.bindPassword") ?: "admin")
        systemProperty("interop.ldap.baseDn", findProperty("interop.ldap.baseDn") ?: "dc=example,dc=com")
        systemProperty("interop.ldap.timeout", findProperty("interop.ldap.timeout") ?: "10000")
        systemProperty("interop.stomp.vhost", findProperty("interop.stomp.vhost") ?: "/")
        systemProperty("interop.stomp.login", findProperty("interop.stomp.login") ?: "guest")
        systemProperty("interop.stomp.passcode", findProperty("interop.stomp.passcode") ?: "guest")
        systemProperty("interop.amqp.vhost", findProperty("interop.amqp.vhost") ?: "/")
        systemProperty("interop.amqp.queue", findProperty("interop.amqp.queue") ?: "interop-test-queue")
    }

    // Exclude from publish lifecycle (mirrors Maven install/deploy skip config)
    tasks.withType<Jar>().configureEach { enabled = false }
}

// ── JaCoCo Aggregate Report (Phase 3: replace Maven jacoco-maven-plugin) ───
// Registers JacocoAggregateReportTask from buildSrc to produce HTML + XML reports.
// Run: ./gradlew jacocoAggregateReport --info for verbose output

tasks.register("jacocoAggregateReport", JacocoAggregateReportTask::class) {
    val execDirPaths = subprojects
        .filter { it.plugins.hasPlugin("java-library") || it.plugins.hasPlugin("java") }
        .map { it.buildDir.resolve("jacoco").absolutePath }
    
    setExecDirPaths(execDirPaths.toList())
    outputDir = layout.buildDirectory.dir("jacoco/aggregate").get().asFile
    
    // Always run - input dirs are stable but .exec file contents change per build
    outputs.upToDateWhen { false }
    
    // Depend on all test tasks so .exec files are generated first
    subprojects.forEach { subproject ->
        if (subproject.plugins.hasPlugin("java-library") || subproject.plugins.hasPlugin("java")) {
            dependsOn(subproject.tasks.named("test"))
        }
    }
}

// ── JaCoCo Agent Configuration for Test Instrumentation ────────────────────────
// Adds -javaagent to all test tasks so .exec files are generated during testing.
// Mirrors Maven jacoco-maven-plugin prepare-agent goal.

val jacocoAgentVersion = "0.8.14"
val jacocoAgent by configurations.creating {
    isTransitive = false
}
dependencies.add(jacocoAgent.name, "org.jacoco:org.jacoco.agent:$jacocoAgentVersion:runtime")

subprojects.forEach { subproject ->
    if (subproject.plugins.hasPlugin("java-library") || subproject.plugins.hasPlugin("java")) {
        subproject.tasks.withType<Test> {
            val agentJar = jacocoAgent.files.firstOrNull()
            if (agentJar != null) {
                jvmArgs("-javaagent:${agentJar.absolutePath}=includes=ssg.legoflow.**,output=file,destfile=${subproject.layout.buildDirectory.get().asFile}/jacoco/test.exec")
            }
        }
    }
}


// ── Maven Publish — for publishing to local repo or GitHub Packages ──
// Skip publishing for benchmarks and interop-tests (no jars produced)
val skipPublishProjects = setOf("benchmarks", "interop-tests")

subprojects.forEach { subproject ->
    if (subproject.name in skipPublishProjects) return@forEach
    
    subproject.plugins.apply("maven-publish")
    
    subproject.configure<PublishingExtension> {
        publications.create("maven", MavenPublication::class.java) {
            // For parent-only (pom-style) projects, publish as POM
            if (subproject.name in parentProjects) {
                pom {
                    packaging = "pom"
                }
            } else {
                from(subproject.components.getByName("java"))
            }
            
            groupId = subproject.group.toString()
            artifactId = subproject.name
            version = subproject.version.toString()
            
            pom {
                name.set(subproject.name)
                description.set(subproject.description ?: "Lego Flow ${subproject.name} module")
                url.set("https://github.com/000ssg/lego-flow")
                
                licenses {
                    license {
                        name.set("MIT")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("000ssg")
                        name.set("Sergey Sidorov")
                    }
                }
                scm {
                    connection.set("scm:git:git@github.com:000ssg/lego-flow.git")
                    developerConnection.set("scm:git:git@github.com:000ssg/lego-flow.git")
                    url.set("https://github.com/000ssg/lego-flow")
                }
            }
        }
        
        repositories {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/000ssg/lego-flow")
                credentials {
                    username = project.findProperty("gpr.user") as String? ?: System.getenv("GITHUB_ACTOR")
                    password = project.findProperty("gpr.key") as String? ?: System.getenv("GITHUB_TOKEN")
                }
            }
        }
    }
}
