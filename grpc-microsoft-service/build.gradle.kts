plugins {
    application
    `java-test-fixtures`
}

dependencies {
    implementation(project(":grpc-microsoft-api"))
    implementation(libs.integration.server.support)
    implementation(libs.grpc.services)
    implementation(libs.jackson.databind)
    implementation(libs.opennlp.api)
    runtimeOnly(libs.log4j.core)

    testFixturesImplementation(libs.jackson.databind)
    testFixturesImplementation(libs.opennlp.api)

    testImplementation(project(":grpc-microsoft-connector"))
    testImplementation(libs.integration.host)
    testImplementation(libs.integration.sinks)
    testImplementation(testFixtures(libs.integration.okf))
    testImplementation(testFixtures(libs.integration.server.support))
    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.junit.launcher)
}

application {
    mainClass = "ai.pipestream.microsoft.MicrosoftServer"
}

// The recording and replay helpers are shared with the admin module's tests, not published.
val javaComponent = components["java"] as AdhocComponentWithVariants
javaComponent.withVariantsFromConfiguration(configurations["testFixturesApiElements"]) { skip() }
javaComponent.withVariantsFromConfiguration(configurations["testFixturesRuntimeElements"]) { skip() }

// The live smoke and coverage tests hit the real tenant, so they never run
// in the default test task (and are assumption-gated on credentials as a second guard).
tasks.named<Test>("test") {
    exclude("**/MicrosoftLiveSmokeIT.class")
    exclude("**/MicrosoftLiveCoverageIT.class")
    exclude("**/MicrosoftLiveWriteIT.class")
    exclude("**/MicrosoftLiveChangeIT.class")
    exclude("**/MicrosoftLiveFixtureIT.class")
    exclude("**/MicrosoftLiveGrantProbeIT.class")
    exclude("**/MicrosoftLiveLinkGroupCleanupIT.class")
    exclude("**/MicrosoftLiveScaleCleanupIT.class")
    exclude("**/MicrosoftConnectorWriteIT.class")
    exclude("**/MicrosoftLivePassIT.class")
    exclude("**/MicrosoftCopilotAccessIT.class")
    exclude("**/MicrosoftLiveStackIT.class")
    exclude("**/MicrosoftLiveWatchIT.class")
    // -PreplayRecordsDir=<dir> makes the write replay save the records it read there.
    providers.gradleProperty("replayRecordsDir").orNull?.let {
        systemProperty("replay.records.dir", file(it).path)
    }
}

tasks.register<Test>("liveSmokeTest") {
    description = "One cheap read against the real Microsoft Graph tenant; needs MICROSOFT_TENANT_ID + MICROSOFT_CLIENT_ID + MICROSOFT_CLIENT_SECRET, skips otherwise"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveSmokeIT")
    }
}

tasks.register<Test>("liveCoverageTest") {
    description = "Calls every MicrosoftService rpc against the real Microsoft Graph tenant and writes build/live-coverage.md; needs MICROSOFT_TENANT_ID + MICROSOFT_CLIENT_ID + MICROSOFT_CLIENT_SECRET, optional MICROSOFT_SITE_ID / MICROSOFT_DRIVE_IDS, skips otherwise"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveCoverageIT")
    }
    systemProperty("liveCoverage.report", layout.buildDirectory.file("live-coverage.md").get().asFile.path)
    // A live run is never up to date, and the report goes to stdout too.
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }
}

tasks.register<Test>("liveFixtureTest") {
    description = "Makes sure the test site holds one sample file and one list item for the read-only coverage run, writing only what is missing; needs the live credentials, MICROSOFT_SITE_ID and MICROSOFT_LIVE_FIXTURE=1, skips otherwise"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveFixtureIT")
    }
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }
}

tasks.register<Test>("liveGrantProbeTest") {
    description = "Tries list item, file and sharing writes next to the fixture on the test site and prints whether each was allowed, then removes what it wrote; needs the live credentials, MICROSOFT_SITE_ID and MICROSOFT_LIVE_GRANT_PROBE=1, skips otherwise"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveGrantProbeIT")
    }
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }
}

