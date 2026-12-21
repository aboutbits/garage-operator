package it.aboutbits.garage.helm;

import io.fabric8.kubernetes.api.model.ConfigBuilder;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.LocalObjectReference;
import io.fabric8.kubernetes.api.model.ServiceAccount;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.JSONSchemaProps;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.rbac.ClusterRoleBinding;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.api.model.rbac.Subject;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.common.process.ProcessBuilder;
import it.aboutbits.garage.core.Constants;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// See https://github.com/quarkiverse/quarkus-operator-sdk/blob/7.7.4/samples/exposedapp/src/test/java/io/halkyon/HelmDeploymentE2EIT.java
@Slf4j
@QuarkusTest
@NullMarked
class HelmTest {
    private static final String ENV_VAR_KUBECONFIG = "KUBECONFIG";

    /// The Pod and Container list fields that the chart exposes as free-form Helm values.
    private static final List<String> LIST_VALUES = List.of(
            "imagePullSecrets",
            "volumes",
            "volumeMounts"
    );

    /// Singular name (used for the reconciler's role binding) to plural name (used for the CRD
    /// file). Spelled out rather than derived, because `garagebucketaccess` → `garagebucketaccesses` is not a
    /// plain `+ "s"`.
    private static final Map<String, String> CRD_NAMES = Map.of(
            "garageaccesskey", "garageaccesskeys",
            "garagebucket", "garagebuckets",
            "garagebucketaccess", "garagebucketaccesses",
            "garagecluster", "garageclusters",
            "garageclusterconnection", "garageclusterconnections"
    );

    private static final String RELEASE_NAMESPACE = "garage-operator-system";
    /// The arguments of `helm install` and `helm upgrade` for a cluster in which the test-mode operator already applied
    /// the CRDs.
    private static final String[] CRDS_DISABLED = {"--set", "crds.enabled=false"};
    /// The annotations with which Helm marks a resource as part of a release.
    private static final List<String> HELM_OWNERSHIP_ANNOTATIONS = List.of(
            "meta.helm.sh/release-name",
            "meta.helm.sh/release-namespace"
    );
    /// The annotations that `HelmKeepCRDPostProcessor` adds to each CRD.
    private static final Map<String, String> CRD_ANNOTATIONS = Map.of(
            "helm.sh/resource-policy", "keep",
            "argocd.argoproj.io/sync-options", "Prune=false",
            "argocd.argoproj.io/compare-options", "IgnoreExtraneous"
    );

    private final String chartName;
    /// Dekorate uses this value for the Deployment name and for the container name.
    private final String kubernetesName;
    private final String rootValuesAlias;
    /// Without a cluster, `helm template` checks `kubeVersion` against the Kubernetes version that Helm was built
    /// with, which is older than 1.34 up to Helm 3.18. Render for the version of the Dev Services cluster instead.
    private final String kubeVersion;
    private final KubernetesClient kubernetesClient;

    HelmTest(
            KubernetesClient kubernetesClient,
            @ConfigProperty(name = "quarkus.helm.name") String chartName,
            @ConfigProperty(name = "quarkus.kubernetes.name") String kubernetesName,
            @ConfigProperty(name = "quarkus.helm.values-root-alias", defaultValue = "app") String rootValuesAlias,
            @ConfigProperty(name = "quarkus.kubernetes-client.devservices.api-version") String kubeVersion
    ) {
        this.kubernetesClient = kubernetesClient;
        this.chartName = chartName;
        this.kubernetesName = kubernetesName;
        this.rootValuesAlias = rootValuesAlias;
        this.kubeVersion = kubeVersion;
    }

