package it.aboutbits.garage.crd.garagebucket;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.javaoperatorsdk.operator.api.reconciler.Cleaner;
import io.javaoperatorsdk.operator.api.reconciler.Context;
import io.javaoperatorsdk.operator.api.reconciler.ControllerConfiguration;
import io.javaoperatorsdk.operator.api.reconciler.DeleteControl;
import io.javaoperatorsdk.operator.api.reconciler.MaxReconciliationInterval;
import io.javaoperatorsdk.operator.api.reconciler.Reconciler;
import io.javaoperatorsdk.operator.api.reconciler.UpdateControl;
import io.quarkiverse.operatorsdk.annotations.AdditionalRBACRules;
import io.quarkiverse.operatorsdk.annotations.RBACRule;
import it.aboutbits.garage.core.BaseReconciler;
import it.aboutbits.garage.core.CRPhase;
import it.aboutbits.garage.core.ReclaimPolicy;
import it.aboutbits.garage.core.adminapi.BucketInfo;
import it.aboutbits.garage.core.adminapi.BucketNotEmptyException;
import it.aboutbits.garage.core.adminapi.GarageService;
import it.aboutbits.garage.crd.garageclusterconnection.GarageClusterConnection;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NullMarked;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Slf4j
@AdditionalRBACRules({
        @RBACRule(
                apiGroups = {""},
                resources = {"secrets"},
                verbs = {"get", "list", "watch"}
        ),
        @RBACRule(
                apiGroups = {""},
                resources = {"namespaces"},
                verbs = {"get"}
        )
})
@ControllerConfiguration(
        maxReconciliationInterval = @MaxReconciliationInterval(
                interval = BaseReconciler.RESYNC_INTERVAL_MINUTES,
                timeUnit = TimeUnit.MINUTES
        )
)
@RequiredArgsConstructor
@NullMarked
public class GarageBucketReconciler
        extends BaseReconciler<GarageBucket, GarageBucketStatus>
        implements Reconciler<GarageBucket>, Cleaner<GarageBucket> {
    private final GarageBucketService bucketService;

    private final KubernetesClient kubernetesClient;
    private final GarageService garageService;

    @Override
    public UpdateControl<GarageBucket> reconcile(
            GarageBucket resource,
            Context<GarageBucket> context
    ) {
        var spec = resource.getSpec();
        var status = initializeStatus(resource);

        var namespace = resource.getMetadata().getNamespace();
        var name = resource.getMetadata().getName();

        log.info(
                "Reconciling GarageBucket [resource={}/{}, spec.name={}, status.phase={}]",
                namespace,
                name,
                spec.getName(),
                status.getPhase()
        );

        var connectionRef = spec.getConnectionRef();

        var garageClusterConnectionOptional = getReferencedGarageClusterConnection(
                kubernetesClient,
                resource,
                connectionRef
        );

        if (garageClusterConnectionOptional.isEmpty()) {
            status.updatePhase(CRPhase.PENDING)
                    .setMessage("The specified GarageClusterConnection does not exist or is not ready yet [spec.connectionRef=%s/%s]".formatted(
                            getResourceNamespaceOrOwn(resource, connectionRef.getNamespace()),
                            connectionRef.getName()
                    ));

            return UpdateControl.patchStatus(resource)
                    .rescheduleAfter(RETRY);
        }

        var garageClusterConnection = garageClusterConnectionOptional.get();

        try {
            return reconcileBucket(
                    garageClusterConnection,
                    resource,
                    status
            );
        } catch (RuntimeException e) {
            return handleError(
                    resource,
                    status,
                    e
            );
        }
    }

    @Override
    public DeleteControl cleanup(
            GarageBucket resource,
            Context<GarageBucket> context
    ) {
        var spec = resource.getSpec();
        var status = initializeStatus(resource);

        var namespace = resource.getMetadata().getNamespace();
        var name = resource.getMetadata().getName();

        log.info(
                "Cleaning up GarageBucket [resource={}/{}, spec.name={}, spec.reclaimPolicy={}, status.phase={}]",
                namespace,
                name,
                spec.getName(),
                spec.getReclaimPolicy().toValue(),
                status.getPhase()
        );

        if (status.getPhase() != CRPhase.DELETING) {
            status.updatePhase(CRPhase.DELETING);

            if (spec.getReclaimPolicy() == ReclaimPolicy.DELETE) {
                status.setMessage("Bucket deletion in progress");
            }

            context.getClient().resource(resource).patchStatus();

            return DeleteControl.noFinalizerRemoval()
                    .rescheduleAfter(Duration.ofMillis(100));
        }

        if (spec.getReclaimPolicy() == ReclaimPolicy.RETAIN) {
            return DeleteControl.defaultDelete();
        }

        // Never reached the backend: delete directly, even if the GarageClusterConnection is missing.
        var bucketId = status.getBucketId();

        if (bucketId == null) {
            log.info(
                    "The GarageBucket never reached the backend, deleting the resource directly [resource={}/{}]",
                    namespace,
                    name
            );

            return DeleteControl.defaultDelete();
        }

        var connectionRef = spec.getConnectionRef();

        var garageClusterConnectionOptional = getReferencedGarageClusterConnection(
                kubernetesClient,
                resource,
                connectionRef
        );

        if (garageClusterConnectionOptional.isEmpty()) {
            if (isNamespaceTerminating(kubernetesClient, resource)) {
                // Release without backend cleanup (no data is lost), otherwise the namespace deletion hangs.
                log.warn(
                        "The namespace is being deleted and the GarageClusterConnection is gone, releasing the GarageBucket without deleting the bucket on the backend [resource={}/{}, bucketId={}]",
                        namespace,
                        name,
                        bucketId
                );

                return DeleteControl.defaultDelete();
            }

            return failCleanup(
                    resource,
                    status,
                    context,
                    "The specified GarageClusterConnection no longer exists or is not ready yet [spec.connectionRef=%s/%s]".formatted(
                            getResourceNamespaceOrOwn(resource, connectionRef.getNamespace()),
                            connectionRef.getName()
                    )
            );
        }

        var garageClusterConnection = garageClusterConnectionOptional.get();

        try {
            // By recorded id, never by name: the name may now belong to another bucket.
            var bucketOptional = garageService.getBucket(garageClusterConnection, bucketId);

            if (bucketOptional.isEmpty()) {
                log.info(
                        "The bucket no longer exists on the backend, nothing to delete [resource={}/{}, bucketId={}]",
                        namespace,
                        name,
                        bucketId
                );

                return DeleteControl.defaultDelete();
            }

            garageService.deleteBucket(
                    garageClusterConnection,
                    bucketId
            );

            return DeleteControl.defaultDelete();
        } catch (BucketNotEmptyException _) {
            // Keep the finalizer with a visible message on purpose: emptying the bucket must be a decision.
            log.error(
                    "Refusing to delete a GarageBucket that still holds objects [resource={}/{}, spec.name={}]",
                    namespace,
                    name,
                    spec.getName()
            );

            return failCleanup(
                    resource,
                    status,
                    context,
                    "Deletion failed: the bucket still holds objects. Empty it, or set reclaimPolicy to Retain to release the resource without deleting it."
            );
        } catch (RuntimeException e) {
            log.error(
                    "Failed to delete GarageBucket [resource=%s/%s, spec.name=%s]".formatted(
                            namespace,
                            name,
                            spec.getName()
                    ),
                    e
            );

            return failCleanup(
                    resource,
                    status,
                    context,
                    "Deletion failed: %s".formatted(e.getMessage())
            );
        }
    }

    @Override
    protected GarageBucketStatus newStatus() {
        return new GarageBucketStatus();
    }

    private UpdateControl<GarageBucket> reconcileBucket(
            GarageClusterConnection garageClusterConnection,
            GarageBucket resource,
            GarageBucketStatus status
    ) {
        var namespace = resource.getMetadata().getNamespace();
        var name = resource.getMetadata().getName();

        var spec = resource.getSpec();

        var desiredQuotas = bucketService.desiredQuotas(spec.getQuotas());

        var bucketOptional = findManagedBucket(
                garageClusterConnection,
                resource,
                status
        );

        BucketInfo bucket;
        String message;

        if (bucketOptional.isEmpty()) {
            log.info(
                    "Creating GarageBucket [resource={}/{}, spec.name={}]",
                    namespace,
                    name,
                    spec.getName()
            );

            bucket = garageService.createBucket(garageClusterConnection, spec.getName());

            // Recorded before the quotas can fail: status is patched on errors too, so cleanup finds the bucket.
            status.setBucketId(bucket.id());

            if (!desiredQuotas.isEmpty()) {
                bucket = garageService.updateBucketQuotas(
                        garageClusterConnection,
                        bucket.id(),
                        desiredQuotas
                );
            }

            message = "Bucket created";
        } else {
            bucket = bucketOptional.get();

            status.setBucketId(bucket.id());

            if (bucket.quotas().equals(desiredQuotas)) {
                log.info(
                        "Bucket up-to-date [resource={}/{}, spec.name={}]",
                        namespace,
                        name,
                        spec.getName()
                );

                message = null;
            } else {
                log.info(
                        "Updating GarageBucket quotas [resource={}/{}, spec.name={}]",
                        namespace,
                        name,
                        spec.getName()
                );

                bucket = garageService.updateBucketQuotas(
                        garageClusterConnection,
                        bucket.id(),
                        desiredQuotas
                );

                message = "Bucket quotas updated";
            }
        }

        status.setObjects(bucket.objects())
                .setBytes(bucket.bytes());

        status.updatePhase(CRPhase.READY)
                .setMessage(message);

        return UpdateControl.patchStatus(resource);
    }

    /// After the first bind the bucket is addressed by its recorded id; the name is only used to
    /// discover (or adopt) it the first time, or again if the recorded bucket was deleted.
    private Optional<BucketInfo> findManagedBucket(
            GarageClusterConnection garageClusterConnection,
            GarageBucket resource,
            GarageBucketStatus status
    ) {
        var recordedBucketId = status.getBucketId();

        if (recordedBucketId != null) {
            var recorded = garageService.getBucket(garageClusterConnection, recordedBucketId);

            if (recorded.isPresent()) {
                return recorded;
            }

            log.warn(
                    "The recorded bucket no longer exists on the backend, looking it up by name [resource={}/{}, status.bucketId={}]",
                    resource.getMetadata().getNamespace(),
                    resource.getMetadata().getName(),
                    recordedBucketId
            );
        }

        var found = garageService.findBucket(garageClusterConnection, resource.getSpec().getName());

        found.ifPresent(bucket -> requireNotManagedElsewhere(resource, bucket.id()));

        return found;
    }

    /// Refuse to adopt a bucket another `GarageBucket` manages: they would fight over quotas and deletion.
    private void requireNotManagedElsewhere(
            GarageBucket resource,
            String bucketId
    ) {
        var managedElsewhere = kubernetesClient.resources(GarageBucket.class)
                .inAnyNamespace()
                .list()
                .getItems()
                .stream()
                .filter(other -> !Objects.equals(other.getMetadata().getUid(), resource.getMetadata().getUid()))
                .filter(other -> other.getStatus() != null && bucketId.equals(other.getStatus().getBucketId()))
                .findFirst();

        if (managedElsewhere.isPresent()) {
            var other = managedElsewhere.get();

            throw new IllegalStateException(
                    "The bucket named %s is already managed by GarageBucket %s/%s. Use a different spec.name [bucketId=%s]".formatted(
                            resource.getSpec().getName(),
                            other.getMetadata().getNamespace(),
                            other.getMetadata().getName(),
                            bucketId
                    )
            );
        }
    }
}
