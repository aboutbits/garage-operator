package it.aboutbits.garage.helm;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerPort;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.LocalPortForward;
import io.quarkus.test.junit.QuarkusTest;
import it.aboutbits.garage._support.testdata.base.TestUtil;
import it.aboutbits.garage._support.testdata.persisted.Given;
import it.aboutbits.garage.core.CRPhase;
import it.aboutbits.garage.core.ResourceRef;
import it.aboutbits.garage.core.SecretKeyRef;
import it.aboutbits.garage.core.adminapi.GarageAdminApi;
import it.aboutbits.garage.core.adminapi.GarageAdminClientFactory;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static it.aboutbits.garage._support.testdata.base.TestUtil.AWAIT_SECONDS;
import static it.aboutbits.garage._support.testdata.base.TestUtil.ENV_VAR_KUBECONFIG;
import static it.aboutbits.garage._support.testdata.base.TestUtil.awaitPhase;
import static it.aboutbits.garage._support.testdata.base.TestUtil.createTempKubeConfig;
import static it.aboutbits.garage._support.testdata.base.TestUtil.runHelm;
import static it.aboutbits.garage.core.KubernetesService.SECRET_TYPE_OPAQUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;

/// Runs the operator against a Garage that the Garage project's own Helm chart installed into the Dev Services
/// cluster, with the values the docs give an administrator: `docs/examples/garage-values.yaml`.
///
/// The other tests run against the Compose Dev Service, which only mirrors what the chart deploys. This one covers
/// what a mirror cannot: the admin token from `environment` and the Admin API on its own Service.
///
/// The operator runs in the test JVM, outside the cluster, so it reaches the Admin API Service through a port
/// forward instead of the cluster DNS name.
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@RequiredArgsConstructor
@NullMarked
class GarageHelmChartTest {
    private static final String CHART = "oci://git.deuxfleurs.fr/deuxfleurs/charts/garage";
    /// Keep in sync with this: the Garage image of `src/main/docker/compose-devservices.yml` with its appVersion, and
    /// in the `README.md` the `--version` of the showcase and the Garage version of the compatibility table.
    private static final String CHART_VERSION = "0.10.7";
    /// The CustomResourceDefinition of the Garage version that the chart installs, as in the showcase of the
    /// `README.md`. The values file keeps Garage from installing it.
    private static final String GARAGE_NODE_CRD_URL =
            "https://git.deuxfleurs.fr/Deuxfleurs/garage/raw/tag/v2.6.0/script/k8s/crd/garagenodes.deuxfleurs.fr.yaml";
    private static final String GARAGE_NODE_CRD_NAME = "garagenodes.deuxfleurs.fr";
    /// Relative to the `operator` project directory, the working directory of the tests.
    private static final Path VALUES_PATH = Paths.get("..", "docs", "examples", "garage-values.yaml");