    @Test
    @DisplayName("When the Helm chart is installed, the operator deployment should be created")
    void helmInstall_createsDeployment() throws IOException {
        // given
        var chartPath = chartPath();

        assertThat(chartPath)
                .withFailMessage("Helm chart not found at %s. Ensure that the chart is generated before running this test.", chartPath)
                .exists();

        var serialization = kubernetesClient.getKubernetesSerialization();

        // 1. Verify files exist and contain expected data
        // ./Chart.yaml
        var chartMetadata = serialization.unmarshal(
                Files.newInputStream(chartPath.resolve("Chart.yaml")),
                new TypeReference<Map<String, Object>>() {
                }
        );

        assertThat(chartMetadata.get("name")).isEqualTo(chartName);
        assertThat(chartMetadata.get("kubeVersion")).isEqualTo(">=1.34.0-0");

        // ./values.yaml
        var values = serialization.unmarshal(
                Files.newInputStream(chartPath.resolve("values.yaml")),
                new TypeReference<Map<String, Object>>() {
                }
        );

        assertThat(values).containsKey(rootValuesAlias);

        // `crds.enabled` installs and upgrades the CRDs, see `templates/crds.yaml`.
        // It is at the top level, not under the operator values: it is about the chart, not the Deployment.
        assertThat(values.get("crds")).isEqualTo(Map.of("enabled", true));

        // Safe: Jackson reads the nested YAML mapping of the chart values as a Map<String, Object>
        @SuppressWarnings("unchecked")
        var appValues = (Map<String, Object>) values.get(rootValuesAlias);

        Objects.requireNonNull(appValues, "appValues should not be null");
        assertThat(appValues.get("image")).isNotNull();

        // The list values must default to a real empty list.
        // `operator/src/main/helm/values.yaml` provides these defaults.
        for (var listValue : LIST_VALUES) {
            assertThat(appValues.get(listValue))
                    .withFailMessage("app.%s should default to an empty list, but was %s", listValue, appValues.get(listValue))
                    .isEqualTo(List.of());
        }

        assertThat(chartPath.resolve("LICENSE")).exists();
        assertThat(chartPath.resolve("README.md")).exists();
        assertThat(chartPath.resolve("values.schema.json")).exists();

        // ./values.schema.json
        // The type must be declared for every list value, otherwise the generated schema
        // falls back to `string` and `helm install` rejects a list.
        var valuesSchema = serialization.unmarshal(
                Files.newInputStream(chartPath.resolve("values.schema.json")),
                JsonNode.class
        );

        for (var listValue : LIST_VALUES) {
            var schemaProperty = valuesSchema.at("/properties/%s/properties/%s".formatted(
                    rootValuesAlias,
                    listValue
            ));

            assertThat(schemaProperty.path("type").asString())
                    .withFailMessage("app.%s should be typed as an array in values.schema.json", listValue)
                    .isEqualTo("array");

            // These values have no `quarkus.helm.values` entry, so the description has to come from the schema.
            assertThat(schemaProperty.path("description").asString())
                    .withFailMessage("app.%s should have a description in values.schema.json", listValue)
                    .isNotBlank();
        }

        var crdsEnabledSchemaProperty = valuesSchema.at("/properties/crds/properties/enabled");

        assertThat(crdsEnabledSchemaProperty.path("type").asString()).isEqualTo("boolean");
        assertThat(crdsEnabledSchemaProperty.path("description").asString()).isNotBlank();

        // ./files/crds/
        // Helm installs `crds/` only on the first install and never upgrades it.
        // The Gradle task `helmChart` moves the CRDs to `files/crds/`, and `templates/crds.yaml` installs them.
        assertThat(chartPath.resolve("crds")).doesNotExist();

        for (var crdPlural : CRD_NAMES.values()) {
            var crdPath = chartPath.resolve("files/crds/%s-v1.yml".formatted(crdFullName(crdPlural)));

            assertThat(crdPath).exists();

            // The README promises that `kubectl get garage` lists every kind.
            var crd = serialization.unmarshal(
                    Files.newInputStream(crdPath),
                    CustomResourceDefinition.class
            );

            assertThat(crd.getSpec().getNames().getCategories())
                    .withFailMessage("%s should be in the category %s", crdPlural, Constants.CRD_CATEGORY)
                    .containsExactly(Constants.CRD_CATEGORY);
        }

        // ./templates/
        assertThat(chartPath.resolve("templates/crds.yaml")).exists();
        assertThat(chartPath.resolve("templates/clusterrole.yaml")).exists();
        assertThat(chartPath.resolve("templates/deployment.yaml")).exists();
        assertThat(chartPath.resolve("templates/rolebinding.yaml")).exists();
        assertThat(chartPath.resolve("templates/service.yaml")).exists();
        assertThat(chartPath.resolve("templates/serviceaccount.yaml")).exists();
        // `quarkus.operator-sdk.crd.validate: false`: its ClusterRole has a fixed name that another QOSDK chart also uses.
        assertThat(chartPath.resolve("templates/validating-clusterrolebinding.yaml")).doesNotExist();
        assertThat(chartPath.resolve("templates/clusterrole.yaml"))
                .content()
                .doesNotContain("josdk-crd-validating-cluster-role");

        // The indent of each expression has to match the depth of its field in the Deployment.
        // A wrong `nindent` produces invalid YAML as soon as a user sets the value.
        assertThat(chartPath.resolve("templates/deployment.yaml"))
                .content()
                .contains("imagePullSecrets: {{- toYaml (.Values.app.imagePullSecrets | default list) | nindent 8 }}")
                .contains("volumes: {{- toYaml (.Values.app.volumes | default list) | nindent 8 }}")
                .contains("volumeMounts: {{- toYaml (.Values.app.volumeMounts | default list) | nindent 12 }}");

        for (var crdName : CRD_NAMES.keySet()) {
            assertThat(chartPath.resolve("templates/%sreconciler-crd-role-binding.yaml".formatted(
                    crdName
            ))).exists();
        }

        // 2. Prepare a temporary KubeConfig for the 'helm' CLI
        // This ensures 'helm' uses the same Kubernetes cluster as the test environment (e.g., provided by DevServices).
        var kubeConfigPath = createTempKubeConfig();
        var kubeConfigEnv = Map.of(ENV_VAR_KUBECONFIG, kubeConfigPath.toAbsolutePath().toString());

        try {
            // 3. Install the Helm chart using 'helm install'
            var releaseName = "helm-install-test-" + System.nanoTime();

            // The test-mode operator already applied the CRDs with the field manager `fabric8-kubernetes-client`.
            // Those CRDs have no Helm ownership metadata, so Helm 3 and Helm 4 refuse to install them as release
            // resources. Helm 4 also applies resources with server-side apply, which conflicts with that field manager
            // on `.spec.versions`.
            // `helmTemplate_rendersCrdsWithKeepPolicy` checks the CRDs of the chart instead.
            var installResult = runHelm(
                    kubeConfigEnv,
                    "install", releaseName, chartArchivePath().toAbsolutePath().toString(),
                    CRDS_DISABLED[0], CRDS_DISABLED[1],
                    "--set", rootValuesAlias + ".image=garage-operator:test"
            );

            assertThat(installResult.exitCode())
                    .withFailMessage("Helm install failed with output:%n%s", installResult.output())
                    .isZero();

            // The chart's own `NOTES.txt` replaces the generic one of quarkus-helm.
            assertThat(installResult.output())
                    .contains("The AboutBits Garage Operator")
                    .contains("crds.enabled is false");

            try {
                // 4. Verify that the deployment is created in Kubernetes
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                    var deployment = kubernetesClient.apps().deployments().withName(chartName).get();

                    assertThat(deployment).isNotNull();

                    // Helm sets labels based on the release name
                    assertThat(deployment.getMetadata())
                            .isNotNull()
                            .satisfies(metadata -> assertThat(metadata.getLabels())
                                    .containsAllEntriesOf(Map.of(
                                            "app.kubernetes.io/name", releaseName,
                                            "app.kubernetes.io/managed-by", "Helm"
                                    ))
                            );

                    assertThat(deployment.getSpec())
                            .isNotNull()
                            .satisfies(spec -> {
                                var podSpec = spec.getTemplate().getSpec();

                                assertThat(podSpec.getImagePullSecrets()).isEmpty();
                                assertThat(podSpec.getVolumes()).isEmpty();

                                // The baseline `kubernetes.yml` names the container, so Dekorate must
                                // not add a second one.
                                assertThat(podSpec.getContainers())
                                        .singleElement()
                                        .satisfies(container -> {
                                            assertThat(container.getName()).isEqualTo(kubernetesName);
                                            assertThat(container.getVolumeMounts()).isEmpty();
                                        });
                            });

                    var selector = deployment.getSpec().getSelector();

                    var pods = kubernetesClient.pods()
                            .withLabelSelector(selector)
                            .list()
                            .getItems();

                    assertThat(pods).isNotEmpty();
                });
            } finally {
                // 5. Cleanup the created resources using 'helm uninstall'
                var uninstallResult = runHelm(kubeConfigEnv, "uninstall", releaseName);

                assertThat(uninstallResult.exitCode())
                        .withFailMessage("Helm uninstall failed with output:%n%s", uninstallResult.output())
                        .isZero();
            }
        } finally {
            Files.deleteIfExists(kubeConfigPath);
        }
    }

    @Test
    @DisplayName("When the chart is rendered with volumes, the deployment should mount them")
    void helmTemplate_rendersVolumes() throws IOException {
        // given
        var valuesPath = createTempValuesWithVolumes();

        try {
            // when
            var deployment = renderDeployment(
                    "volumes-render-test",
                    "--values", valuesPath.toAbsolutePath().toString()
            );

            // then
            // The baseline `kubernetes.yml` must name the Deployment `quarkus.kubernetes.name`.
            // Dekorate keeps a different name as a second Deployment.
            assertThat(deployment.getMetadata().getName()).isEqualTo(kubernetesName);

            // Without leader election, a rolling update would run two operators side by side.
            assertThat(deployment.getSpec().getStrategy().getType()).isEqualTo("Recreate");

            var podSpec = deployment.getSpec().getTemplate().getSpec();

            // The `restricted` Pod Security Standard.
            assertThat(podSpec.getSecurityContext().getRunAsNonRoot()).isTrue();
            assertThat(podSpec.getSecurityContext().getSeccompProfile().getType()).isEqualTo("RuntimeDefault");
            assertThat(podSpec.getContainers())
                    .singleElement()
                    .satisfies(container -> {
                        assertThat(container.getSecurityContext().getAllowPrivilegeEscalation()).isFalse();
                        assertThat(container.getSecurityContext().getCapabilities().getDrop()).containsExactly("ALL");
                    });

            assertThat(podSpec.getVolumes())
                    .extracting(Volume::getName)
                    .containsExactly("db-credentials", "aws-secrets");

            // A Secrets Store CSI volume is a typical extra volume.
            assertThat(podSpec.getVolumes())
                    .filteredOn(volume -> Objects.equals(volume.getName(), "aws-secrets"))
                    .singleElement()
                    .satisfies(volume -> assertThat(volume.getCsi())
                            .isNotNull()
                            .satisfies(csi -> {
                                assertThat(csi.getDriver()).isEqualTo("secrets-store.csi.k8s.io");
                                assertThat(csi.getVolumeAttributes())
                                        .containsEntry("secretProviderClass", "db-credentials");
                            })
                    );

            assertThat(podSpec.getImagePullSecrets())
                    .extracting(LocalObjectReference::getName)
                    .containsExactly("my-registry-secret");

            assertThat(podSpec.getContainers())
                    .singleElement()
                    .satisfies(container -> {
                        assertThat(container.getName()).isEqualTo(kubernetesName);
                        assertThat(container.getVolumeMounts())
                                .extracting(VolumeMount::getMountPath)
                                .containsExactly("/mnt/secrets", "/mnt/aws");
                    });
        } finally {
            Files.deleteIfExists(valuesPath);
        }
    }

    @Test
    @DisplayName("When the chart is rendered with zero replicas, the deployment should have zero replicas")
    void helmTemplate_rendersReplicas() {
        // when
        var defaultDeployment = renderDeployment("replicas-default-render-test");
        var stoppedDeployment = renderDeployment(
                "replicas-render-test",
                "--set", rootValuesAlias + ".replicas=0"
        );

        // then
        assertThat(defaultDeployment.getSpec().getReplicas()).isEqualTo(1);
        assertThat(stoppedDeployment.getSpec().getReplicas()).isZero();
    }

    @Test
    @DisplayName("When the chart is rendered with the default values, every controller role should be bound cluster-wide")
    void helmTemplate_bindsControllerRolesClusterWide() {
        // when
        var items = render("rbac-default-render-test", "--namespace", RELEASE_NAMESPACE);

        // then
        var operator = operatorSubject(items);
        var bindings = itemsOf(items, ClusterRoleBinding.class);

        // Without these bindings the operator has no permissions at all, and its Pod still starts.
        for (var crdName : CRD_NAMES.keySet()) {
            var clusterRole = crdName + "reconciler-cluster-role";

            assertThat(bindings)
                    .filteredOn(binding -> clusterRole.equals(binding.getRoleRef().getName()))
                    .withFailMessage("The chart must bind %s cluster-wide", clusterRole)
                    .singleElement()
                    .satisfies(binding -> {
                        assertThat(binding.getRoleRef().getKind()).isEqualTo("ClusterRole");
                        assertThat(binding.getSubjects()).containsExactly(operator);
                    });
        }
    }

    @Test
    @DisplayName("When the chart is rendered with a namespace list, every controller role should be bound in the listed namespaces only")
    void helmTemplate_bindsControllerRolesInListedNamespaces() {
        // given
        var args = new ArrayList<>(List.of("--namespace", RELEASE_NAMESPACE));

        for (var crdName : CRD_NAMES.keySet()) {
            args.add("--set-string");
            // Helm splits a `--set` value at a comma, unless it is escaped.
            args.add("%s.envs.QUARKUS_OPERATOR_SDK_CONTROLLERS_%sRECONCILER_NAMESPACES=acme\\,globex".formatted(
                    rootValuesAlias,
                    crdName.toUpperCase(Locale.ROOT)
            ));
        }

        // when
        var items = render("rbac-namespaces-render-test", args.toArray(String[]::new));

        // then
        var operator = operatorSubject(items);
        var bindings = itemsOf(items, RoleBinding.class);

        for (var crdName : CRD_NAMES.keySet()) {
            var clusterRole = crdName + "reconciler-cluster-role";

            assertThat(bindings)
                    .filteredOn(binding -> clusterRole.equals(binding.getRoleRef().getName()))
                    .allSatisfy(binding -> {
                        assertThat(binding.getRoleRef().getKind()).isEqualTo("ClusterRole");
                        assertThat(binding.getSubjects()).containsExactly(operator);
                    })
                    .extracting(binding -> binding.getMetadata().getNamespace())
                    .containsExactlyInAnyOrder("acme", "globex");
        }

        // The README tells the administrator to create the cluster-wide bindings for this mode.
        assertThat(itemsOf(items, ClusterRoleBinding.class)).isEmpty();
    }

    @Test
    @DisplayName("When the chart is rendered, it should contain each CRD with the Helm keep policy and no Argo CD prune")
    void helmTemplate_rendersCrdsWithKeepPolicy() {
        // when
        var crds = itemsOf(render("crds-render-test"), CustomResourceDefinition.class);

        // then
        assertThat(crds)
                .extracting(crd -> crd.getMetadata().getName())
                .containsExactlyInAnyOrderElementsOf(allCrdFullNames());

        // Without `keep`, `helm uninstall` deletes the CRDs and with them each custom resource.
        // Without `Prune=false`, an Argo CD sync deletes them when `crds.enabled` changes to `false`, and without
        // `IgnoreExtraneous`, the Application then stays OutOfSync.
        assertThat(crds)
                .allSatisfy(crd -> assertThat(crd.getMetadata().getAnnotations())
                        .containsAllEntriesOf(CRD_ANNOTATIONS));
    }

    @Test
    @DisplayName("When the chart is rendered with crds.enabled false, it should contain no CRD")
    void helmTemplate_withCrdsDisabled_rendersNoCrds() {
        // when
        var crds = itemsOf(render("crds-disabled-render-test", CRDS_DISABLED), CustomResourceDefinition.class);

        // then
        assertThat(crds).isEmpty();
    }

    @Test
    @DisplayName("When the chart is rendered without crds.enabled, it should contain each CRD")
    void helmTemplate_withoutCrdsValue_rendersCrds() {
        // when
        // A user value can remove `crds`, such as `--set crds=null`. The chart then installs the CRDs by default.
        var crds = itemsOf(
                render("crds-value-missing-render-test", "--set", "crds=null"),
                CustomResourceDefinition.class
        );

        // then
        assertThat(crds)
                .extracting(crd -> crd.getMetadata().getName())
                .containsExactlyInAnyOrderElementsOf(allCrdFullNames());
    }

    /// Helm 3 always applies with a client-side patch. Helm 4 applies with server-side apply by default, and an upgrade
    /// keeps the apply method of the previous release, so a release that Helm 3 installed stays on the client-side
    /// patch. On Helm 4, the test runs both methods.
    @ParameterizedTest(name = "server-side apply: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("When a release without CRDs is upgraded, the chart should adopt, upgrade and keep the existing CRDs")
    void helmUpgrade_adoptsAndUpgradesExistingCrds(boolean serverSideApply) throws Exception {
        var helm4 = helmVersionIsAtLeast(4, 0);
        assumeTrue(helm4 || !serverSideApply, "Helm 3 has no server-side apply");

        // given
        // The CRDs of 0.2.0 have no Helm ownership metadata and none of the three annotations. Remove them from the live
        // CRDs, which an earlier run of this test or the test-mode operator may have added, and remove one field, as the
        // CRD of an older version lacks it.
        var crdResource = kubernetesClient
                .apiextensions()
                .v1()
                .customResourceDefinitions()
                .withName(crdFullName("garagebuckets"));

        var kubeConfigPath = createTempKubeConfig();
        var kubeConfigEnv = Map.of(ENV_VAR_KUBECONFIG, kubeConfigPath.toAbsolutePath().toString());

        // The other tests share the CRDs: restore each of them, also when the adoption failed or `helm uninstall`
        // deleted them. An error of this cleanup is added to a failure of the test as suppressed.
        try (AutoCloseable _ = () -> restoreCrdsAndDelete(kubeConfigPath)) {
            for (var crdFullName : allCrdFullNames()) {
                kubernetesClient.apiextensions()
                        .v1()
                        .customResourceDefinitions()
                        .withName(crdFullName)
                        .edit(crd -> {
                            crd.getMetadata().getLabels().remove("app.kubernetes.io/managed-by");
                            crd.getMetadata().getAnnotations().keySet().removeAll(HELM_OWNERSHIP_ANNOTATIONS);
                            crd.getMetadata().getAnnotations().keySet().removeAll(CRD_ANNOTATIONS.keySet());
                            return crd;
                        });
            }

            crdResource.patch(
                    PatchContext.of(PatchType.JSON),
                    "[{\"op\":\"remove\",\"path\":\"/spec/versions/0/schema/openAPIV3Schema/properties/spec/properties/quotas\"}]"
            );

            // precondition
            assertThat(specProperties(crdResource.get())).doesNotContainKey("quotas");
            assertThat(crdResource.get().getMetadata().getLabels()).doesNotContainKey("app.kubernetes.io/managed-by");
            assertThat(crdResource.get().getMetadata().getAnnotations())
                    .doesNotContainKeys(HELM_OWNERSHIP_ANNOTATIONS.toArray(String[]::new))
                    .doesNotContainKeys(CRD_ANNOTATIONS.keySet().toArray(String[]::new));

            var releaseName = "helm-crd-adoption-test-" + System.nanoTime();
            var image = rootValuesAlias + ".image=garage-operator:test";
            HelmResult uninstallResult;

            try {
                // A release without CRD resources, as a release of 0.2.0 has its CRDs in `crds/` only.
                var installArgs = new ArrayList<>(List.of(
                        "install", releaseName, chartArchivePath().toAbsolutePath().toString(),
                        CRDS_DISABLED[0], CRDS_DISABLED[1],
                        "--set", image
                ));

                if (helm4) {
                    installArgs.add("--server-side=" + serverSideApply);
                }

                var installResult = runHelm(kubeConfigEnv, installArgs.toArray(String[]::new));

                assertThat(installResult.exitCode())
                        .withFailMessage("Helm install failed with output:%n%s", installResult.output())
                        .isZero();

                // when
                // The upgrade to a chart that installs the CRDs, as documented in the README. Without `--server-side`,
                // Helm 4 takes the apply method of the release it upgrades.
                var upgradeArgs = new ArrayList<>(List.of(
                        "upgrade", releaseName, chartArchivePath().toAbsolutePath().toString(),
                        "--set", image
                ));

                if (helmVersionIsAtLeast(3, 17)) {
                    upgradeArgs.add("--take-ownership");
                } else {
                    // Before Helm 3.17, the README labels and annotates the CRDs instead.
                    // Helm uses `default` when the kubeconfig names no namespace.
                    var clientNamespace = kubernetesClient.getNamespace();
                    var releaseNamespace = clientNamespace == null || clientNamespace.isBlank()
                            ? "default"
                            : clientNamespace;

                    for (var crdFullName : allCrdFullNames()) {
                        kubernetesClient.apiextensions()
                                .v1()
                                .customResourceDefinitions()
                                .withName(crdFullName)
                                .edit(crd -> {
                                    crd.getMetadata().getLabels().put("app.kubernetes.io/managed-by", "Helm");
                                    crd.getMetadata().getAnnotations().put("meta.helm.sh/release-name", releaseName);
                                    crd.getMetadata().getAnnotations().put("meta.helm.sh/release-namespace", releaseNamespace);
                                    return crd;
                                });
                    }
                }

                // Server-side apply conflicts with the field manager of the test-mode operator. Helm 3 has no
                // `--force-conflicts`.
                if (serverSideApply) {
                    upgradeArgs.add("--force-conflicts");
                }

                var upgradeResult = runHelm(kubeConfigEnv, upgradeArgs.toArray(String[]::new));

                // then
                assertThat(upgradeResult.exitCode())
                        .withFailMessage("Helm upgrade failed with output:%n%s", upgradeResult.output())
                        .isZero();

                assertThat(specProperties(crdResource.get())).containsKey("quotas");

                for (var crdFullName : allCrdFullNames()) {
                    var metadata = kubernetesClient.apiextensions()
                            .v1()
                            .customResourceDefinitions()
                            .withName(crdFullName)
                            .get()
                            .getMetadata();

                    assertThat(metadata.getLabels()).containsEntry("app.kubernetes.io/managed-by", "Helm");
                    assertThat(metadata.getAnnotations())
                            .containsEntry("meta.helm.sh/release-name", releaseName)
                            .containsAllEntriesOf(CRD_ANNOTATIONS);
                }
            } finally {
                uninstallResult = runHelm(kubeConfigEnv, "uninstall", releaseName, "--wait");

                if (uninstallResult.exitCode() != 0) {
                    log.error("Helm uninstall failed with output:\n{}", uninstallResult.output());
                }
            }

            assertThat(uninstallResult.exitCode())
                    .withFailMessage("Helm uninstall failed with output:%n%s", uninstallResult.output())
                    .isZero();

            // `helm uninstall --wait` deleted the release, and `keep` kept every CRD.
            for (var crdFullName : allCrdFullNames()) {
                assertThat(kubernetesClient.apiextensions()
                        .v1()
                        .customResourceDefinitions()
                        .withName(crdFullName)
                        .get())
                        .withFailMessage("helm uninstall deleted the CRD %s", crdFullName)
                        .isNotNull();
            }
        }
    }

    /// Restores every CRD from its generated file and deletes the temporary kubeconfig. One failed step does not stop
    /// the others; all errors are thrown together at the end.
    private void restoreCrdsAndDelete(Path kubeConfigPath) {
        var errors = new ArrayList<Exception>();

        for (var crdFullName : allCrdFullNames()) {
            try {
                restoreCrd(crdFullName);
            } catch (IOException | RuntimeException e) {
                errors.add(e);
            }
        }

        try {
            Files.deleteIfExists(kubeConfigPath);
        } catch (IOException | RuntimeException e) {
            errors.add(e);
        }

        if (!errors.isEmpty()) {
            var error = new IllegalStateException("The cleanup failed %d times".formatted(errors.size()));
            errors.forEach(error::addSuppressed);
            throw error;
        }
    }

    /// Applies the generated CRD again with a forced server-side apply, under the default field manager `fabric8`.
    /// The test-mode operator wrote the CRD with an update instead, under `fabric8-kubernetes-client`.
    private void restoreCrd(String crdFullName) throws IOException {
        try (var crdFile = Files.newInputStream(Paths.get("build", "kubernetes", "%s-v1.yml".formatted(crdFullName)))) {
            var crd = kubernetesClient.apiextensions()
                    .v1()
                    .customResourceDefinitions()
                    .load(crdFile)
                    .item();

            kubernetesClient.resource(crd).forceConflicts().serverSideApply();
        }
    }

    /// The properties of `spec` in the schema of the first version of a CRD.
    private static Map<String, JSONSchemaProps> specProperties(CustomResourceDefinition crd) {
        var specSchema = crd.getSpec()
                .getVersions()
                .getFirst()
                .getSchema()
                .getOpenAPIV3Schema()
                .getProperties()
                .get("spec");

        return Objects.requireNonNull(specSchema, "the CRD schema has no spec property").getProperties();
    }

    /// Renders the chart with `helm template` and returns its only Deployment.
    private Deployment renderDeployment(
            String releaseName,
            String... args
    ) {
        var deployments = itemsOf(render(releaseName, args), Deployment.class);

        assertThat(deployments)
                .withFailMessage("The rendered chart must contain exactly one Deployment")
                .hasSize(1);

        return deployments.getFirst();
    }

    /// Renders the chart with `helm template` and returns all rendered items.
    /// `helm template` needs no cluster, and it validates the values against values.schema.json.
    private List<HasMetadata> render(
            String releaseName,
            String... args
    ) {
        var chartPath = chartArchivePath();

        var command = new ArrayList<>(List.of(
                "template", releaseName, chartPath.toAbsolutePath().toString(),
                "--kube-version", kubeVersion
        ));
        command.addAll(List.of(args));

        var holder = new Object() {
            int exitCode;
        };
        var renderedOutput = new StringBuilder();

        ProcessBuilder.newBuilder("helm", command)
                .exitCodeChecker(ec -> {
                    holder.exitCode = ec;
                    return true;
                })
                .error().consumeLinesWith(8192, log::error)
                .output()
                .consumeLinesWith(65536, line -> renderedOutput.append(line).append(System.lineSeparator()))
                .run();

        assertThat(holder.exitCode)
                .withFailMessage("Helm template failed, see the logged error output")
                .isZero();

        return kubernetesClient.load(new ByteArrayInputStream(
                        renderedOutput.toString().getBytes(StandardCharsets.UTF_8)
                ))
                .items();
    }

    private static <T extends HasMetadata> List<T> itemsOf(
            List<HasMetadata> items,
            Class<T> type
    ) {
        return items.stream()
                .filter(type::isInstance)
                .map(type::cast)
                .toList();
    }

    /// The ServiceAccount of the operator, as the subject of a binding.
    private static Subject operatorSubject(List<HasMetadata> items) {
        var serviceAccounts = itemsOf(items, ServiceAccount.class);

        assertThat(serviceAccounts).hasSize(1);

        return new Subject(null, "ServiceAccount", serviceAccounts.getFirst().getMetadata().getName(), RELEASE_NAMESPACE);
    }

    /// Runs `helm` with the given environment, and returns its exit code and its output, standard error included.
    private static HelmResult runHelm(
            Map<String, String> environment,
            String... args
    ) {
        var holder = new Object() {
            int exitCode;
        };
        var output = new StringBuilder();

        ProcessBuilder.newBuilder("helm", args)
                .environment(environment)
                .exitCodeChecker(ec -> {
                    holder.exitCode = ec;
                    return true;
                })
                .error().redirect()
                .output()
                .consumeLinesWith(65536, line -> output.append(line).append(System.lineSeparator()))
                .run();

        return new HelmResult(holder.exitCode, output.toString());
    }

    private static boolean helmVersionIsAtLeast(int requiredMajor, int requiredMinor) {
        var result = runHelm(Map.of(), "version", "--short");

        assertThat(result.exitCode())
                .withFailMessage("Helm version failed with output:%n%s", result.output())
                .isZero();

        // For example `v3.16.4+g7877b45`
        var version = result.output().trim().substring(1).split("[.+-]");
        var major = Integer.parseInt(version[0]);
        var minor = Integer.parseInt(version[1]);

        return major > requiredMajor || (major == requiredMajor && minor >= requiredMinor);
    }

    private record HelmResult(int exitCode, String output) {
    }

    private static String crdFullName(String crdPlural) {
        return "%s.%s".formatted(crdPlural, Constants.CRD_GROUP);
    }

    private static List<String> allCrdFullNames() {
        return CRD_NAMES.values().stream().map(HelmTest::crdFullName).toList();
    }

    /// The Gradle task `helmChart` copies the chart that the quarkus-helm extension generates,
    /// and moves the CRDs from `crds/` to `files/crds/`.
    /// For Gradle, it's build/helm-chart/garage-operator
    private Path chartPath() {
        return Paths.get("build", "helm-chart", chartName);
    }

    /// The Gradle task `helmChartPackage` packages the chart.
    /// The release pushes this file, so the tests that run `helm` use it too.
    private Path chartArchivePath() {
        var chartVersion = kubernetesClient.getKubernetesSerialization()
                .unmarshal(readChartYaml(), new TypeReference<Map<String, Object>>() {
                })
                .get("version");
        var chartArchivePath = Paths.get("build", "helm-chart", "%s-%s.tgz".formatted(chartName, chartVersion));

        assertThat(chartArchivePath)
                .withFailMessage("Helm chart archive not found at %s. Package the chart before running this test.", chartArchivePath)
                .exists();

        return chartArchivePath;
    }

    private String readChartYaml() {
        try {
            return Files.readString(chartPath().resolve("Chart.yaml"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path createTempValuesWithVolumes() throws IOException {
        var values =
                """
                app:
                  image: garage-operator:test
                  imagePullSecrets:
                    - name: my-registry-secret
                  volumes:
                    - name: db-credentials
                      secret:
                        secretName: db-credentials-secret
                    - name: aws-secrets
                      csi:
                        driver: secrets-store.csi.k8s.io
                        readOnly: true
                        volumeAttributes:
                          secretProviderClass: db-credentials
                  volumeMounts:
                    - name: db-credentials
                      mountPath: /mnt/secrets
                      readOnly: true
                    - name: aws-secrets
                      mountPath: /mnt/aws
                      readOnly: true
                """;

        var path = Files.createTempFile("values-volumes-helm-test-", ".yaml");

        Files.writeString(path, values);

        return path;
    }

    private Path createTempKubeConfig() throws IOException {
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

        var path = Files.createTempFile("kubeconfig-helm-test-", ".yaml");

        Files.writeString(path, Serialization.asYaml(kubeConfig));

        return path;
    }
}