tasks.register<Test>("liveChangesTest") {
    description = "Calls every MicrosoftChangeService rpc against the real Microsoft Graph tenant with a notification receiver behind MICROSOFT_NOTIFICATION_PUBLIC_URL, writes one file and its subscriptions and removes them, records the exchanges and notifications, and writes build/live-changes.md; needs the live credentials, MICROSOFT_LIVE_CHANGES=1 and MICROSOFT_NOTIFICATION_PUBLIC_URL, skips otherwise"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveChangeIT")
    }
    systemProperty("liveChanges.report", layout.buildDirectory.file("live-changes.md").get().asFile.path)
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }
}

tasks.register<Test>("liveLinkGroupCleanup") {
    description = "Lists the sharing link groups of the test site that have no member and hold no permission level, and deletes them with MICROSOFT_LIVE_LINK_GROUPS=delete (list changes nothing); writes build/live-link-groups.md; needs MICROSOFT_TENANT_ID + MICROSOFT_CLIENT_ID + MICROSOFT_CLIENT_SECRET + MICROSOFT_CLIENT_CERT_PEM + MICROSOFT_SITE_ID, skips otherwise"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveLinkGroupCleanupIT")
    }
    systemProperty("liveLinkGroups.report", layout.buildDirectory.file("live-link-groups.md").get().asFile.path)
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }
}

tasks.register<Test>("liveScaleCleanup") {
    description = "Counts the files the scale runs left in the test site's library, and deletes them for good with MICROSOFT_LIVE_SCALE_CLEANUP=delete (count changes nothing); writes build/live-scale-cleanup.md; needs MICROSOFT_TENANT_ID + MICROSOFT_CLIENT_ID + MICROSOFT_CLIENT_SECRET + MICROSOFT_SITE_ID, skips otherwise"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveScaleCleanupIT")
    }
    systemProperty("liveScaleCleanup.report", layout.buildDirectory.file("live-scale-cleanup.md").get().asFile.path)
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }
}

tasks.register<Test>("liveWriteTest") {
    description = "Calls every MicrosoftService write rpc against the real Microsoft Graph tenant, inside one new test folder and one new test list that it removes, and writes build/live-write.md; needs MICROSOFT_TENANT_ID + MICROSOFT_CLIENT_ID + MICROSOFT_CLIENT_SECRET + MICROSOFT_SITE_ID and MICROSOFT_LIVE_WRITE=1, optional MICROSOFT_DRIVE_IDS, skips otherwise"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveWriteIT")
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftConnectorWriteIT")
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftConnectorAccessIT")
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLivePassIT")
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftCopilotAccessIT")
    }
    systemProperty("liveWrite.report", layout.buildDirectory.file("live-write.md").get().asFile.path)
    // A live run is never up to date, and the report goes to stdout too.
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }
}

tasks.register<Test>("liveStackScaleTest") {
    description = "Seeds the test site's library with thousands of files (SCALE_FILES, left on the site), runs a full pass, a pass from the cursors and a pass after files change through the containers scripts/live-stack.sh --scale started, and prints timings and container use; skips without STACK_DIR"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveScaleIT")
    }
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }
}

tasks.register<Test>("liveStackTest") {
    description = "Runs Extract passes over the test site through the containers scripts/live-stack.sh started, checks the OKF bundle they leave, crawls the site through the Copilot adapter and, with MICROSOFT_LIVE_WRITE=1, watches it around a file it makes and deletes; skips without STACK_DIR"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveStackIT")
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveWatchIT")
    }
    // The passes that must find nothing new run before the watch writes to the site.
    systemProperty("junit.jupiter.testclass.order.default", "org.junit.jupiter.api.ClassOrderer\$ClassName")
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }
}

tasks.register<Test>("liveStackSweepTest") {
    description = "Runs a full pass over the test site through the containers scripts/live-stack.sh --sweep started, kills the core and then the connector inside the document library, beside a hook that answers nothing; reads the tenant only; skips without STACK_DIR"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("ai.pipestream.microsoft.MicrosoftLiveSweepIT")
    }
    outputs.upToDateWhen { false }
    testLogging {
        showStandardStreams = true
    }
}
