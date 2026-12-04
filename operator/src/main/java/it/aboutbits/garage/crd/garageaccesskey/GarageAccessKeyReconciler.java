package it.aboutbits.garage.crd.garageaccesskey;

import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.javaoperatorsdk.operator.api.config.informer.InformerEventSourceConfiguration;
import io.javaoperatorsdk.operator.api.reconciler.Cleaner;
import io.javaoperatorsdk.operator.api.reconciler.Context;
import io.javaoperatorsdk.operator.api.reconciler.ControllerConfiguration;
import io.javaoperatorsdk.operator.api.reconciler.DeleteControl;
import io.javaoperatorsdk.operator.api.reconciler.EventSourceContext;
import io.javaoperatorsdk.operator.api.reconciler.MaxReconciliationInterval;
import io.javaoperatorsdk.operator.api.reconciler.Reconciler;
import io.javaoperatorsdk.operator.api.reconciler.UpdateControl;
import io.javaoperatorsdk.operator.processing.event.source.EventSource;
import io.javaoperatorsdk.operator.processing.event.source.informer.InformerEventSource;
import io.javaoperatorsdk.operator.processing.event.source.informer.Mappers;
import io.quarkiverse.operatorsdk.annotations.AdditionalRBACRules;
import io.quarkiverse.operatorsdk.annotations.RBACRule;
import it.aboutbits.garage.core.BaseReconciler;
import it.aboutbits.garage.core.CRPhase;
import it.aboutbits.garage.core.KubernetesService;
import it.aboutbits.garage.core.adminapi.AccessKeyInfo;
import it.aboutbits.garage.core.adminapi.AccessKeyPermissions;
import it.aboutbits.garage.core.adminapi.GarageService;
import it.aboutbits.garage.crd.garageclusterconnection.GarageClusterConnection;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/// No reclaim policy: deleting a `GarageAccessKey` always deletes the key on the backend.
@Slf4j
@AdditionalRBACRules({
        @RBACRule(
                apiGroups = {""},
                resources = {"secrets"},
                // No delete: the Secret is garbage-collected through its owner reference.
                verbs = {"get", "list", "watch", "create", "update", "patch"}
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
public class GarageAccessKeyReconciler
        extends BaseReconciler<GarageAccessKey, GarageAccessKeyStatus>
        implements Reconciler<GarageAccessKey>, Cleaner<GarageAccessKey> {
    public static final String SECRET_DATA_ACCESS_KEY_ID = "AWS_ACCESS_KEY_ID";
    public static final String SECRET_DATA_SECRET_ACCESS_KEY = "AWS_SECRET_ACCESS_KEY";

    private final KubernetesService kubernetesService;

    private final KubernetesClient kubernetesClient;
    private final GarageService garageService;

    /// Restricted to the operator's `managed-by` label, so not every Secret in the cluster is cached.
    @Override
    public List<EventSource<?, GarageAccessKey>> prepareEventSources(EventSourceContext<GarageAccessKey> context) {
        var secretEventSource = new InformerEventSource<Secret, GarageAccessKey>(
                InformerEventSourceConfiguration.from(Secret.class, GarageAccessKey.class)
                        .withName("secret")
                        .withLabelSelector("%s=%s".formatted(
                                KubernetesService.LABEL_MANAGED_BY,
                                KubernetesService.LABEL_MANAGED_BY_VALUE
                        ))
                        .withSecondaryToPrimaryMapper(Mappers.fromOwnerReferences(GarageAccessKey.class))
                        .withNamespacesInheritedFromController()
                        .build()
        );

        return List.of(secretEventSource);
    }

    @Override
    public UpdateControl<GarageAccessKey> reconcile(
            GarageAccessKey resource,
            Context<GarageAccessKey> context
    ) {
        var spec = resource.getSpec();
        var status = initializeStatus(resource);

        var namespace = resource.getMetadata().getNamespace();
        var name = resource.getMetadata().getName();

        log.info(
                "Reconciling GarageAccessKey [resource={}/{}, spec.name={}, status.phase={}]",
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
            return reconcileAccessKey(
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
            GarageAccessKey resource,
            Context<GarageAccessKey> context
    ) {
        var spec = resource.getSpec();
        var status = initializeStatus(resource);

        var namespace = resource.getMetadata().getNamespace();
        var name = resource.getMetadata().getName();

        log.info(
                "Deleting GarageAccessKey [resource={}/{}, spec.name={}, status.phase={}]",
                namespace,
                name,
                spec.getName(),
                status.getPhase()
        );

        if (status.getPhase() != CRPhase.DELETING) {
            status.updatePhase(CRPhase.DELETING)
                    .setMessage("Access key deletion in progress");

            context.getClient().resource(resource).patchStatus();

            return DeleteControl.noFinalizerRemoval()
                    .rescheduleAfter(Duration.ofMillis(100));
        }

        // Never reached the backend: delete directly, even if the GarageClusterConnection is missing.
        var accessKeyId = status.getAccessKeyId();

        if (accessKeyId == null) {
            log.info(
                    "The GarageAccessKey never reached the backend, deleting the resource directly [resource={}/{}]",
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
                // Release without backend cleanup, otherwise the namespace deletion hangs forever.
                log.warn(
                        "The namespace is being deleted and the GarageClusterConnection is gone, releasing the GarageAccessKey without deleting the key on the backend [resource={}/{}, accessKeyId={}]",
                        namespace,
                        name,
                        accessKeyId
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
            // By recorded id, never by name: key names are not unique.
            var accessKeyOptional = garageService.getAccessKey(garageClusterConnection, accessKeyId);

            if (accessKeyOptional.isEmpty()) {
                log.info(
                        "The access key no longer exists on the backend, nothing to delete [resource={}/{}, accessKeyId={}]",
                        namespace,
                        name,
                        accessKeyId
                );

                return DeleteControl.defaultDelete();
            }

            garageService.deleteAccessKey(
                    garageClusterConnection,
                    accessKeyId
            );

            return DeleteControl.defaultDelete();
        } catch (RuntimeException e) {
            log.error(
                    "Failed to delete GarageAccessKey [resource=%s/%s, spec.name=%s]".formatted(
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
    protected GarageAccessKeyStatus newStatus() {
        return new GarageAccessKeyStatus();
    }

    private UpdateControl<GarageAccessKey> reconcileAccessKey(
            GarageClusterConnection garageClusterConnection,
            GarageAccessKey resource,
            GarageAccessKeyStatus status
    ) {
        var namespace = resource.getMetadata().getNamespace();
        var name = resource.getMetadata().getName();

        var spec = resource.getSpec();

        var desiredPermissions = new AccessKeyPermissions(spec.isAllowCreateBucket());

        var accessKeyOptional = findManagedAccessKey(
                garageClusterConnection,
                resource,
                status
        );

        var secretName = secretName(resource);

        // Before a key is created or adopted: a created key would have a secret nobody can read,
        // and an adopted key would be recorded, so deleting the refused GarageAccessKey would delete it.
        kubernetesService.requireNoForeignSecret(
                kubernetesClient,
                resource,
                secretName
        );

        AccessKeyInfo accessKey;
        String message;

        if (accessKeyOptional.isEmpty()) {
            log.info(
                    "Creating GarageAccessKey [resource={}/{}, spec.name={}]",
                    namespace,
                    name,
                    spec.getName()
            );

            accessKey = garageService.createAccessKey(
                    garageClusterConnection,
                    spec.getName(),
                    desiredPermissions
            );

            message = "Access key created";
        } else {
            accessKey = accessKeyOptional.get();

            message = null;
        }

        // Recorded before anything can fail: status is patched on errors too, so cleanup finds the key.
        status.setAccessKeyId(accessKey.accessKeyId());

        if (!accessKey.permissions().equals(desiredPermissions)) {
            log.info(
                    "Updating GarageAccessKey permissions [resource={}/{}, spec.name={}]",
                    namespace,
                    name,
                    spec.getName()
            );

            accessKey = garageService.updateAccessKeyPermissions(
                    garageClusterConnection,
                    accessKey.accessKeyId(),
                    desiredPermissions
            );

            message = "Access key permissions updated";
        }

        var secretMessage = reconcileSecret(
                resource,
                accessKey,
                secretName
        );

        status.setSecretName(secretName);

        status.updatePhase(CRPhase.READY)
                .setMessage(secretMessage != null ? secretMessage : message);

        return UpdateControl.patchStatus(resource);
    }

    /// After the first bind the key is addressed by its recorded id; the name is only used to
    /// discover (or adopt) it the first time, or again if the recorded key was deleted.
    private Optional<AccessKeyInfo> findManagedAccessKey(
            GarageClusterConnection garageClusterConnection,
            GarageAccessKey resource,
            GarageAccessKeyStatus status
    ) {
        var recordedAccessKeyId = status.getAccessKeyId();

        if (recordedAccessKeyId != null) {
            var recorded = garageService.getAccessKey(garageClusterConnection, recordedAccessKeyId);

            if (recorded.isPresent()) {
                return recorded;
            }

            log.warn(
                    "The recorded access key no longer exists on the backend, looking it up by name [resource={}/{}, status.accessKeyId={}]",
                    resource.getMetadata().getNamespace(),
                    resource.getMetadata().getName(),
                    recordedAccessKeyId
            );
        }

        var found = garageService.findAccessKey(garageClusterConnection, resource.getSpec().getName());

        found.ifPresent(accessKey -> requireNotManagedElsewhere(resource, accessKey.accessKeyId()));

        return found;
    }

    /// Refuse to adopt a key another `GarageAccessKey` manages: deleting either would delete it for both.
    private void requireNotManagedElsewhere(
            GarageAccessKey resource,
            String accessKeyId
    ) {
        var managedElsewhere = kubernetesClient.resources(GarageAccessKey.class)
                .inAnyNamespace()
                .list()
                .getItems()
                .stream()
                .filter(other -> !Objects.equals(other.getMetadata().getUid(), resource.getMetadata().getUid()))
                .filter(other -> other.getStatus() != null && accessKeyId.equals(other.getStatus().getAccessKeyId()))
                .findFirst();

        if (managedElsewhere.isPresent()) {
            var other = managedElsewhere.get();

            throw new IllegalStateException(
                    "The access key named %s is already managed by GarageAccessKey %s/%s. Use a different spec.name [accessKeyId=%s]".formatted(
                            resource.getSpec().getName(),
                            other.getMetadata().getNamespace(),
                            other.getMetadata().getName(),
                            accessKeyId
                    )
            );
        }
    }

    private @Nullable String reconcileSecret(
            GarageAccessKey resource,
            AccessKeyInfo accessKey,
            String secretName
    ) {
        var secretAccessKey = accessKey.secretAccessKey();

        if (secretAccessKey == null) {
            // The backend did not reveal the secret (Garage always does, so this is a real error).
            throw new IllegalStateException(
                    "The backend did not return the secret access key, so the Secret cannot be written [accessKeyId=%s]".formatted(
                            accessKey.accessKeyId()
                    )
            );
        }

        var changed = kubernetesService.upsertOwnedSecret(
                kubernetesClient,
                resource,
                secretName,
                Map.of(
                        SECRET_DATA_ACCESS_KEY_ID, accessKey.accessKeyId(),
                        SECRET_DATA_SECRET_ACCESS_KEY, secretAccessKey
                )
        );

        if (!changed) {
            return null;
        }

        log.info(
                "Wrote GarageAccessKey credentials [resource={}/{}, secretName={}]",
                resource.getMetadata().getNamespace(),
                resource.getMetadata().getName(),
                secretName
        );

        return "Credentials written to Secret %s".formatted(secretName);
    }

    private static String secretName(GarageAccessKey resource) {
        var secretName = resource.getSpec().getSecretName();

        return secretName == null
                ? resource.getMetadata().getName()
                : secretName;
    }
}
