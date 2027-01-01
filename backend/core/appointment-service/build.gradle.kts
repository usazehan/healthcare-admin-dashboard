import com.google.protobuf.gradle.*
import org.springframework.boot.gradle.tasks.bundling.BootJar
import java.time.Instant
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
    implementation("org.flywaydb:flyway-core")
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
    // Exercise the filter even when the developer hasn't supplied any of these keys.
    for (probe in listOf("SPRING_FLYWAY_URL", "FLYWAY_URL", "spring.datasource.hikari.jdbc-url")) {
        environment.putIfAbsent(probe, "forbidden")
    }
    // Limit the test worker's inherited configuration. IDE runs also have the Boot guard.
    environment.keys.removeIf { name ->
        val key = name.lowercase().filter(Char::isLetterOrDigit)
        listOf(
            "springdatasource", "springjpa", "springsqlinit", "springconfig", "springprofiles",
            "springapplicationjson", "hibernate", "jakartapersistence", "javaxpersistence",
            "hikaricp", "springmainlazyinitialization", "springdatajparepositoriesbootstrapmode",
            "springflyway", "flyway", "dbtargetid", "migrationusername", "migrationpassword",
            "postgrespassword", "dbusername", "dbpassword"
        ).any(key::startsWith)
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
// Match Gradle 8.14's full classname and display name, including injected parameters.
val had01Required = setOf(
    "DatabaseIsolationTest.defaultConfigHasNoDatabaseFallbackOrAutomaticDdl()",
    "DatabaseIsolationTest.missingDockerFailsBeforeApplicationStartup()",
    "DatabaseIsolationTest.missingDatasourceFailsBeforeRefresh()",
    "DatabaseIsolationTest.redirectedDatasourceFailsBeforeRefresh()",
    "DatabaseIsolationTest.missingContainerProofFailsBeforeRefresh()",
    "DatabaseIsolationTest.unconfiguredBootTestCannotInitializeDatabase()",
    "DatabaseIsolationTest.inheritedConfigurationCannotRedirectDisposableDatabase()",
    "DisposablePostgresCleanupTest.preservesOriginalFailureWhenCleanupFails()",
    "DisposablePostgresCleanupTest.reportsStandaloneCleanupFailure()",
    "DisposablePostgresCleanupTest.recoversCreatedAndExitedContainersAfterFailedLaunch()",
    "DisposablePostgresCleanupTest.rejectsUnverifiedCleanupTargets()",
    "HealthControllerTest.databaseFailureReturnsOnlyDown()",
    "RpcDiagnosticsTest.unexpectedRpcFailureLogsSafeDiagnostics()",
    "RpcDiagnosticsTest.invalidSqlStateIsNotLogged()",
    "ListenerIntegrationTest.listenersServeAndRebindWithoutOutboundRequests(CapturedOutput)",
    "ListenerIntegrationTest.restrictedRoleCanWriteAndCancelWithReflection(CapturedOutput)"
).map { "com.healthcare.appointment.$it" }.toSet()

// Fixed acceptance labels, independent of the test provider and domain enums.
val lifecycleMatrix = buildSet {
    for (state in listOf("SCHEDULED", "CONFIRMED", "COMPLETED", "CANCELLED", "NO_SHOW")) {
        for (action in listOf("CONFIRM", "EDIT", "CANCEL", "COMPLETE", "NO_SHOW")) {
            for (moment in listOf("BEFORE_START", "AT_START", "INSIDE", "AT_END", "AFTER_END")) {
                add("com.healthcare.appointment.AppointmentLifecycleTest.matrix $state $action $moment")
            }
        }
    }
}

val rehearsalRequired = listOf(
    "AppointmentMigrationTest.reviewedRehearsalIsAvailable()",
    "AppointmentMigrationTest.refusesUnownedAndMismatchedTargetsBeforeHistory()",
    "AppointmentMigrationTest.emptyV1AndRestoredLegacyConvergeAcrossRestarts()",
    "AppointmentMigrationTest.preservesInstantsInTokyoSession()",
    "AppointmentMigrationTest.rejectsMismatchedResolvedTimes()",
    "AppointmentMigrationTest.populatedV1RejectsMissingProvenance()",
    "AppointmentMigrationTest.rejectsIncompleteAndStaleProofThenRestoresToAnotherPeer()",
    "AppointmentMigrationTest.detectsChangedInputDuringLockedRecheck()",
    "AppointmentMigrationTest.verifiedRowsStayLockedAgainstCompetingInsert()",
    "PreflightRejectionTest.rejectsFoldAtTheResolver()",
    "PreflightRejectionTest.refusesUnsafeValuesAndIntervals()",
    "PreflightRejectionTest.refusesMissingOrAmbiguousTimeEvidence()",
    "PreflightRejectionTest.refusesSchemaHistoryAndGrantDrift()",
    "PreflightRejectionTest.checksIdentityProgressionWithoutAdvancing()",
    "MigrationRecoveryTest.rollbackDuringTimeConversion()",
    "MigrationRecoveryTest.rollbackDuringExclusionInstallation()",
    "MigrationRecoveryTest.rollbackWithHistoryPending()",
    "AppointmentExclusionTest.immediatePartialGistMetadata()",
    "AppointmentExclusionTest.boundaryWritesRequireChecksAndNonNulls()",
    "AppointmentExclusionTest.activeMatrixAndTerminalReuse()",
    "AppointmentExclusionTest.racingInsertsAndEditsReachPostgresTogether()",
    "MigrationPrivacyTest.restrictedFailuresStayPrivate(CapturedOutput)"
).map { "com.healthcare.appointment.migration.$it" }

val had02Required = had01Required + listOf(
    "gradleWorkerFiltersInheritedSettings()",
    "directLaunch: os-environment",
    "directLaunch: spring-property",
    "directLaunch: native-property",
    "rejectsMigrationOverride: spring-url",
    "rejectsMigrationOverride: spring-user",
    "rejectsMigrationOverride: spring-password",
    "rejectsMigrationOverride: spring-enable",
    "rejectsMigrationOverride: spring-disable",
    "rejectsMigrationOverride: spring-baseline",
    "rejectsMigrationOverride: native-url",
    "rejectsMigrationOverride: native-user",
    "rejectsMigrationOverride: native-password",
    "rejectsMigrationOverride: native-enable",
    "rejectsMigrationOverride: native-disable",
    "rejectsMigrationOverride: native-baseline"
).map { "com.healthcare.appointment.DatabaseIsolationTest.$it" } + listOf(
    "RealConnectionIsolationTest.productionV1SettingsRejectUnauthorizedConfiguration()",
    "RealConnectionIsolationTest.bootRejectsUnownedAndRedirectedConnections(CapturedOutput)",
    "RealConnectionIsolationTest.directJvmCannotRedirectMigration()",
    "MigrationIntegrationTest.bootstrapAndV1UseSeparateRestrictedLogins(CapturedOutput)",
    "MigrationIntegrationTest.historyCommitFailureRollsBackAndRetries(CapturedOutput)",
    "MigrationIntegrationTest.migrationAndHistoryLocksAreBounded(CapturedOutput)",
    "MigrationIntegrationTest.rejectsMissingTargetAndUnknownSchema(CapturedOutput)",
    "MigrationIntegrationTest.rejectsHistorySchemaAndPrivilegeDrift(CapturedOutput)",
    "MigrationIntegrationTest.realRpcAndHealthFailuresKeepMarkersPrivate(CapturedOutput)",
    "AppointmentLifecycleTest.bookingConfirmationAndReschedule()",
    "AppointmentLifecycleTest.intrinsicErrorsPrecedeAbsenceAndStaleness()",
    "AppointmentLifecycleTest.cancellationPreservesTextAndRejectsStaleAndFreshWrites()",
    "AppointmentLifecycleTest.elapsedUnchangedEditChecksVersionThenOriginalTime()",
    "AppointmentLifecycleTest.proposedStartIsCheckedOnlyForEditableVisits()",
    "AppointmentLifecycleTest.identicalEditAdvancesVersionAndAudit()",
    "AppointmentLifecycleTest.emptyEditTextClearsBothFields()",
    "AppointmentLifecycleTest.everyActionCanReachButNeverExceedTheVersionCeiling()",
    "AppointmentLifecycleTest.versionCeilingDoesNotMaskEarlierFailures()",
    "AppointmentValidationTest.rejectsLeadingZero()",
    "AppointmentValidationTest.acceptsCanonicalPositiveLongIdsOnly()",
    "AppointmentValidationTest.preservesCaseAndEnforcesBothReferenceBoundaries()",
    "AppointmentValidationTest.acceptsOnlyTheFiveNamedTypes()",
    "AppointmentValidationTest.rejectsEveryNonemptyResource()",
    "AppointmentValidationTest.normalizesAbsentTextAndPreservesWhitespace()",
    "AppointmentValidationTest.countsReasonAndNotesByCodePoint()",
    "AppointmentValidationTest.rejectsNulAndUnpairedSurrogatesInAllText()",
    "AppointmentValidationTest.measuresCancellationBeforeTrimming()",
    "AppointmentValidationTest.requiresBoundedExpectedVersionForEveryMutation()",
    "AppointmentValidationTest.rejectsUnsupportedGenericTargets()",
    "AppointmentValidationTest.diagnosticsContainOnlySafeCategories()",
    "AppointmentTimeTest.convertsAcrossMidnightWithDifferentOffsets()",
    "AppointmentTimeTest.rejectsEqualOrReversedInstantsRegardlessOfLocalTime()",
    "AppointmentTimeTest.rejectsInvalidCalendarsTimesAndOffsetShapes()",
    "AppointmentTimeTest.guardsConversionAndFormattingBounds()",
    "AppointmentTimeTest.acceptsExactMicrosecondsWithoutRounding()",
    "AppointmentTimeTest.requiresStrictlyFutureStartOnTheMicrosecondGrid()",
    "AppointmentTimeTest.samplesOnceForEachTimeDependentDecision()",
    "AppointmentTimeTest.validatesAndChecksAuthoritativeVersionBeforeSampling()",
    "AppointmentTimeTest.clockZoneCannotChangeAnInstant()"
).map { "com.healthcare.appointment.$it" } + lifecycleMatrix + rehearsalRequired

var testStartedAt: Long? = null
tasks.test {
    doFirst {
        // java.class.path in a Gradle worker may contain only the worker bootstrap.
        systemProperty("had.test.classpath", classpath.asPath)
        systemProperty("had.test.launchControl", System.getenv("HAD_ISOLATION_CONTROL") != null)
        testStartedAt = System.currentTimeMillis()
    }
}

fun registerGate(name: String, milestone: String, required: Set<String>) = tasks.register(name) {
    group = "verification"
    description = "Require fresh, passing evidence for the current $milestone regression list."
    dependsOn(tasks.test)
    val reports = tasks.test.get().reports.junitXml.outputLocation
    doLast {
        val start = testStartedAt ?: throw GradleException("$milestone tests did not run (excluded, skipped or NO-SOURCE)")
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        val seen = mutableSetOf<String>()
        val rejected = mutableListOf<String>()
        reports.get().asFile.listFiles().orEmpty()
            .filter { it.name.startsWith("TEST-") && it.extension == "xml" }
            .forEach { file ->
                val suite = parser.parse(file).documentElement
                // Copying a previous passing report can give it a fresh modification time.
                val timestamp = runCatching { Instant.parse(suite.getAttribute("timestamp")).toEpochMilli() }.getOrNull()
                if (timestamp == null || timestamp < start || file.lastModified() < start) {
                    throw GradleException("$milestone stale JUnit report or missing timestamp")
                }
                val cases = suite.getElementsByTagName("testcase")
                if (suite.tagName != "testsuite" || suite.getAttribute("tests").toIntOrNull() != cases.length) {
                    throw GradleException("$milestone incomplete JUnit report")
                }
                for (index in 0 until cases.length) {
                    val case = cases.item(index) as org.w3c.dom.Element
                    val id = case.getAttribute("classname") + "." + case.getAttribute("name")
                    if (id !in required) continue
                    if (!seen.add(id)) rejected.add("duplicate $id")
                    for (status in listOf("skipped", "failure", "error")) {
                        if (case.getElementsByTagName(status).length > 0) rejected.add("$status $id")
                    }
                }
            }
        for (id in required - seen) rejected.add("missing $id")
        if (rejected.isNotEmpty()) throw GradleException("$milestone rejected JUnit evidence: " + rejected.joinToString())
        logger.lifecycle("$milestone verified ${seen.size}/${required.size} required cases in fresh JUnit reports")
        if (milestone == "HAD-02") logger.lifecycle("HAD-02 acceptance 02a–02e is pending")
    }
}

registerGate("verifyHad01", "HAD-01", had01Required)
registerGate("verifyHad02", "HAD-02", had02Required)
