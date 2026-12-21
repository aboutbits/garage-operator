# AboutBits Garage Operator

AboutBits Garage Operator is a Kubernetes operator that manages S3 object storage declaratively: the cluster layout of a [Garage](https://garagehq.deuxfleurs.fr/) installation, buckets, access keys and the permissions that tie them together, all as Custom Resources.

It is the companion of the [AboutBits Garage Helm chart](https://github.com/aboutbits/helm-garage): the chart runs Garage, the operator sets it up and manages what lives on it.

## Compatibility

| Component      | Supported Versions                        |
|----------------|-------------------------------------------|
| **Garage**     | 2.x (Admin API v2), tested against v2.4.1 |
| **Kubernetes** | 1.34+                                     |

> **Note:** Kubernetes 1.34+ is required. The tests run against K3s 1.34, and older Kubernetes versions are end-of-life. The Helm chart refuses to install on an older cluster.
>
> **Note:** A [`GarageCluster`](docs/garage-cluster.md) needs Garage installed with the chart value `garage.singleNode: false`. With the default `--single-node`, Garage creates its layout itself and does not start again once the operator has applied a newer one. Without a `GarageCluster`, keep the default.

## Architecture

```text
┌───────────────────────────────────────────────────────────────────────────────────┐
│                                 Kubernetes Cluster                                │
│  ┌─────────────────────────────┐   ┌────────────────────────────────────────────┐ │
│  │ Garage Operator CRDs        │──▶│              Garage Operator               │ │
│  │                             │   │  ┌──────────────────────────────────────┐  │ │
│  │ ┌─────────────────────────┐ │   │  │       GarageCluster Controller       │  │ │
│  │ │ GarageCluster           │ │   │  ├──────────────────────────────────────┤  │ │
│  │ │ GarageClusterConnection │ │   │  │  GarageClusterConnection Controller  │  │ │
│  │ └─────────▲───────────────┘ │   │  ├──────────────────────────────────────┤  │ │
│  │           │                 │   │  │       GarageBucket Controller        │  │ │
│  │ ┌─────────┴───────────────┐ │   │  ├──────────────────────────────────────┤  │ │
│  │ │ - GarageBucket          │ │   │  │      GarageAccessKey Controller      │  │ │
│  │ │ - GarageAccessKey       │ │   │  ├──────────────────────────────────────┤  │ │
│  │ │ - GarageBucketAccess    │ │   │  │    GarageBucketAccess Controller     │  │ │
│  │ └─────────────────────────┘ │   │  └──────────────────────────────────────┘  │ │
│  └─────────────────────────────┘   └─────────────────────┬──────────────────────┘ │
│                                                          │                        │
│                                        ┌─────────────────▼─────────────────┐      │
│                                        │  Garage (AboutBits Helm chart)    │      │
│                                        │  Admin API :3903 · S3 API :3900   │      │
│                                        └───────────────────────────────────┘      │
└───────────────────────────────────────────────────────────────────────────────────┘
```

The operator talks to Garage only through its [Admin API v2](https://garagehq.deuxfleurs.fr/documentation/reference-manual/admin-api/). The S3 API cannot do this job: it has no notion of access keys, and Garage implements neither IAM nor bucket policies — its permissions are per key and per bucket, and only reachable through the Admin API.

The work is split with the Helm chart like this:

| Concern                                                                                            | Owner                                                                        |
|----------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------|
| StatefulSet, volumes, `garage.toml`, the admin token, Services                                     | [Garage Helm chart](https://github.com/aboutbits/helm-garage)                |
| Cluster layout — with `garage.singleNode: false`, Garage serves no S3 traffic until one is applied | Operator, through `GarageCluster`                                            |
| Buckets, access keys, permissions                                                                  | Operator, through `GarageBucket`, `GarageAccessKey` and `GarageBucketAccess` |

The chart's own `bootstrap` option (one bucket and one key on first boot) is a testing convenience. In production, leave it off and declare those as Custom Resources instead.

## Installation

### Helm Chart

```bash
helm install garage-operator oci://ghcr.io/aboutbits/helm-charts/garage-operator --version 0.2.0
```

Alternatively, install the Helm chart from the release asset:

```bash
helm install garage-operator https://github.com/aboutbits/garage-operator/releases/download/v0.2.0/garage-operator-0.2.0.tgz
```

Releases up to 0.2.0 have the chart as a release asset only.

After 0.2.0, the Helm chart installs and upgrades the Custom Resource Definitions (CRDs) automatically. Set `crds.enabled=false` to manage the CRDs outside of Helm.
Helm keeps the CRDs on `helm uninstall`. A deleted CRD would also delete each of its custom resources. While the operator runs, it cleans up their Garage objects as for any deleted custom resource (`GarageBucket` follows its `reclaimPolicy`).
Without a running operator, that cleanup blocks the deletion. If you deploy the operator directly from the OCI image, the CRDs are not automatically applied and must be installed separately. The CRD manifests are attached to every
[release](https://github.com/aboutbits/garage-operator/releases/latest).

### Configuration

The most relevant Helm values:

| Value                                                               | Default                  | Description                                                                               |
|---------------------------------------------------------------------|--------------------------|-------------------------------------------------------------------------------------------|
| `crds.enabled`                                                      | `true`                   | Install and upgrade the CRDs with the chart. `false` leaves the CRDs to you.              |
| `app.replicas`                                                      | `1`                      | Keep this at 1. The operator has no leader election, see [Operations](#a-single-replica). |
| `app.resources`                                                     | 50m / 300Mi, limit 512Mi | Requests and limits of the operator container.                                            |
| `app.imagePullSecrets`                                              | `[]`                     | Pull secrets, if the image is mirrored to a private registry.                             |
| `app.affinity`                                                      | `{}`                     | Scheduling affinity of the operator Pod.                                                  |
| `app.volumes` / `app.volumeMounts`                                  | `[]`                     | Additional volumes for the operator Pod.                                                  |
| `app.envs.QUARKUS_LOG_CONSOLE_JSON_ENABLED`                         | `false`                  | Log as JSON, for log aggregation.                                                         |
| `app.envs.QUARKUS_LOG_CONSOLE_JSON_LOG_FORMAT`                      | `ECS`                    | The JSON format: `DEFAULT`, `ECS` or `GCP`.                                               |
| `app.envs.QUARKUS_OPERATOR_SDK_CONTROLLERS_<CONTROLLER>_NAMESPACES` | `JOSDK_ALL_NAMESPACES`   | The namespaces a controller watches, see below.                                           |

The chart ships a `README.md` and a `values.schema.json` with the complete list.

#### Watching selected namespaces

By default, every controller watches all namespaces. To restrict the operator to some of them, set the same comma-separated list for all five controllers — `GARAGECLUSTERRECONCILER`, `GARAGECLUSTERCONNECTIONRECONCILER`,
`GARAGEBUCKETRECONCILER`, `GARAGEACCESSKEYRECONCILER` and `GARAGEBUCKETACCESSRECONCILER`:

```yaml
app:
  envs:
    QUARKUS_OPERATOR_SDK_CONTROLLERS_GARAGECLUSTERRECONCILER_NAMESPACES: acme,globex
    QUARKUS_OPERATOR_SDK_CONTROLLERS_GARAGECLUSTERCONNECTIONRECONCILER_NAMESPACES: acme,globex
    QUARKUS_OPERATOR_SDK_CONTROLLERS_GARAGEBUCKETRECONCILER_NAMESPACES: acme,globex
    QUARKUS_OPERATOR_SDK_CONTROLLERS_GARAGEACCESSKEYRECONCILER_NAMESPACES: acme,globex
    QUARKUS_OPERATOR_SDK_CONTROLLERS_GARAGEBUCKETACCESSRECONCILER_NAMESPACES: acme,globex
```

With a namespace list, the chart binds the role of each controller in the listed namespaces only, not cluster-wide. The operator needs permissions that such a binding cannot grant:

- Listing its Custom Resources in all namespaces. It does that to refuse a second resource that claims the same Garage cluster, bucket, key or grant.
- Reading a Secret or a referenced resource in a namespace that is not in the list.

Without them, every `GarageCluster` and every `GarageBucketAccess` fails with a 403 error, because both list their kind in all namespaces on every reconcile. A `GarageBucket` or a `GarageAccessKey` whose name already exists in Garage cannot be adopted either. A namespace list therefore requires that you bind the ClusterRole of each controller to the ServiceAccount of the operator yourself:

```bash
# The namespace the operator is installed in.
NAMESPACE=garage-operator

for controller in garagecluster garageclusterconnection garagebucket garageaccesskey garagebucketaccess; do
  kubectl create clusterrolebinding "garage-operator-${controller}" \
    --clusterrole="${controller}reconciler-cluster-role" \
    --serviceaccount="${NAMESPACE}:garage-operator"
done
```

The same applies to `JOSDK_WATCH_CURRENT`, which restricts a controller to the namespace of the release.

## Upgrading

The chart upgrades the CRDs together with the operator. Pass your existing `-f` / `--values` files so Helm keeps your custom values:

```bash
# The release you are upgrading to.
VERSION=0.3.0

helm upgrade garage-operator oci://ghcr.io/aboutbits/helm-charts/garage-operator --version "${VERSION}" -f values.yaml
```

With `crds.enabled=false`, apply the `*.garage.aboutbits.it-v1.yml` files of the new release yourself before the upgrade:

```bash
for crd in garageclusters garageclusterconnections garagebuckets garageaccesskeys garagebucketaccesses; do
  kubectl apply --server-side --force-conflicts \
    -f "https://github.com/aboutbits/garage-operator/releases/download/v${VERSION}/${crd}.garage.aboutbits.it-v1.yml"
done
```

**From 0.2.0 with a namespace list:** up to 0.2.0, the chart bound the roles cluster-wide. Create the ClusterRoleBindings of [Watching selected namespaces](#watching-selected-namespaces) before the upgrade, otherwise the operator loses these permissions.

The operator Deployment uses the `Recreate` strategy, so there is a short gap without an operator during the upgrade. Nothing is lost in that gap: changes made in the meantime are reconciled as soon as the new Pod is up.

### From 0.2.0 or earlier: CRDs installed and upgraded by the Helm chart

Up to 0.2.0, the chart shipped the CRDs in its `crds/` directory, which Helm installs only on the first install and never upgrades. Later releases install the CRDs as resources of the release, so each `helm upgrade` also upgrades them, and
Helm keeps them on `helm uninstall` (`helm.sh/resource-policy: keep`).

The CRDs of an earlier install have no Helm ownership metadata, so the first `helm upgrade` from 0.2.0 or earlier fails with `invalid ownership metadata`. Helm must adopt the CRDs once:

- With Helm 3.17 or later, or Helm 4, add `--take-ownership` to the upgrade:

  ```bash
  helm upgrade <release> oci://ghcr.io/aboutbits/helm-charts/garage-operator --version <version> --namespace <namespace> -f values.yaml --take-ownership
  ```

- With an older Helm, label and annotate the CRDs once before the upgrade. Replace `<release>` and `<namespace>` with the name and the namespace of your Helm release:

  ```bash
  kubectl label crd garageclusters.garage.aboutbits.it garageclusterconnections.garage.aboutbits.it garagebuckets.garage.aboutbits.it garageaccesskeys.garage.aboutbits.it garagebucketaccesses.garage.aboutbits.it app.kubernetes.io/managed-by=Helm --overwrite
  kubectl annotate crd garageclusters.garage.aboutbits.it garageclusterconnections.garage.aboutbits.it garagebuckets.garage.aboutbits.it garageaccesskeys.garage.aboutbits.it garagebucketaccesses.garage.aboutbits.it meta.helm.sh/release-name=<release> meta.helm.sh/release-namespace=<namespace> --overwrite
  ```

- With Flux, a `HelmRelease` cannot pass `--take-ownership`. If its upgrade fails with `invalid ownership metadata`, run the commands above, then reconcile the `HelmRelease` again. Use the name of the Helm release that Flux manages
  (`spec.releaseName`; without it, `<targetNamespace>-<name>` when `spec.targetNamespace` is set, else the name of the `HelmRelease`) and the namespace of the release (`spec.targetNamespace`, else the namespace of the `HelmRelease`).

Also note:

- **Helm 4 and CRDs applied with server-side apply:** the earlier upgrade steps applied the CRDs with `kubectl apply --server-side`. Helm 4 then fails with `conflict with "kubectl": .spec.versions`. Add `--force-conflicts` to that one
  `helm upgrade`.
- **CRDs managed outside of Helm:** `--skip-crds`, Argo CD `skipCrds`, and Flux `crds: Skip` affect only the `crds/` directory of a chart, so they no longer skip the CRDs. The same holds for `helm template` without `--include-crds` and
  for Kustomize `helmCharts` without `includeCRDs`: their output now contains the CRDs. Set `crds.enabled=false` instead. Helm then does not touch the CRDs, the adoption above is not necessary, and you apply the CRDs of each release
  yourself before the upgrade. With Argo CD `skipCrds`, set `crds.enabled=false` in the same change as the version bump. An Argo CD Application that applied the 0.2.0 CRDs itself (without `skipCrds`) and moves to
  `crds.enabled=false` must first sync the new chart with `crds.enabled` at its default, so that the annotations `argocd.argoproj.io/sync-options: Prune=false` and `argocd.argoproj.io/compare-options: IgnoreExtraneous` reach the
  CRDs, and only then set `crds.enabled=false`: otherwise Argo CD prunes the CRDs, and with them every custom resource.
- **`helm show crds`:** it no longer returns the CRDs, because they are not in the `crds/` directory of the chart. Use the `*.garage.aboutbits.it-v1.yml` files of the release, or
  `helm template <chart> --show-only templates/crds.yaml`.
- **A new install after `helm uninstall`:** the kept CRDs still have the old release name and namespace in their annotations, so an install with a different release name or namespace needs `--take-ownership`, or the commands above
  with the new values.

## Security model

**The Custom Resources of this operator are meant for cluster administrators only.** Do not grant tenants RBAC on the `garage.aboutbits.it` API group. The chart does not aggregate these CRDs into the built-in `admin`, `edit` or
`view` roles, so nobody but cluster administrators can create them unless you grant it explicitly.

The reasons:

- The operator reads Secrets with its own, cluster-wide permissions. A `GarageClusterConnection` or `GarageCluster` may reference a Secret in any namespace and names the endpoint the token is sent to. Whoever can create one can therefore make the operator read a Secret they cannot read themselves and send it to an endpoint of their choice.
- References may cross namespaces. A `GarageBucketAccess` can grant a key access to a `GarageBucket` in another namespace, and a `GarageBucket` or `GarageAccessKey` can use the `GarageClusterConnection` of another namespace. That is useful for a central Garage, and unsafe in the hands of tenants.

What the operator itself is allowed to do:

| Resource                | Verbs                                               | Why                                                                          |
|-------------------------|-----------------------------------------------------|------------------------------------------------------------------------------|
| `garage.aboutbits.it/*` | all                                                 | Its own Custom Resources, their status and finalizers.                       |
| `secrets`               | `get`, `list`, `watch`, `create`, `update`, `patch` | Reading admin tokens; writing the credentials Secrets of `GarageAccessKey`s. |
| `namespaces`            | `get`                                               | Recognizing a namespace that is being deleted.                               |

With a namespace list, the chart grants these permissions in the listed namespaces only, see [Watching selected namespaces](#watching-selected-namespaces).

The secret half of an access key only ever ends up in the `GarageAccessKey`'s own Secret, never in a status or a log line.

The Garage Admin API is plain HTTP inside the cluster by default, so the admin token crosses the Pod network unencrypted. If that matters in your cluster, put the Admin API behind TLS and use an `https://` endpoint, or restrict access to port 3903 with a NetworkPolicy.

## Usage

Further documentation of each Custom Resource can be found here:

- [GarageCluster](docs/garage-cluster.md) – Bootstrap and converge the cluster layout of a Garage installation.
- [GarageClusterConnection](docs/garage-cluster-connection.md) – Define the backend everything else lives on.
- [GarageBucket](docs/garage-bucket.md) – Manage buckets, their quotas and what happens when they are deleted.
- [GarageAccessKey](docs/garage-access-key.md) – Manage access keys, with their credentials written to a Secret.
- [GarageBucketAccess](docs/garage-bucket-access.md) – Grant an access key `read`, `write` or `owner` on a bucket.

All resources live in the API group `garage.aboutbits.it`, version `v1`, and are namespaced.

### Showcase

The following example sets up a Garage installed with the AboutBits Helm chart and `garage.singleNode: false` as release `acme` in the namespace `acme`, and gives an application read and write access to one bucket. The chart names its Services after the release, so the admin API is `acme-garage:3903` and S3 is `acme-garage:3900`. The chart does not create the admin token: it reads it from an existing Secret, here `acme-garage-admin` with the key `GARAGE_ADMIN_TOKEN`, set as `admin.existingSecret.name` of the chart. A secret manager such as the 1Password operator usually creates that Secret. Without a secret manager, create it by hand:

```bash
kubectl --namespace acme create secret generic acme-garage-admin --from-literal=GARAGE_ADMIN_TOKEN="$(openssl rand -base64 32)"
```

```yaml
# Assign the cluster layout. With `garage.singleNode: false`, Garage serves no S3 traffic until this is done.
---
apiVersion: garage.aboutbits.it/v1
kind: GarageCluster
metadata:
  namespace: acme
  name: acme
spec:
  adminEndpoint: http://acme-garage.acme.svc:3903
  adminSecretRef:
    name: acme-garage-admin
    key: GARAGE_ADMIN_TOKEN
  layout:
    zone: default
    # Should match the size of the chart's data volume.
    capacity: 20Gi

# Define the backend that buckets and keys live on. It becomes READY once the layout is applied.
---
apiVersion: garage.aboutbits.it/v1
kind: GarageClusterConnection
metadata:
  namespace: acme
  name: acme
spec:
  adminEndpoint: http://acme-garage.acme.svc:3903
  adminSecretRef:
    name: acme-garage-admin
    key: GARAGE_ADMIN_TOKEN

# Create a bucket.
---
apiVersion: garage.aboutbits.it/v1
kind: GarageBucket
metadata:
  namespace: acme
  name: acme-uploads
spec:
  connectionRef:
    name: acme
  name: acme-uploads
  reclaimPolicy: Retain
  quotas:
    maxSize: 10Gi

# Create an access key. The credentials are written to the Secret `acme-app-s3`.
---
apiVersion: garage.aboutbits.it/v1
kind: GarageAccessKey
metadata:
  namespace: acme
  name: acme-app
spec:
  connectionRef:
    name: acme
  name: acme-app
  secretName: acme-app-s3

# Let the key read and write the bucket.
---
apiVersion: garage.aboutbits.it/v1
kind: GarageBucketAccess
metadata:
  namespace: acme
  name: acme-app-uploads
spec:
  bucketRef:
    name: acme-uploads
  accessKeyRef:
    name: acme-app
  permissions:
    - read
    - write
```

The application then reads its credentials from the Secret. Its keys are the environment variables the AWS SDKs read, so `envFrom` is enough. The S3 endpoint and region are not part of it:

```yaml
envFrom:
  - secretRef:
      name: acme-app-s3
env:
  - name: AWS_ENDPOINT_URL_S3
    value: http://acme-garage.acme.svc:3900
  # `s3_region` in garage.toml; the AboutBits Helm chart uses `garage`.
  - name: AWS_REGION
    value: garage
```

Garage addresses buckets by path, so clients need path-style access enabled (`forcePathStyle` in the AWS SDKs).

## Operations

### Status

Every resource reports a `phase` and a `message`, which `kubectl get` shows as columns. All five kinds are in the category `garage`, so one command lists them all:

```bash
kubectl get garage --all-namespaces
```

| Phase      | Meaning                                                                                                        |
|------------|----------------------------------------------------------------------------------------------------------------|
| `PENDING`  | Waiting for something it depends on, for example a `GarageClusterConnection` that is not `READY` yet. Retried. |
| `READY`    | In sync with the backend.                                                                                      |
| `ERROR`    | Something needs attention; the `message` says what. Retried, usually every minute.                             |
| `DELETING` | Cleanup on the backend is in progress, or blocked — again, see the `message`.                                  |

Resources depend on each other in this order, and each one waits for the one before it to be `READY`:
`GarageCluster` → `GarageClusterConnection` → `GarageBucket` and `GarageAccessKey` → `GarageBucketAccess`. Everything can be applied at once; it settles on its own.

### Drift

The operator reconciles every resource at least every 10 minutes, even when nothing changed in Kubernetes. A bucket or key deleted by hand in Garage is recreated, changed quotas or permissions are put back, and an
`GarageClusterConnection` whose backend went down leaves `READY`.

The credentials Secret of a `GarageAccessKey` is watched directly: deleted or edited, it is written again within seconds, with the same credentials.

### Deleting resources

| Resource                  | Deleting it                                                                                        |
|---------------------------|----------------------------------------------------------------------------------------------------|
| `GarageCluster`           | Only removes the operator's record of the cluster. The layout and the data stay.                   |
| `GarageClusterConnection` | Removes the connection. Delete it **last**: deleting the resources on it needs it.                 |
| `GarageBucket`            | `Retain` (default) keeps the bucket. `Delete` deletes it — but never one that still holds objects. |
| `GarageAccessKey`         | Always deletes the key, and with it every grant it held. The Secret goes too.                      |
| `GarageBucketAccess`      | Revokes the key's permissions on the bucket.                                                       |

A resource whose backend cleanup cannot proceed keeps its finalizer and says why in its `message`, rather than silently leaving something behind.

### Offboarding a namespace

The safest way to remove a customer is to delete their `GarageBucket`, `GarageAccessKey` and `GarageBucketAccess` resources first — `terraform destroy` does this in dependency order — and the namespace afterwards.

Deleting the namespace right away works too. When Garage is installed in that namespace, Garage, its admin Secret and the `GarageClusterConnection` disappear at the same time as everything else, and waiting for them would keep the namespace in `Terminating` forever. So once a namespace is being deleted and its `GarageClusterConnection` is missing or not `READY`, the operator releases the remaining resources without cleaning up on the backend. If the backend lives in another namespace, the keys, buckets and grants of the deleted namespace then stay there and have to be removed in Garage by hand.

### Rotating credentials

There is no rotation trigger yet. Delete the `GarageAccessKey` and apply it again: Garage issues a new key, the operator writes it to the Secret, and every `GarageBucketAccess` for it grants the new key. Applications have to pick up the changed Secret, typically through a restart. See [GarageAccessKey](docs/garage-access-key.md#rotation).

### A single replica

The operator runs as a single replica without leader election. Two instances would reconcile the same resources concurrently, and Garage key names are not unique, so they could create duplicate keys. Keep `app.replicas` at 1; the `Recreate` strategy makes sure an upgrade never overlaps the old and the new Pod.

### Health and metrics

| Endpoint          | What it reports                                                                                                                                                                                                          |
|-------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `/q/health/live`  | The operator process is alive.                                                                                                                                                                                           |
| `/q/health/ready` | The operator is running and its controllers are healthy. It deliberately does **not** probe the Garage backends: one unreachable Garage must not block the operator. Backend state is on each `GarageClusterConnection`. |
| `/q/metrics`      | Prometheus metrics. The Pod carries the `prometheus.io/*` scrape annotations.                                                                                                                                            |

## Limitations

- `GarageCluster` assigns layouts for clusters with **one node** only, which is what the AboutBits Helm chart deploys; that is unrelated to the chart's `--single-node` mode, which a `GarageCluster` requires to be off. On a larger cluster it reports `ERROR` instead of guessing zones and capacities.
- No credential rotation trigger, no lifecycle rules and no website configuration yet.

## Contribute

These instructions will get you a copy of the project up and running on your local machine for development and testing purposes.

### Prerequisites

To build the project, the following prerequisites must be met:

- Java JDK 25 (provisioned automatically by the Gradle toolchain)
- [Docker](https://www.docker.com/), for the Quarkus Dev Services
- The [`helm`](https://helm.sh/) CLI, for the Helm chart test
- Markdown linter [`rumdl`](https://github.com/rvben/rumdl), for `make lint` and the Git pre-commit hook: `brew install rumdl`

### Setup

Build the project with:

```bash
make init

# or

./gradlew --console=colored :operator:quarkusBuild :operator:helmChartPackage
```

Enable the Git pre-commit hook, which runs the linters and compiles the Java sources before each commit:

```bash
git config core.hooksPath .githooks
```

Run `make lint` to run the linters by hand, and `make lint-fix` to fix the Markdown problems that rumdl can fix.

### Development

You can run the operator in dev mode, against a throwaway K3s cluster and a real Garage node, using:

```bash
make run

# or

./gradlew --console=colored :operator:quarkusDev
```

To execute the tests, run:

```bash
make test

# or

./gradlew --console=colored :operator:test
```

The tests are `@QuarkusTest` integration tests against real infrastructure provided by Quarkus Dev Services: a K3s cluster with the CRDs applied, and a Garage node started from `operator/src/main/docker/compose-devservices.yml`. The Garage image there is pinned to the version the Helm chart deploys, so the Admin API contract is exercised against the real thing.

## Information

About Bits is a company based in South Tyrol, Italy. You can find more information about us on [our website](https://aboutbits.it).

### Support

For support, please contact [info@aboutbits.it](mailto:info@aboutbits.it).

### Credits

- [All Contributors](https://github.com/aboutbits/garage-operator/graphs/contributors)

### License

The MIT License (MIT). Please see the [license file](LICENSE) for more information.
