package it.aboutbits.garage._support.testdata.base;

import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.client.CustomResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import it.aboutbits.garage.core.CRPhase;
import it.aboutbits.garage.core.CRStatus;
import it.aboutbits.garage.crd.garageaccesskey.GarageAccessKey;
import it.aboutbits.garage.crd.garagebucket.GarageBucket;
import it.aboutbits.garage.crd.garagebucketaccess.GarageBucketAccess;
import it.aboutbits.garage.crd.garagecluster.GarageCluster;
import it.aboutbits.garage.crd.garageclusterconnection.GarageClusterConnection;
import org.jspecify.annotations.NullMarked;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;

@NullMarked
public final class TestUtil {
    public static final long AWAIT_SECONDS = 60;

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

    private TestUtil() {
    }
}
