plugins {
    id("io.quarkus")
}

dependencies {
    /**
     * Quarkus Extensions
     */
    implementation("io.quarkus:quarkus-arc")
    implementation("io.quarkus:quarkus-config-yaml")
    implementation("io.quarkus:quarkus-jackson")
    implementation("io.quarkus:quarkus-kubernetes-client")
    implementation("io.quarkus:quarkus-logging-json")
    implementation("io.quarkus:quarkus-micrometer")
    implementation("io.quarkus:quarkus-micrometer-registry-prometheus")
    implementation("io.quarkus:quarkus-rest-client-jackson")
    implementation("io.quarkus:quarkus-smallrye-health")

    /**
     * Fabric8 Kubernetes Client
     */
    implementation("io.fabric8:generator-annotations")
    implementation("io.fabric8:crd-generator-api-v2")

    /**
     * JSpecify
     */
    implementation(libs.jspecify)

    /**
     * Lombok
     */
    compileOnly(libs.lombok)
    annotationProcessor(libs.lombok)
    testImplementation(libs.lombok)
    testAnnotationProcessor(libs.lombok)

    /**
     * Quarkiverse Helm
     */
    implementation(libs.quarkiverse.helm)

    /**
     * Quarkiverse Operator SDK
     */
    implementation("io.quarkiverse.operatorsdk:quarkus-operator-sdk")
    implementation("io.quarkiverse.operatorsdk:quarkus-operator-sdk-annotations")

    /**
     * Testing
     */
    testImplementation("io.quarkus:quarkus-junit")
    testImplementation("io.quarkus:quarkus-junit-mockito")
    testImplementation("io.fabric8:kubernetes-server-mock")
    testImplementation("org.awaitility:awaitility")
    testImplementation(libs.assertj)
    testImplementation(libs.awsSdk.s3)
    testImplementation(libs.awsSdk.urlConnectionClient)
    testImplementation(libs.datafaker)
}

tasks.quarkusAppPartsBuild {
    doNotTrackState("Always execute Gradle task quarkusAppPartsBuild to generate the K8s deploy manifest kubernetes.yml, the CRDs, and to publish the Helm chart")
}

val mockitoAgentProvider = configurations.named("testRuntimeClasspath").map { classpath ->
    classpath.find { it.name.contains("mockito-core") }
}

tasks.withType<Test>().configureEach {
    // Required for the HelmTest
    dependsOn(tasks.quarkusAppPartsBuild)

    jvmArgumentProviders.add(MockitoArgumentProvider(mockitoAgentProvider))

    // The fabric8 client re-reads the kubeconfig on token refresh. A developer kubeconfig with an exec plugin
    // (e.g. `aws eks get-token`) then runs that plugin before many requests, which slows every test against the
    // Dev Services cluster. The tests use only the Dev Services cluster, so they must not see that file at all.
    environment("KUBECONFIG", layout.buildDirectory.file("no-kubeconfig").get().asFile.absolutePath)

    // The tests read these files at runtime. Without this, Gradle can skip the tests after a change to only them.
    inputs.files(
        rootProject.layout.projectDirectory.file("docs/examples/garage-values.yaml"),
        layout.projectDirectory.file("src/main/docker/garage.toml")
    ).withPathSensitivity(PathSensitivity.RELATIVE)
}

class MockitoArgumentProvider(
    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    val agentProvider: Provider<File>
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> {
        val agentFile = agentProvider.orNull
        return if (agentFile != null) {
            listOf("-javaagent:${agentFile.absolutePath}")
        } else {
            emptyList()
        }
    }
}
