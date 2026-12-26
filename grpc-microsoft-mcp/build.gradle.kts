plugins {
    `java-library`
    application
}

description = "Microsoft Graph MCP tools for the combined grpc-mcp server (McpToolProvider)"

dependencies {
    api(libs.integration.mcp)
    implementation(project(":grpc-microsoft-api"))
    compileOnly(libs.tomcat.annotations)

    testImplementation(libs.mcp.core)
    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.junit.launcher)
}

// `run` / `installDist` start the combined grpc-mcp server with this
// module's tools on the classpath (plus the core catalog, entity, ledger
// and app tools). Add other connectors' *-mcp jars for a wider endpoint.
application {
    mainClass = "ai.pipestream.mcp.McpServerMain"
}

// The core's MCP image puts its own libraries before this module's jars, so
// the tools run on the core's protobuf-java, grpc and MCP SDK. Generated
// classes refuse to load on a protobuf-java older than their protoc.
val imageLibraries = configurations.create("imageLibraries") {
    isCanBeConsumed = false
}
dependencies {
    imageLibraries(libs.integration.mcp)
}
val imageTest = tasks.register<Test>("imageTest") {
    description = "Runs the tests with the core's MCP libraries first on the classpath, as in its image."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = imageLibraries + sourceSets.test.get().runtimeClasspath
}
tasks.check { dependsOn(imageTest) }
