# Upgrade guidelines

This file lists the steps of every upgrade, and the upgrades that need more than these steps.
When you skip versions, follow every section between your current and your target version, from the bottom of this file up.

## Every upgrade

**Helm never upgrades CRDs.** It installs the ones in the chart on the first `helm install` and leaves them alone afterwards, so a new release can bring CRD changes — new fields, new validation rules — that a plain
`helm upgrade` silently skips. Apply the CRDs of the new release first, then upgrade the chart:

```bash
# The release you are upgrading to.
VERSION=0.1.0

for crd in garageclusters garageclusterconnections garagebuckets garageaccesskeys garagebucketaccesses; do
  kubectl apply --server-side --force-conflicts \
    -f "https://github.com/aboutbits/garage-operator/releases/download/v${VERSION}/${crd}.garage.aboutbits.it-v1.yml"
done

helm upgrade garage-operator oci://ghcr.io/aboutbits/helm-charts/garage-operator --version "${VERSION}"
```

The operator Deployment uses the `Recreate` strategy, so there is a short gap without an operator during the upgrade. Nothing is lost in that gap: changes made in the meantime are reconciled as soon as the new Pod is up.

## Garage from `aboutbits/helm-garage` to the Garage Helm chart

This section is about the Helm chart that installs Garage, not about a version of the operator. The operator works with a Garage from either chart. Follow it only when you move an existing Garage from the chart [`aboutbits/helm-garage`](https://github.com/aboutbits/helm-garage) to the [Garage Helm chart](https://garagehq.deuxfleurs.fr/documentation/cookbook/kubernetes/) of the Garage project, with the [example values](docs/examples/garage-values.yaml).

**This switch is not tested.** Try it on a copy of the installation first, and take a backup of both volumes.

| Change | Affects you if | When |
| --- | --- | --- |
| [`helm upgrade` fails on the StatefulSet](#helm-upgrade-fails-on-the-statefulset) | Always | Before |
| [The RPC secret moves to the key `rpcSecret`](#the-rpc-secret-moves-to-the-key-rpcsecret) | Always | Before |
| [Garage v2.6.0](#garage-v260) | Your Garage is older than v2.5.0 | Before |
| [The Admin API moves to its own Service](#the-admin-api-moves-to-its-own-service) | Always | After |

### `helm upgrade` fails on the StatefulSet

The two charts set a different `serviceName` on the StatefulSet: the Garage chart uses `<fullname>-headless`. Kubernetes does not let you change this field, so a `helm upgrade` from one chart to the other fails. There are two ways around it:

- **Keep the volumes.** Delete the StatefulSet and keep its Pod and its PersistentVolumeClaims, then upgrade:

  ```bash
  kubectl delete statefulset <fullname> --namespace <namespace> --cascade=orphan
  ```

  Both charts name the claims `meta-<fullname>-0` and `data-<fullname>-0`, so the new StatefulSet should take them over when the release keeps its name. Check both names with `kubectl get pvc` before you delete anything.

- **Install a new release and copy the data.** Install the Garage chart under a new release name, next to the old one, and copy the content of the metadata and the data volume while both Garages are stopped. Then remove the old release.

### The RPC secret moves to the key `rpcSecret`

Garage must keep the RPC secret that it has. The Garage chart reads it from the Secret that `garage.existingRpcSecret` names, and only from the key `rpcSecret`. Add this key, with the value that Garage uses today, to that Secret before the upgrade.

The Garage chart has no value for the admin token. The example values pass it as `GARAGE_ADMIN_TOKEN` through `environment`, from the Secret and the key that you name there, so the Secret that holds the token today can stay as it is.

### Garage v2.6.0

Version 0.10.7 of the Garage chart installs Garage v2.6.0. The upgrade of the metadata to v2.5.0 or later is one-way: after it, an older Garage no longer starts on these volumes. Read the upgrade notes of Garage for every version between yours and v2.6.0.

### The Admin API moves to its own Service

With `service.admin.enabled: true`, the Garage chart puts the Admin API on the Service `<fullname>-admin`, apart from the S3 API. The old address no longer answers on port 3903.

The `adminEndpoint` of a [`GarageCluster`](docs/garage-cluster.md) and of a [`GarageClusterConnection`](docs/garage-cluster-connection.md) is immutable. So delete each of the two and create it again, with the same name and the new `adminEndpoint`:

- Deleting a `GarageCluster` removes only the operator's record. The layout and the data stay.
- Deleting a `GarageClusterConnection` removes only the connection. Leave the `GarageBucket`, `GarageAccessKey` and `GarageBucketAccess` resources that reference it in place: do not delete them, because that deletes access keys in Garage. They are not `READY` while the connection is missing.

## Upgrading from 0.2.0

**With a namespace list:** up to 0.2.0, the chart bound the roles cluster-wide. Create the ClusterRoleBindings of [Watching selected namespaces](README.md#watching-selected-namespaces) before the upgrade, otherwise the operator loses these permissions.