    private static final String NAMESPACE = "garage-helm-chart-test";
    /// The release name of the showcase in the `README.md`, so that the Services have the names that it gives.
    private static final String RELEASE_NAME = "acme";
    /// The chart adds `-garage` to a release name that does not contain it.
    private static final String FULLNAME = RELEASE_NAME + "-garage";
    /// The names that `docs/examples/garage-values.yaml` uses.
    private static final String SECRET_NAME = "garage-secrets";
    private static final String SECRET_KEY_RPC_SECRET = "rpcSecret";
    private static final String SECRET_KEY_ADMIN_TOKEN = "GARAGE_ADMIN_TOKEN";
    /// `<fullname>-admin`, which the chart creates with `service.admin.enabled`.
    private static final String ADMIN_SERVICE_NAME = FULLNAME + "-admin";
    private static final int ADMIN_PORT = 3903;
    private static final int S3_PORT = 3900;
    private static final String REQUEST_POD_NAME = "service-requests";
    private static final String BUCKET_NAME = "official-chart-bucket";
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);

    private static final String RPC_SECRET = "5c1d2e3f4a5b6c7d8e9f0a1b2c3d4e5f60718293a4b5c6d7e8f9a0b1c2d3e4f5";
    private static final String ADMIN_TOKEN = "garage-helm-chart-test-admin-token";

    private final KubernetesClient kubernetesClient;

    private final Given given;

    private final GarageAdminClientFactory garageAdminClientFactory;

    private @Nullable Path kubeConfigPath;

    /// Helm pulls the chart into its cache. The environment of the `helm` process has no `HOME`, so without this
    /// the cache would land in the working directory.
    private @Nullable Path helmHomePath;

    private @Nullable LocalPortForward adminPortForward;

    private @Nullable GarageAdminApi garageAdminApi;

    @BeforeAll
    void installGarage() throws IOException {
        TestUtil.resetEnvironment(kubernetesClient);

        kubernetesClient.namespaces()
                .resource(new NamespaceBuilder()
                        .withNewMetadata()
                        .withName(NAMESPACE)
                        .endMetadata()
                        .build()
                )
                .serverSideApply();

        kubernetesClient.secrets()
                .inNamespace(NAMESPACE)
                .resource(new SecretBuilder()
                        .withNewMetadata()
                        .withNamespace(NAMESPACE)
                        .withName(SECRET_NAME)
                        .endMetadata()
                        .withType(SECRET_TYPE_OPAQUE)
                        .addToStringData(SECRET_KEY_RPC_SECRET, RPC_SECRET)
                        .addToStringData(SECRET_KEY_ADMIN_TOKEN, ADMIN_TOKEN)
                        .build()
                )
                .serverSideApply();

        try (var crd = URI.create(GARAGE_NODE_CRD_URL).toURL().openStream()) {
            kubernetesClient.load(crd).serverSideApply();
        }

        kubeConfigPath = createTempKubeConfig(kubernetesClient, "kubeconfig-garage-helm-chart-test-");
        helmHomePath = Files.createTempDirectory("helm-home-garage-helm-chart-test-");

        // `--wait` returns once the readiness probe of the values file passes. The time goes into the image pulls.
        helm(
                "install", RELEASE_NAME, CHART,
                "--version", CHART_VERSION,
                "--namespace", NAMESPACE,
                "--values", VALUES_PATH.toAbsolutePath().normalize().toString(),
                "--wait",
                "--timeout", "5m"
        );

        adminPortForward = kubernetesClient.services()
                .inNamespace(NAMESPACE)
                .withName(ADMIN_SERVICE_NAME)
                .portForward(ADMIN_PORT);

        garageAdminApi = garageAdminClientFactory.create(URI.create(adminEndpoint()), ADMIN_TOKEN);
    }

    @AfterAll
    void uninstallGarage() {
        // Every step runs even when an earlier one fails: the Dev Services cluster is shared with the other tests.
        assertAll(
                // Before Garage is gone: the finalizers of the resources call its Admin API.
                () -> TestUtil.resetEnvironment(kubernetesClient),
                () -> {
                    if (garageAdminApi instanceof Closeable closeable) {
                        closeable.close();
                    }
                },
                () -> {
                    if (adminPortForward != null) {
                        adminPortForward.close();
                    }
                },
                () -> {
                    if (kubeConfigPath != null && helmHomePath != null) {
                        helm("uninstall", RELEASE_NAME, "--namespace", NAMESPACE, "--ignore-not-found");
                    }
                },
                () -> {
                    if (kubeConfigPath != null) {
                        Files.deleteIfExists(kubeConfigPath);
                    }
                },
                () -> {
                    if (helmHomePath != null) {
                        deleteRecursively(helmHomePath);
                    }
                },
                () -> {
                    // Also removes the PersistentVolumeClaims, which outlive the release.
                    kubernetesClient.namespaces().withName(NAMESPACE).delete();

                    // A rerun on the same cluster cannot create the Secret while the namespace is terminating.
                    await().atMost(Duration.ofSeconds(AWAIT_SECONDS))
                            .pollInterval(Duration.ofMillis(100))
                            .until(() -> kubernetesClient.namespaces().withName(NAMESPACE).get() == null);
                },
                () -> kubernetesClient.apiextensions()
                        .v1()
                        .customResourceDefinitions()
                        .withName(GARAGE_NODE_CRD_NAME)
                        .delete()
        );
    }

    @Test
    @DisplayName("A Garage installed with the Garage Helm chart and the documented values should be set up by the operator")
    void garageHelmChart_isSetUpByOperator() {
        // given
        var adminEndpoint = adminEndpoint();
        var garageAdminApi = Objects.requireNonNull(this.garageAdminApi);

        var adminSecretRef = new SecretKeyRef();

        adminSecretRef.setNamespace(NAMESPACE);
        adminSecretRef.setName(SECRET_NAME);
        adminSecretRef.setKey(SECRET_KEY_ADMIN_TOKEN);

        // precondition: the chart left the node without a layout, which is the GarageCluster's to apply
        assertThat(garageAdminApi.getClusterStatus().nodes())
                .singleElement()
                .satisfies(node -> assertThat(node.role()).isNull());

        // when
        var garageCluster = given.one()
                .garageCluster()
                .withAdminEndpoint(adminEndpoint)
                .withAdminSecretRef(adminSecretRef)
                .withZone("default")
                .withCapacity("20Gi")
                .returnFirst();

        var readyGarageCluster = awaitPhase(kubernetesClient, garageCluster, CRPhase.READY);

        var garageClusterConnection = given.one()
                .garageClusterConnection()
                .withAdminEndpoint(adminEndpoint)
                .withAdminSecretRef(adminSecretRef)
                .returnFirst();

        awaitPhase(kubernetesClient, garageClusterConnection, CRPhase.READY);

        var connectionRef = new ResourceRef();

        connectionRef.setNamespace(garageClusterConnection.getMetadata().getNamespace());
        connectionRef.setName(garageClusterConnection.getMetadata().getName());

        var garageBucket = given.one()
                .bucket()
                .withConnectionRef(connectionRef)
                .withBucketName(BUCKET_NAME)
                .returnFirst();

        awaitPhase(kubernetesClient, garageBucket, CRPhase.READY);

        // then
        var node = garageAdminApi.getClusterStatus().nodes().getFirst();

        assertThat(node.id()).isEqualTo(readyGarageCluster.getStatus().getNodeId());

        var role = Objects.requireNonNull(node.role());

        assertThat(role.zone()).isEqualTo("default");
        assertThat(role.capacity()).isEqualTo(21474836480L);

        assertThat(garageAdminApi.listBuckets())
                .anySatisfy(bucket -> assertThat(bucket.globalAliases()).contains(BUCKET_NAME));
    }

    @Test
    @DisplayName("The probes of the documented values should work on the Garage that the chart deploys")
    void garageHelmChart_runsProbesOfValues() throws IOException, InterruptedException {
        // given
        // `helm install --wait` covers only the readiness probe, and the test is over before the liveness probe
        // would restart the Pod. So read the probes that `docs/examples/garage-values.yaml` put on the container.
        var container = kubernetesClient.apps()
                .statefulSets()
                .inNamespace(NAMESPACE)
                .withName(FULLNAME)
                .get()
                .getSpec()
                .getTemplate()
                .getSpec()
                .getContainers()
                .getFirst();

        var livenessProbe = container.getLivenessProbe();
        var readinessProbe = container.getReadinessProbe();

        // precondition: the chart still renders the probes of the values, in the kinds this test knows how to check
        assertThat(livenessProbe).isNotNull();
        assertThat(livenessProbe.getHttpGet()).isNotNull();
        assertThat(readinessProbe).isNotNull();
        assertThat(readinessProbe.getTcpSocket()).isNotNull();

        var livenessPort = containerPort(container, livenessProbe.getHttpGet().getPort());
        var readinessPort = containerPort(container, readinessProbe.getTcpSocket().getPort());

        // when
        // The liveness probe: no token, as the kubelet sends none. The port forward goes to the admin port, so the
        // request stands for the probe only while the probe uses that port.
        HttpResponse<Void> response;
        try (var httpClient = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build()) {
            response = httpClient.send(
                    HttpRequest.newBuilder(URI.create(adminEndpoint() + livenessProbe.getHttpGet().getPath()))
                            .timeout(HTTP_TIMEOUT)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.discarding()
            );
        }

        // then
        assertThat(livenessPort).contains(ADMIN_PORT);
        assertThat(readinessPort).isPresent();
        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("Garage should announce itself for the discovery without cluster-wide permissions")
    void garageHelmChart_needsNoClusterWidePermissions() {
        // given
        var clusterRoleBindingsOfGarage = kubernetesClient.rbac()
                .clusterRoleBindings()
                .list()
                .getItems()
                .stream()
                .filter(binding -> binding.getSubjects() != null && binding.getSubjects()
                        .stream()
                        .anyMatch(subject -> Objects.equals(subject.getNamespace(), NAMESPACE))
                )
                .toList();

        // then
        assertThat(clusterRoleBindingsOfGarage).isEmpty();

        // Garage writes a `GarageNode` for itself. So the Role in its namespace is enough, and it found the
        // CustomResourceDefinition that it did not install.
        await().atMost(Duration.ofSeconds(AWAIT_SECONDS))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertThat(kubernetesClient.genericKubernetesResources("deuxfleurs.fr/v1", "GarageNode")
                        .inNamespace(NAMESPACE)
                        .list()
                        .getItems()
                ).hasSize(1));
    }

    @Test
    @DisplayName("The Services that the showcase names should answer requests from inside the cluster")
    void garageHelmChart_answersThroughServices() {
        // given
        // The port forward of the other tests goes straight to the Pod, so it also works with a wrong Service port.
        // The image is the one of the init container of the chart, so the cluster has it already.
        var image = kubernetesClient.apps()
                .statefulSets()
                .inNamespace(NAMESPACE)
                .withName(FULLNAME)
                .get()
                .getSpec()
                .getTemplate()
                .getSpec()
                .getInitContainers()
                .getFirst()
                .getImage();

        // Garage answers an S3 request without a signature with an error status. `wget` prints the status line of
        // either answer, and it prints none when the Service has no such port or no Pod behind it.
        var script = """
                wget -q -T 10 -O /dev/null --header "Authorization: Bearer $%s" http://%s:%d/v2/GetClusterHealth \
                    && echo "admin: ok"
                wget -S -T 10 -O /dev/null http://%s:%d/ 2>&1 | grep -o "HTTP/1.1 [0-9]*" | head -n 1 | sed "s/^/s3: /"
                """.formatted(SECRET_KEY_ADMIN_TOKEN, ADMIN_SERVICE_NAME, ADMIN_PORT, FULLNAME, S3_PORT);

        var pod = kubernetesClient.pods()
                .inNamespace(NAMESPACE)
                .resource(new PodBuilder()
                        .withNewMetadata()
                        .withNamespace(NAMESPACE)
                        .withName(REQUEST_POD_NAME)
                        .endMetadata()
                        .withNewSpec()
                        .withRestartPolicy("Never")
                        .addNewContainer()
                        .withName("requests")
                        .withImage(image)
                        .withCommand("sh", "-c", script)
                        .addNewEnv()
                        .withName(SECRET_KEY_ADMIN_TOKEN)
                        .withNewValueFrom()
                        .withNewSecretKeyRef(SECRET_KEY_ADMIN_TOKEN, SECRET_NAME, false)
                        .endValueFrom()
                        .endEnv()
                        .endContainer()
                        .endSpec()
                        .build()
                );

        // when
        pod.create();

        await().atMost(Duration.ofSeconds(AWAIT_SECONDS))
                .pollInterval(Duration.ofMillis(100))
                .until(() -> {
                    var phase = pod.get().getStatus().getPhase();
                    return Objects.equals(phase, "Succeeded") || Objects.equals(phase, "Failed");
                });

        // then
        assertThat(pod.getLog())
                .contains("admin: ok")
                .containsPattern("s3: HTTP/1\\.1 [0-9]{3}");
    }

    /// The number of the container port that a probe names, by its name or by its number. Empty when the container
    /// has no such port: the kubelet then cannot run the probe.
    private static Optional<Integer> containerPort(
            Container container,
            IntOrString probePort
    ) {
        return container.getPorts()
                .stream()
                .filter(port -> probePort.getStrVal() != null
                        ? probePort.getStrVal().equals(port.getName())
                        : Objects.equals(probePort.getIntVal(), port.getContainerPort())
                )
                .map(ContainerPort::getContainerPort)
                .findFirst();
    }

    private String adminEndpoint() {
        return "http://localhost:%d".formatted(Objects.requireNonNull(adminPortForward).getLocalPort());
    }

    private void helm(String... arguments) {
        var helmHome = Objects.requireNonNull(helmHomePath).toAbsolutePath();

        runHelm(
                Map.of(
                        ENV_VAR_KUBECONFIG, Objects.requireNonNull(kubeConfigPath).toAbsolutePath().toString(),
                        "HELM_CACHE_HOME", helmHome.resolve("cache").toString(),
                        "HELM_CONFIG_HOME", helmHome.resolve("config").toString(),
                        "HELM_DATA_HOME", helmHome.resolve("data").toString()
                ),
                arguments
        );
    }

    private static void deleteRecursively(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
