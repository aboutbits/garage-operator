package it.aboutbits.garage.helm;

import io.fabric8.kubernetes.api.model.ContainerPort;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.LocalPortForward;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.common.process.ProcessBuilder;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static it.aboutbits.garage._support.testdata.base.TestUtil.ENV_VAR_KUBECONFIG;
import static it.aboutbits.garage._support.testdata.base.TestUtil.awaitPhase;
import static it.aboutbits.garage._support.testdata.base.TestUtil.createTempKubeConfig;
import static it.aboutbits.garage.core.KubernetesService.SECRET_TYPE_OPAQUE;
import static org.assertj.core.api.Assertions.assertThat;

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
    /// Relative to the `operator` project directory, the working directory of the tests.
    private static final Path VALUES_PATH = Paths.get("..", "docs", "examples", "garage-values.yaml");

    private static final String NAMESPACE = "garage-helm-chart-test";
    private static final String RELEASE_NAME = "garage";
    /// The names that `docs/examples/garage-values.yaml` uses.
    private static final String SECRET_NAME = "garage-secrets";
    private static final String SECRET_KEY_RPC_SECRET = "rpcSecret";
    private static final String SECRET_KEY_ADMIN_TOKEN = "GARAGE_ADMIN_TOKEN";
    /// `<fullname>-admin`, which the chart creates with `service.admin.enabled`.
    private static final String ADMIN_SERVICE_NAME = RELEASE_NAME + "-admin";
    private static final int ADMIN_PORT = 3903;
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
    void uninstallGarage() throws Exception {
        // Every step runs even when an earlier one fails: the Dev Services cluster is shared with the other tests.
        var steps = List.<TeardownStep>of(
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
                // Also removes the PersistentVolumeClaims, which outlive the release.
                () -> kubernetesClient.namespaces().withName(NAMESPACE).delete()
        );

        // The first failure is the one to report: a later one is often its consequence.
        Throwable failure = null;

        for (var step : steps) {
            try {
                step.run();
            } catch (Exception | AssertionError e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }

        if (failure instanceof Exception exception) {
            throw exception;
        }
        if (failure instanceof AssertionError assertionError) {
            throw assertionError;
        }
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
    @DisplayName("The probes of the documented values should match what the Garage Helm chart deploys")
    void garageHelmChart_matchesProbesOfValues() throws IOException, InterruptedException {
        // given
        // `helm install --wait` covers only the readiness probe, and the test is over before the liveness probe
        // would restart the Pod. So check what the probes of `docs/examples/garage-values.yaml` rely on.
        var containerPortNames = kubernetesClient.apps()
                .statefulSets()
                .inNamespace(NAMESPACE)
                .withName(RELEASE_NAME)
                .get()
                .getSpec()
                .getTemplate()
                .getSpec()
                .getContainers()
                .getFirst()
                .getPorts()
                .stream()
                .map(ContainerPort::getName)
                .toList();

        // when
        // The liveness probe: no token, as the kubelet sends none.
        HttpResponse<Void> response;
        try (var httpClient = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build()) {
            response = httpClient.send(
                    HttpRequest.newBuilder(URI.create(adminEndpoint() + "/metrics"))
                            .timeout(HTTP_TIMEOUT)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.discarding()
            );
        }

        // then
        assertThat(containerPortNames).contains("admin", "s3-api");
        assertThat(response.statusCode()).isEqualTo(200);
    }

    private String adminEndpoint() {
        return "http://localhost:%d".formatted(Objects.requireNonNull(adminPortForward).getLocalPort());
    }

    private void helm(String... arguments) {
        var command = new ArrayList<String>();

        command.add("helm");
        command.addAll(List.of(arguments));

        var helmHome = Objects.requireNonNull(helmHomePath).toAbsolutePath();

        var holder = new Object() {
            int exitCode;
        };
        var output = new StringBuilder();

        ProcessBuilder.newBuilder(command.getFirst(), command.subList(1, command.size()))
                .environment(Map.of(
                        ENV_VAR_KUBECONFIG, Objects.requireNonNull(kubeConfigPath).toAbsolutePath().toString(),
                        "HELM_CACHE_HOME", helmHome.resolve("cache").toString(),
                        "HELM_CONFIG_HOME", helmHome.resolve("config").toString(),
                        "HELM_DATA_HOME", helmHome.resolve("data").toString()
                ))
                .exitCodeChecker(ec -> {
                    holder.exitCode = ec;
                    return true;
                })
                .error().redirect()
                .output()
                .consumeLinesWith(65536, line -> output.append(line).append(System.lineSeparator()))
                .run();

        assertThat(holder.exitCode)
                .withFailMessage("helm %s failed with output:%n%s", String.join(" ", arguments), output)
                .isZero();
    }

    @FunctionalInterface
    private interface TeardownStep {
        void run() throws Exception;
    }

    private static void deleteRecursively(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
