package it.aboutbits.garage._support.testdata.base;

import io.fabric8.kubernetes.api.model.ConfigBuilder;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.client.CustomResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.smallrye.common.process.ProcessBuilder;
import it.aboutbits.garage.core.CRPhase;
import it.aboutbits.garage.core.CRStatus;
import it.aboutbits.garage.crd.garageaccesskey.GarageAccessKey;
import it.aboutbits.garage.crd.garagebucket.GarageBucket;
import it.aboutbits.garage.crd.garagebucketaccess.GarageBucketAccess;
import it.aboutbits.garage.crd.garagecluster.GarageCluster;
import it.aboutbits.garage.crd.garageclusterconnection.GarageClusterConnection;
import org.jspecify.annotations.NullMarked;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@NullMarked
public final class TestUtil {
    public static final long AWAIT_SECONDS = 60;

    public static final String ENV_VAR_KUBECONFIG = "KUBECONFIG";

    public static void resetEnvironment(KubernetesClient kubernetesClient) {
        // Reverse Dependency Deletion
        deleteResource(kubernetesClient, GarageBucketAccess.class);
        deleteResource(kubernetesClient, GarageAccessKey.class);
        deleteResource(kubernetesClient, GarageBucket.class);
        deleteResource(kubernetesClient, GarageClusterConnection.class);
        deleteResource(kubernetesClient, GarageCluster.class);
    }

    public static void deleteResource(
            KubernetesClient kubernetesClient,
            Class<? extends HasMetadata> resourceClass
    ) {
        // Async call to the Kubernetes API Server that triggers the Operator Controllers
        kubernetesClient.resources(resourceClass).delete();

        // Wait for the Operator Controller to finish the CR cleanup
        await().atMost(Duration.ofSeconds(5))
                .pollInterval(Duration.ofMillis(100))
                .until(() -> kubernetesClient.resources(resourceClass).list().getItems().isEmpty());
    }

    /// Waits for the phase at the current generation, so that a phase from before an edit does not count.
    @SuppressWarnings("unchecked")
    public static <R extends CustomResource<?, ? extends CRStatus>> R awaitPhase(
            KubernetesClient kubernetesClient,
            R resource,
            CRPhase expectedPhase
    ) {
        //noinspection ConstantConditions
        return kubernetesClient.resources((Class<R>) resource.getClass())
                .inNamespace(resource.getMetadata().getNamespace())
                .withName(resource.getMetadata().getName())
                .waitUntilCondition(
                        item -> item != null
                                && item.getStatus() != null
                                && item.getStatus().getObservedGeneration() == item.getMetadata().getGeneration()
                                && item.getStatus().getPhase() == expectedPhase,
                        AWAIT_SECONDS,
                        TimeUnit.SECONDS
                );
    }

    /// Writes a kubeconfig for the cluster of the given client, so that a CLI such as `helm` uses the same
    /// Kubernetes cluster as the test (e.g., provided by Dev Services). The caller deletes the file.
    public static Path createTempKubeConfig(
            KubernetesClient kubernetesClient,
            String filePrefix
    ) throws IOException {
        var clientConfig = kubernetesClient.getConfiguration();

        var kubeConfig = new ConfigBuilder()
                .addNewCluster()
                .withName("dev-cluster")
                .withNewCluster()
                .withServer(clientConfig.getMasterUrl())
                .withCertificateAuthorityData(clientConfig.getCaCertData())
                .endCluster()
                .endCluster()
                .addNewUser()
                .withName("dev-user")
                .withNewUser()
                .withClientCertificateData(clientConfig.getClientCertData())
                .withClientKeyData(clientConfig.getClientKeyData())
                .endUser()
                .endUser()
                .addNewContext()
                .withName("dev-context")
                .withNewContext()
                .withCluster("dev-cluster")
                .withUser("dev-user")
                .withNamespace(clientConfig.getNamespace())
                .endContext()
                .endContext()
                .withCurrentContext("dev-context")
                .build();

        var path = Files.createTempFile(filePrefix, ".yaml");

        Files.writeString(path, Serialization.asYaml(kubeConfig));

        return path;
    }

    /// Runs `helm` with the given arguments and fails when it does not exit with 0. Returns the standard output
    /// only, so that a warning on the error output does not end up in a rendered manifest.
    public static String runHelm(
            Map<String, String> environment,
            String... arguments
    ) {
        var holder = new Object() {
            int exitCode;
        };
        var output = new StringBuilder();
        var errorOutput = new StringBuilder();

        var builder = ProcessBuilder.newBuilder("helm", arguments);
        if (!environment.isEmpty()) {
            builder.environment(environment);
        }

        builder.exitCodeChecker(ec -> {
                    holder.exitCode = ec;
                    return true;
                })
                .error()
                .consumeLinesWith(8192, line -> errorOutput.append(line).append(System.lineSeparator()))
                .output()
                .consumeLinesWith(65536, line -> output.append(line).append(System.lineSeparator()))
                .run();

        assertThat(holder.exitCode)
                .withFailMessage(
                        "helm %s failed with exit code %d:%n%s%n%s",
                        String.join(" ", arguments),
                        holder.exitCode,
                        errorOutput,
                        output
                )
                .isZero();

        return output.toString();
    }

    private TestUtil() {
    }
}
