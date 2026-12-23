# GarageAccessKey

A `GarageAccessKey` creates a set of S3 credentials on the backend named by its
[`GarageClusterConnection`](garage-cluster-connection.md), and writes them into a Secret it owns.

On its own an access key can do nothing: it has no access to any bucket until a
[`GarageBucketAccess`](garage-bucket-access.md) grants it some.

## Example

```yaml
apiVersion: garage.aboutbits.it/v1
kind: GarageAccessKey
metadata:
  namespace: acme
  name: acme-app
spec:
  connectionRef:
    name: acme
  name: acme-app
  secretName: acme-app-s3          # optional, defaults to metadata.name
  allowCreateBucket: false
```

## Spec

| Field               | Type                                        | Description                                                        | Required | Mutable |
|---------------------|---------------------------------------------|--------------------------------------------------------------------|----------|---------|
| `connectionRef`     | [`ResourceRef`](#resourceref-connectionref) | Reference to the `GarageClusterConnection` the key lives on.       | Yes      | No      |
| `name`              | `string`                                    | The name the key is created under on the backend.                  | Yes      | No      |
| `secretName`        | `string`                                    | Name of the Secret to write. Defaults to `metadata.name`.          | No       | No      |
| `allowCreateBucket` | `boolean`                                   | Whether the key may create buckets by itself. Defaults to `false`. | No       | Yes     |

### ResourceRef (`connectionRef`)

| Field       | Type     | Description                                                                                                | Required |
|-------------|----------|------------------------------------------------------------------------------------------------------------|----------|
| `namespace` | `string` | Namespace of the `GarageClusterConnection`. If not specified, uses the namespace of the `GarageAccessKey`. | No       |
| `name`      | `string` | Name of the `GarageClusterConnection`.                                                                     | Yes      |

A change to a `Mutable` field is applied at the next reconcile.

`name` is immutable because it is how the operator finds the key the first time: a change would leave the original key in place, with its grants, and create a second one. `connectionRef` is immutable for the same reason — pointing the resource at another backend would create a second key there and leave the first one behind as a live credential.

`secretName` is immutable as well, from the first apply on: setting, changing or removing it later is refused. The operator has no right to delete Secrets, so a renamed Secret would leave the old one behind, with live credentials, until the `GarageAccessKey` is deleted. Delete and recreate the `GarageAccessKey` to use a different Secret name.

The admin token of the `GarageClusterConnection` needs access to the Admin API endpoints `ListKeys`, `GetKeyInfo`, `CreateKey`, `UpdateKey` and `DeleteKey`, see [`GarageClusterConnection`](garage-cluster-connection.md#spec).

`allowCreateBucket` is off by default on purpose. Buckets are meant to be declared as
[`GarageBucket`](garage-bucket.md) resources; a key that can create its own can grow storage outside of what is written down.

## The generated Secret

The operator writes an `Opaque` Secret with two entries:

| Key                     | Value                               |
|-------------------------|-------------------------------------|
| `AWS_ACCESS_KEY_ID`     | The key identifier.                 |
| `AWS_SECRET_ACCESS_KEY` | The secret half of the credentials. |

The AWS SDKs and most S3 clients read these names as environment variables, so a Pod can load the Secret with `envFrom` and no mapping.

The Secret is always created **in the `GarageAccessKey`'s own namespace**, and carries an owner reference to the `GarageAccessKey`, so Kubernetes garbage-collects it when the resource goes away. Kubernetes ignores cross-namespace owner references, which is why `secretName` names a Secret rather than referencing an arbitrary namespace — a Secret elsewhere would outlive its owner while still holding live credentials.

If a Secret of that name already exists and is not owned by the `GarageAccessKey`, the operator leaves it untouched and reports `ERROR`. Taking it over would hand it to the `GarageAccessKey`'s lifecycle, and Kubernetes would garbage-collect it — with whatever else it holds — when the `GarageAccessKey` is deleted. The check runs before a key is created or adopted, so a refused `GarageAccessKey` leaves no key on the backend that nobody can read, and its deletion leaves an existing key alone.

Note the Secret does **not** carry the S3 endpoint; that lives on the `GarageClusterConnection`, and the connection currently records only the admin endpoint. A key added to the Secret by hand, such as the endpoint, is kept: the operator only compares and writes its own two keys.

### If the Secret is deleted

It is written again on the next reconciliation, with the **same** credentials — Garage reveals the secret key on every read, so the operator can rebuild the Secret rather than having to rotate the key. Deleting the Secret is therefore recoverable and does not break running clients.

## Status

| Field         | Description                                    |
|---------------|------------------------------------------------|
| `phase`       | `PENDING`, `READY`, `ERROR`, `DELETING`        |
| `accessKeyId` | The key identifier.                            |
| `secretName`  | The Secret the credentials were written to.    |
| `message`     | Human-readable detail about the current state. |

The secret half of the credentials is deliberately **not** in the status: a status is readable by anyone who can read the resource, while the Secret is protected by RBAC.

A `GarageAccessKey` stays `PENDING` while its `GarageClusterConnection` does not exist or is not `READY`, and is retried every 60 seconds. Nothing is created on the backend in that state.

`ERROR` means that the last reconciliation failed, and `message` has the reason: for example the backend cannot be reached, more than one key has the name, another `GarageAccessKey` already manages the key, or a Secret of that name exists that the `GarageAccessKey` does not own. The operator tries again every 60 seconds.

## Adoption

A key that already exists on the backend under the same name is adopted rather than duplicated, and its credentials are written into the Secret. This makes it safe to declare a `GarageAccessKey` for a key that predates the operator, including one that Garage created itself at its start with `--single-node --default-bucket`.

The key that Garage creates with `--default-bucket` is named `default access key`, so use this as `spec.name`. Do not delete that `GarageAccessKey` while Garage starts with `--default-bucket`: the operator deletes the key, and Garage then does not start. It stops with `was deleted in the cluster, cannot add it back`. Adoption also sets `allowCreateBucket` to the spec, so set it to `true` to keep the right of that key to create buckets.

The name is only used to find the key the first time. Once it is recorded in `status.accessKeyId`, the operator addresses the key by that identifier alone: renaming it on the backend does not detach it, and deleting the resource deletes exactly that key. If the recorded key is deleted on the backend, the operator looks for the name again. It adopts a key of that name or creates a new one, and writes the new credentials into the Secret.

Garage does not enforce unique key names, so adoption is refused with `ERROR` when

- more than one key on the backend carries the name, or
- the key is already managed by another `GarageAccessKey` resource.

In both cases nothing is written to the Secret, and deleting the refused resource leaves the existing keys alone.

## Deletion

Unlike [`GarageBucket`](garage-bucket.md), a `GarageAccessKey` has **no reclaim policy**: deleting the resource always deletes the key, and with it every grant the key held. Credentials hold no data, so nothing is lost by removing them, while a key left behind is a live credential nobody is tracking any more. This matches how the sibling PostgreSQL Operator treats roles.

The Secret goes with it, through its owner reference.

If the resource never got as far as creating a key — it stayed `PENDING` because its `GarageClusterConnection`
was missing — deletion completes immediately rather than waiting for a connection that may never appear.

Otherwise a missing or not `READY` `GarageClusterConnection` keeps the resource around until the connection is back, so the key is not silently left behind. The one exception is deleting the **whole namespace**: when Garage is installed in the same namespace, the connection, its admin Secret and Garage itself all go away at once, and waiting for them would keep the namespace in `Terminating` forever. Once the namespace is being deleted and the connection is missing or not `READY`, the resource is released without deleting the key. A backend that lives in another namespace then keeps the key, and it has to be removed there by hand.

## Rotation

There is no rotation trigger yet. To rotate credentials today, delete the `GarageAccessKey` and apply it again: the backend issues a new key and the operator writes the new credentials into the Secret. Clients have to re-read the Secret, and any `GarageBucketAccess` for the key is reconciled back.

Kubernetes collects the old Secret in the background. Until it has, the new `GarageAccessKey` finds a Secret it does not own, reports `ERROR`, and tries again a minute later.
