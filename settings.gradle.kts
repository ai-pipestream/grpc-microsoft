plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "grpc-microsoft"

include("grpc-microsoft-api")
include("grpc-microsoft-service")
include("grpc-microsoft-output")
include("grpc-microsoft-connector")
include("grpc-microsoft-mcp")
include("grpc-microsoft-connect")
include("grpc-microsoft-admin")

// The shared core (ai.pipestream.integration:*) builds from source when a
// grpc-integration checkout is next to this one (or at -PintegrationDir);
// Gradle substitutes it for the published snapshots. Without a checkout the
// snapshots resolve from the ai.pipestream Forgejo registry.
val integrationDir = file(providers.gradleProperty("integrationDir").getOrElse("../grpc-integration"))
if (integrationDir.resolve("settings.gradle.kts").isFile) {
    includeBuild(integrationDir)
}

dependencyResolutionManagement {
    repositories {
        // protomolt (group ai.pipestream): a `publishToMavenLocal` from a
        // protomolt checkout wins, else Maven Central's snapshot repository.
        mavenLocal {
            content {
                includeGroup("ai.pipestream")
            }
        }
        mavenCentral()
        maven {
            name = "CentralSnapshots"
            url = uri("https://central.sonatype.com/repository/maven-snapshots/")
            mavenContent {
                snapshotsOnly()
                includeGroup("ai.pipestream")
            }
        }
        maven {
            name = "PipestreamRegistry"
            url = uri("https://git.rokkon.com/api/packages/ai-pipestream/maven")
            // Only the core comes from here; everything else is Central.
            content {
                includeGroup("ai.pipestream.integration")
            }
        }
    }
}
