import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.jvm.tasks.Jar
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import java.util.regex.Pattern

// The jacoco plugin on the root project puts the plugin classes on the
// script classpath (typed accessors for the subproject configuration
// below) and registers nothing at the root that runs (no Test tasks).
plugins { id("jacoco") }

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

        // ── CI test-worker heap cap + OOM diagnostics (run 134111499609) ──
        // Each worker JVM defaults to a max heap of 1/4 of the agent's
        // RAM; on the 6-worker part-c agent the E2E load peak let the
        // workers grow toward that ceiling, and the aggregate demand
        // (6 × RAM/4 + the 2g daemon) outran the agent's RAM — the OS
        // then refused NATIVE allocations (JPLISAgent !errorOutstanding,
        // OutOfMemoryError thrown from the UncaughtExceptionHandler — a
        // native exhaustion, not a heap-space OOM, and the worker died
        // with no per-test output). Cap each CI worker at 1g (6 workers
        // + the daemon fit a typical agent) so no combination of workers
        // can over-allocate the machine; local dev keeps the default
        // ceiling (the box has the RAM, and a too-small ceiling would
        // turn a heavy suite into a heap OOM). Overridable per-run:
        // -PciTestHeap. The heap dump pinpoints the next real leak
        // (the "Upload heap dump (on failure)" CI step ships it).
        if (System.getenv("CI") != null) {
            maxHeapSize = (findProperty("ciTestHeap") as String?) ?: "1g"
            jvmArgs("-XX:+HeapDumpOnOutOfMemoryError", "-XX:HeapDumpPath=build/")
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

// ── JaCoCo coverage (standard Gradle plugin, D-40) ────────────────────
// The standard plugin EXISTS in Gradle 9 (the old "removed in 9.x"
// comment was wrong — verified in the gradle-jacoco-9.6.1.jar of the
// distribution in use). The agent attaches ONLY with -PenableCoverage=true
// (CI coverage runs + local measurement), so normal PR runs pay no
// instrumentation cost. The exec file lands at the legacy path
// (build/jacoco/test.exec); CI uploads it per job (ci.yml) and the
// Coverage Gate generates reports WITHOUT re-running tests — the
// jacocoTestReport / jacocoAggregateReportOnly / jacocoCoverageGate
// tasks have no dependency on test tasks. Report scope mirrors the legacy
// Maven profile: demo/examples packages excluded (pruned from the report
// class directories — the agent filter alone does not remove them from
// the report; unexecuted classes show up as 0 %).
// Local:  ./gradlew test -PenableCoverage=true jacocoTestReport jacocoCoverageGate
val enableCoverage = project.findProperty("enableCoverage")?.toString() == "true"

if (enableCoverage) {
    subprojects.forEach { subproject ->
        if (subproject.name in parentProjects) return@forEach
        subproject.apply(plugin = "jacoco")
        subproject.extensions.configure<JacocoPluginExtension> {
            toolVersion = "0.8.14" // same GAV as the legacy manual agent
        }
        subproject.tasks.withType<Test> {
            configure<JacocoTaskExtension> {
                includes = listOf("ssg.legoflow.*") // the legacy agent class filter
                excludes = listOf("*.demo.*", "*.examples.*")
            }
        }
        subproject.tasks.withType<JacocoReport> {
            reports.xml.required = true
            classDirectories.setFrom(
                subproject.fileTree(subproject.layout.buildDirectory.dir("classes/java/main")) {
                    exclude("**/demo/**", "**/examples/**")
                }
            )
        }
        // CI warm-cache priming: the agent jar is resolved lazily at test
        // EXECUTION — build-once never runs tests, so resolve it here or
        // the Test job would download it on the Maven Central 429 surface.
        subproject.tasks.register("primeJacocoAgent") {
            group = "build"
            description = "Resolve (download) this module's JaCoCo agent jar"
            val cfg = subproject.configurations.named("jacocoAgent")
            inputs.files(cfg)
            doLast {
                logger.lifecycle("primeJacocoAgent: ${subproject.path} -> ${cfg.get().files.size} artifact(s)")
            }
        }
    }
    tasks.register("primeJacocoAgent") {
        group = "build"
        description = "Resolve every module's JaCoCo agent jar (CI warm-cache priming)"
        dependsOn(subprojects.filter { it.name !in parentProjects }.map { it.tasks.named("primeJacocoAgent") })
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
    // Note: uses the project's own main output + runtimeClasspath — mirrors the Maven
    // shade plugin execution (the shaded jar bundles the module classes alongside deps;
    // runtimeClasspath alone omits the module classes, so JMH cannot find BenchmarkList).
    val benchmarkMainOutput = extensions.getByType(org.gradle.api.tasks.SourceSetContainer::class)
        .getByName("main").output
    tasks.register<JavaExec>("runBenchmarks") {
        group = "verification"
        description = "Run JMH performance benchmarks (mirrors Maven shade plugin execution)"
        dependsOn("classes")
        mainClass.set("org.openjdk.jmh.Main")
        classpath = benchmarkMainOutput + configurations["runtimeClasspath"]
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
        "testImplementation"(project(":lego-flow-http-proxy"))
        "testImplementation"(project(":lego-flow-http-auth-core"))
        "testImplementation"(project(":lego-flow-http-auth-basic-digest"))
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
        "testImplementation"(project(":lego-flow-snmp"))
        "testImplementation"(project(":lego-flow-dns"))
        "testImplementation"(project(":lego-flow-smtp"))
        "testImplementation"(project(":lego-flow-ftp"))
        "testImplementation"(project(":lego-flow-ldap"))
        "testImplementation"(project(":lego-flow-modbus"))
        "testImplementation"(project(":lego-flow-upnp"))
        // P2 media + RPC modules
        "testImplementation"(project(":lego-flow-coap"))
        "testImplementation"(project(":lego-flow-rtsp"))
        "testImplementation"(project(":lego-flow-rtp"))
        "testImplementation"(project(":lego-flow-sip"))
        "testImplementation"(project(":lego-flow-grpc"))
        "testImplementation"(project(":lego-flow-graphql"))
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
        systemProperty("interop.caddy.host", findProperty("interop.caddy.host") ?: "localhost")
        systemProperty("interop.caddy.port", findProperty("interop.caddy.port") ?: "8443")
        systemProperty("interop.aioquic.host", findProperty("interop.aioquic.host") ?: "localhost")
        systemProperty("interop.aioquic.port", findProperty("interop.aioquic.port") ?: "8444")
        systemProperty("interop.caddy-h3.host", findProperty("interop.caddy-h3.host") ?: "localhost")
        systemProperty("interop.caddy-h3.port", findProperty("interop.caddy-h3.port") ?: "8445")
        systemProperty("interop.http3.origin.port", findProperty("interop.http3.origin.port") ?: "18443")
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
        systemProperty("interop.ldap.host", findProperty("interop.ldap.host") ?: "127.0.0.1")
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
        // File transfer (mirrors the Maven failsafe ftp/telnet entries)
        systemProperty("interop.ftp.host", findProperty("interop.ftp.host") ?: "localhost")
        systemProperty("interop.ftp.port", findProperty("interop.ftp.port") ?: "2121")
        systemProperty("interop.telnet.host", findProperty("interop.telnet.host") ?: "localhost")
        systemProperty("interop.telnet.port", findProperty("interop.telnet.port") ?: "2223")
        // REST protocols
        systemProperty("interop.mysql.host", findProperty("interop.mysql.host") ?: "localhost")
        systemProperty("interop.mysql.port", findProperty("interop.mysql.port") ?: "3306")
        systemProperty("interop.mysql.user", findProperty("interop.mysql.user") ?: "root")
        systemProperty("interop.mysql.password", findProperty("interop.mysql.password") ?: "root")
        systemProperty("interop.mysql.db", findProperty("interop.mysql.db") ?: "legoflow_test")
        systemProperty("interop.imap.host", findProperty("interop.imap.host") ?: "127.0.0.1")
        systemProperty("interop.imap.port", findProperty("interop.imap.port") ?: "143")
        systemProperty("interop.imap.user", findProperty("interop.imap.user") ?: "test")
        systemProperty("interop.imap.password", findProperty("interop.imap.password") ?: "test")
        systemProperty("interop.imap.timeout", findProperty("interop.imap.timeout") ?: "10000")
        systemProperty("interop.syslog.host", findProperty("interop.syslog.host") ?: "localhost")
        systemProperty("interop.syslog.port", findProperty("interop.syslog.port") ?: "514")
        systemProperty("interop.coap.host", findProperty("interop.coap.host") ?: "127.0.0.1")
        systemProperty("interop.coap.port", findProperty("interop.coap.port") ?: "5683")
        systemProperty("interop.rtsp.host", findProperty("interop.rtsp.host") ?: "127.0.0.1")
        systemProperty("interop.rtsp.port", findProperty("interop.rtsp.port") ?: "8554")
        systemProperty("interop.sip.host", findProperty("interop.sip.host") ?: "127.0.0.1")
        systemProperty("interop.sip.port", findProperty("interop.sip.port") ?: "5060")
        systemProperty("interop.http.host", findProperty("interop.http.host") ?: "localhost")
        systemProperty("interop.http.port", findProperty("interop.http.port") ?: "80")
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
        .map { it.layout.buildDirectory.dir("jacoco").get().asFile.absolutePath }
    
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

// ── JaCoCo Aggregate Report, NO test dependency (D-40) ─────────────────
// The CI Coverage Gate runs THIS variant: the exec files arrive as job
// artifacts (uploaded by the Test/ssh jobs that actually ran the
// instrumented suites), so re-depending on every test task would just
// re-run the whole suite a second time (the pre-D-40 failure mode:
// 7 m 8 s of redundant execution in run 131053643461).
tasks.register("jacocoAggregateReportOnly", JacocoAggregateReportTask::class) {
    val execDirPaths = subprojects
        .filter { it.plugins.hasPlugin("java-library") || it.plugins.hasPlugin("java") }
        .map { it.layout.buildDirectory.dir("jacoco").get().asFile.absolutePath }

    setExecDirPaths(execDirPaths.toList())
    outputDir = layout.buildDirectory.dir("jacoco/aggregate").get().asFile

    outputs.upToDateWhen { false }
}

// ── Per-module coverage gate (D-40) ────────────────────────────────────
// The coverage job was report-only for years (no threshold anywhere —
// neither this Gradle task nor the legacy Maven profile enforced one).
// This makes it a real gate: it parses each module's standard
// jacocoTestReport XML (build/reports/jacoco/test/jacocoTestReport.xml,
// demo/examples pruned) and fails if the module's LINE rate is below
// its floor. Floors: 80 % default (the project's coverage estimate);
// modules below 80 % in the 2026-12-10 baseline (aggregate 81.1 %) get
// their baseline floored to the next 5 % step — a regression guard that
// leaves room to climb toward the 80 % uniform target (desired 90-95 %).
// Override any floor for tuning: -PcoverageFloorOverride=0.90
val coverageFloors = mapOf(
    "acl" to 0.89,                          // 89.1 % (D-41: config-package loader contract suites — Json/Properties/Xml/Yaml; the JSON loader parsed its documented schema as positional Lists (never worked), the XML attr() off-by-one dropped the first character of every attribute, the YAML parser dropped every empty-value key so no nested document ever parsed, the YAML keySize (int) cast CCE'd on a Long; User/Group membership made bidirectional)
    "auth/http-auth/spnego" to 0.80,        // 80.95 % (D-41: SPNEGO wrapper paths tested; the KDC-bound GSS exchange stays uncovered)
    "database/redis" to 0.90,               // 90.9 % (D-41: streams/server-commands/pubsub/transactions/cluster client/pipeline+codec suites; StreamStore sentinel bounds + XTRIM MINID + pubsub bare-unsubscribe name bugs fixed, RedisCodec wired through its buffer pool)
    "email/imap" to 0.92,                   // 92.49 % (D-41: session command-surface + codec/fetch parse suites, FetchHandler + InMemoryByteTransport bug fixes)
    "iot/upnp" to 0.81,                     // 81.9 % CI-mode (run 133224686798, after the SSDP early-re-advertisement + M-SEARCH-answer + 10 s CP re-scan change: the periodic-tick bodies, the multi-interface searchAll arm no E2E exercises, and the never-hit refresh catch are the permanently-uncovered/differently-timed lines; local CI-mode 82.28 % — the floor rides the CI measurement with the same variance margin the telnet-gateway/cluster-discovery floors use)
    "media/rtsp" to 0.85,                   // 85.3 % (D-41: stream-oriented codec feed tests + error branches)
    "media/sip" to 0.86,                    // 86.8 % (D-41: stream codec + server wire suite + transport E2E, 2 codec bug fixes)
    "messaging/amqp" to 0.82,               // 82.9 % (D-41: type-codec large forms + array shared-constructor suite, frame codec encode/lifecycle/accumulator-bounds suite, 2 codec bug fixes)
    "network/cluster/discovery" to 0.95,    // 95.8 % (D-41: unicast wire-path suite — querier/responder/browser/discovery receive paths + two protocol bug fixes)
    "network/dns" to 0.83,               // 83.97 % (D-41: DNSSEC validation over hand-rolled RFC 4035 signed data — the canonical-RDATA fix made real signatures verifiable; codec wire round-trips, RecursiveResolver over loopback UDP, DnsLookup E2E, ZoneFile content verification (inverted SOA guard fix), DnsServer robustness paths (bind-retry rollback, SERVFAIL on malformed datagrams, TC→TCP fallback), record equality/validity contracts)
    "network/ldap" to 0.85,                 // 85.5 % (D-41: filter BER round-trips + in-memory backend surface + full message round-trips/stream API, 13 record-equality fixes + compare case-sensitivity fix)
    "network/ssh" to 0.81,                  // 81.21 % CI-mode (D-41: codec cipher-mode dispatch suites (legacy/ETM/GCM/ChaCha/no-cipher + strict KEX + error paths), ScpClient E2E over loopback SshServer (3 SCP protocol fixes: D/E directory sink, error-byte trimmed away, combined-flag dispatch), agent-forwarding channel over a real cleartext transport, ECDH P-384/P-521 exchange hashes, PublicKeyAuth RFC 4252 sign-data + JCA verify)
    "network/telnet/telnet-gateway" to 0.80,   // 83.3 % CI-mode (D-41: socket-branch E2E + service send-guard tests; floor = floor5 of the CI measurement — CI excludes transport-eval, and a 2-line measurement variance was observed)
    "network/terminals/terminals-base" to 0.80,   // 82.19 % (D-41: value-object contracts, KeyTranslator keypad/control tables, accessor branches)
    "network/terminals/xterm" to 0.95,      // 97.5 % (D-41: factory lambdas, DEC no-op arms, SGR surface, DECRQSS queries; residual = dead DECRQSS $q branch)
    "rpc/graphql" to 0.82,                  // 82.1 % (D-41: HTTP client + WebSocket client wire E2E against self-started loopback servers)
    "service" to 0.81                       // 81.6 % (D-41: channel-package contract suites — BufferPool, InMemoryByteHeadBuffer, PipelineTransport, SslPipelineByteTransport E2E, TcpServer/TcpClient, WireCaptureInterceptor, InMemoryTransport pair; InMemoryByteHeadBuffer empty-send guard fix)
)
val coverageFloorOverride = findProperty("coverageFloorOverride")?.toString()?.toDoubleOrNull()

tasks.register("jacocoCoverageGate") {
    group = "verification"
    description = "Fail if any module's line coverage is below its per-module floor (D-40)"
    if (enableCoverage) {
        dependsOn(subprojects.filter { it.name !in parentProjects }.map { it.tasks.named("jacocoTestReport") })
    }
    doLast {
        val lineCounter = Pattern.compile("<counter type=\"LINE\" missed=\"(\\d+)\" covered=\"(\\d+)\"")
        var totalM = 0L
        var totalC = 0L
        var analyzed = 0
        val failures = mutableListOf<String>()
        // Never tested in the coverage run: demo apps (out of scope), the
        // benchmarks and interop-tests modules (excluded from the normal
        // build — no exec data, D-33/interop policy), and the three
        // intermediate category aggregators that have no src of their own
        // (lego-flow-cluster/terminals/telnet — included as projects, no
        // classes, no test task output, never produce an exec file).
        val outOfScope = setOf("demos", "benchmarks", "interop-tests",
                "lego-flow-cluster", "lego-flow-terminals", "lego-flow-telnet")
        val missing = mutableListOf<String>()
        logger.lifecycle("Per-module line coverage (floors; 80 % default, baseline floors in coverageFloors):")
        subprojects.filter { it.name !in parentProjects }.sortedBy { it.path }.forEach { p ->
            if (p.name in outOfScope) return@forEach
            val xml = p.layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml").get().asFile
            if (!xml.exists()) {
                missing.add(p.path)
                logger.lifecycle("${p.path.padEnd(44)}  NO REPORT — exec data missing")
                return@forEach
            }
            // the LAST LINE counter in the document is the root (module total)
            val matcher = lineCounter.matcher(xml.readText())
            var root: java.util.regex.MatchResult? = null
            while (matcher.find()) root = matcher.toMatchResult()
            val rootCounter = root ?: return@forEach
            val missed = rootCounter.group(1).toLong()
            val covered = rootCounter.group(2).toLong()
            if (missed + covered == 0L) return@forEach
            val rate = covered.toDouble() / (missed + covered)
            val relDir = rootProject.projectDir.toPath().relativize(p.projectDir.toPath()).toString().replace(java.io.File.separatorChar, '/')
            val floor = coverageFloorOverride ?: (coverageFloors[relDir] ?: 0.80)
            totalM += missed
            totalC += covered
            analyzed++
            val ok = rate + 1e-9 >= floor
            if (!ok) failures.add("${p.path} (${(rate * 100).let { String.format("%.1f", it) }} % < floor ${(floor * 100).let { String.format("%.0f", it) }} %)")
            logger.lifecycle("${p.path.padEnd(44)}  ${(rate * 100).let { String.format("%6.1f", it) }} %   floor ${(floor * 100).let { String.format("%3.0f", it) }} %   ${if (ok) "ok" else "BELOW"}")
        }
        val inScope = subprojects.filter { it.name !in parentProjects && it.name !in outOfScope }.size
        val aggRate = if (totalM + totalC > 0) totalC.toDouble() / (totalM + totalC) else 0.0
        val aggFloor = coverageFloorOverride ?: 0.80
        logger.lifecycle("${"AGGREGATE (${analyzed} of $inScope modules)".padEnd(44)}  ${(aggRate * 100).let { String.format("%6.1f", it) }} %   floor ${(aggFloor * 100).let { String.format("%3.0f", it) }} %   ${if (aggRate + 1e-9 >= aggFloor) "ok" else "BELOW"}")
        if (analyzed == 0) throw GradleException("coverage-gate: no module reports found — run with -PenableCoverage=true and exec files in place")
        // D-51: a missing exec file used to print "no report — skipped" and
        // silently shrink the gate to the modules that DID upload (CI
        // 133079686417: same-named multi-job artifacts were not merged —
        // the gate checked 5 of 59 modules). Every in-scope module must
        // have a report; otherwise the gate cannot vouch for the floor.
        if (missing.isNotEmpty()) {
            throw GradleException("coverage-gate: exec data missing for ${missing.size} module(s): " + missing.joinToString(", "))
        }
        if (failures.isNotEmpty() || aggRate + 1e-9 < aggFloor) {
            throw GradleException("coverage gate failed: " + failures.joinToString("; ") + if (aggRate + 1e-9 < aggFloor) " aggregate ${(aggRate * 100).let { String.format("%.1f", it) }} % < ${String.format("%.0f", aggFloor * 100)} %" else "")
        }
        logger.lifecycle("coverage-gate: PASS")
    }
}

// (D-40) The previous unconditional manual-agent section lived here: it
// attached -javaagent to EVERY test task on EVERY build (normal PR runs
// paid 10-30 % instrumentation cost for an opt-in coverage job). Replaced
// by the gated standard-plugin section above ("JaCoCo coverage (standard
// Gradle plugin, D-40)").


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
                    username = project.findProperty("gpr.user") as String? ?: System.getenv("GITHUB_ACTOR") ?: "000ssg"
                    password = project.findProperty("gpr.key") as String? ?: System.getenv("PACKAGE_PAT") ?: System.getenv("GITHUB_TOKEN")
                }
            }
        }
    }
}
