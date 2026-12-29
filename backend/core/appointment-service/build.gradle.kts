import com.google.protobuf.gradle.*
import org.springframework.boot.gradle.tasks.bundling.BootJar
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    id("org.springframework.boot")
    id("io.spring.dependency-management")
    kotlin("jvm")
    kotlin("plugin.spring")
    id("com.google.protobuf")
}

group = "com.healthcare"
version = "0.0.1-SNAPSHOT"

java {
    sourceCompatibility = JavaVersion.VERSION_17
}

repositories {
    mavenCentral()
}

val grpcJavaVersion = "1.59.0"

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8")

    // gRPC
    implementation("io.grpc:grpc-netty-shaded:$grpcJavaVersion")
    implementation("io.grpc:grpc-protobuf:$grpcJavaVersion")
    implementation("io.grpc:grpc-stub:$grpcJavaVersion")
    implementation("io.grpc:grpc-kotlin-stub:1.4.0")
    implementation("com.google.protobuf:protobuf-kotlin:3.23.4")
    // Keep reflection and generated Java annotations without a second server lifecycle.
    implementation("io.grpc:grpc-services:$grpcJavaVersion")
    compileOnly("javax.annotation:javax.annotation-api:1.3.2")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor:1.7.3")

    // Database
    implementation("org.postgresql:postgresql")

    // Testing
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
    kotlinOptions {
        freeCompilerArgs += "-Xjsr305=strict"
        jvmTarget = "17"
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Limit the test worker's inherited configuration. IDE runs also have the Boot guard.
    environment.keys.removeIf { name ->
        val key = name.uppercase().replace("_", "")
        listOf("SPRINGDATASOURCE", "SPRINGJPA", "SPRINGSQLINIT", "SPRINGCONFIG", "SPRINGPROFILES",
            "SPRINGAPPLICATIONJSON", "HIBERNATE", "JAKARTAPERSISTENCE", "JAVAXPERSISTENCE")
            .any(key::startsWith)
    }
    // A cached result cannot prove this run has a working disposable database.
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("Requires live Docker and real listeners") { true }
}

tasks.named<BootJar>("bootJar") {
    archiveFileName.set("appointment-service.jar")
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:3.24.0" }
    plugins {
        id("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:1.58.0" }
    }
    generateProtoTasks {
        all().configureEach {
            plugins { id("grpc") }
        }
    }
}

// The protobuf plugin adds both generated Java source roots.
sourceSets.main {
    proto { srcDir(rootProject.file("backend/shared/protos")) }
}

tasks.named("compileKotlin") {
    dependsOn("generateProto")
}

// Require a new test execution and fresh JUnit XML only for the milestone gate.
// Individual "test --tests …" runs remain available.
val had01Required = setOf(
    "DatabaseIsolationTest.defaultConfigHasNoDatabaseFallbackOrAutomaticDdl",
    "DatabaseIsolationTest.missingDockerFailsBeforeApplicationStartup",
    "DatabaseIsolationTest.missingDatasourceFailsBeforeRefresh",
    "DatabaseIsolationTest.redirectedDatasourceFailsBeforeRefresh",
    "DatabaseIsolationTest.missingContainerProofFailsBeforeRefresh",
    "DatabaseIsolationTest.unconfiguredBootTestCannotInitializeDatabase",
    "DatabaseIsolationTest.inheritedConfigurationCannotRedirectDisposableDatabase",
    "DisposablePostgresCleanupTest.preservesOriginalFailureWhenCleanupFails",
    "DisposablePostgresCleanupTest.reportsStandaloneCleanupFailure",
    "DisposablePostgresCleanupTest.recoversCreatedAndExitedContainersAfterFailedLaunch",
    "DisposablePostgresCleanupTest.rejectsUnverifiedCleanupTargets",
    "HealthControllerTest.databaseFailureReturnsOnlyDown",
    "RpcDiagnosticsTest.unexpectedRpcFailureLogsSafeDiagnostics",
    "RpcDiagnosticsTest.invalidSqlStateIsNotLogged",
    "ListenerIntegrationTest.listenersServeAndRebindWithoutOutboundRequests",
    "ListenerIntegrationTest.restrictedRoleCanWriteAndCancelWithReflection"
).map { "com.healthcare.appointment.$it" }.toSet()

var testStartedAt: Long? = null
tasks.test {
    doFirst { testStartedAt = System.currentTimeMillis() }
}

tasks.register("verifyHad01") {
    group = "verification"
    description = "Run the tests and require fresh, passing evidence for every HAD-01 regression."
    dependsOn(tasks.test)
    val reports = tasks.test.get().reports.junitXml.outputLocation
    doLast {
        val start = testStartedAt ?: throw GradleException("HAD-01 tests did not run (excluded, skipped or NO-SOURCE)")
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        val passed = mutableSetOf<String>()
        val rejected = mutableSetOf<String>()
        reports.get().asFile.listFiles().orEmpty()
            .filter { it.name.startsWith("TEST-") && it.extension == "xml" && it.lastModified() >= start }
            .forEach { file ->
                val cases = parser.parse(file).getElementsByTagName("testcase")
                for (index in 0 until cases.length) {
                    val case = cases.item(index) as org.w3c.dom.Element
                    val id = case.getAttribute("classname") + "." + case.getAttribute("name").substringBefore('(')
                    if (listOf("skipped", "failure", "error").any { case.getElementsByTagName(it).length > 0 }) {
                        rejected.add(id)
                    } else {
                        passed.add(id)
                    }
                }
            }
        val missing = had01Required - (passed - rejected)
        if (missing.isNotEmpty()) {
            throw GradleException("HAD-01 missing, stale, filtered, skipped or failed tests: " + missing.joinToString())
        }
        logger.lifecycle("HAD-01 verified ${had01Required.size} required tests in fresh JUnit reports")
    }
}
