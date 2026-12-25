import com.google.protobuf.gradle.id

plugins {
    application
    alias(libs.plugins.protobuf)
}

dependencies {
    implementation(project(":grpc-microsoft-api"))
    implementation(libs.integration.api)
    implementation(libs.integration.server.support)
    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.protobuf)
    implementation(libs.grpc.stub)
    implementation(libs.grpc.services)
    implementation(libs.protobuf.java)
    implementation(libs.jackson.databind)
    implementation(libs.opennlp.api)
    compileOnly(libs.tomcat.annotations)
    runtimeOnly(libs.log4j.core)

    testImplementation(testFixtures(libs.integration.server.support))
    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.junit.launcher)
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}"
    }
    plugins {
        id("grpc") {
            artifact = "io.grpc:protoc-gen-grpc-java:${libs.versions.grpc.get()}"
        }
    }
    generateProtoTasks {
        all().forEach { task ->
            task.plugins {
                id("grpc")
            }
        }
    }
}

application {
    mainClass = "ai.pipestream.microsoft.connector.ConnectorServer"
}

// Microsoft's contracts are compiled on their own. protoc's Java generator
// (4.37) writes switches that fall through on purpose, and repeated message
// fields that the serial check refuses. Those two checks are off for the
// generated classes only; the adapter keeps them.
val compileContracts = tasks.register<JavaCompile>("compileContracts") {
    description = "Compiles the generated classes of Microsoft's contracts."
    source(tasks.named("generateProto"))
    include("**/*.java")
    classpath = configurations.compileClasspath.get()
    destinationDirectory = layout.buildDirectory.dir("classes/java/contracts")
    options.compilerArgs.addAll(listOf("-Xlint:-serial", "-Xlint:-fallthrough"))
}
tasks.named<JavaCompile>("compileJava") {
    exclude("microsoft/graph/**")
    classpath += files(compileContracts)
}
sourceSets.main {
    output.dir(compileContracts)
}
