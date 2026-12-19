# 23. S3 Bucket Configuration: Versioning, No Object Lock, 30-Day Lifecycle

Date: 2026-12-19

## Status

Proposed - the bucket at IONOS still has to be created and checked against it
(§8).

## Context

`storage.type=s3` stores every blob (ADR 0012) in one S3 bucket. The code is
deliberately provider-agnostic (`storage.s3.*`), so how long data survives a
`DELETE` is not decided by the code. The bucket configuration decides it, and
so far nobody had written it down. The bucket is hosted at **IONOS Cloud
Object Storage**, where the server already runs, so one provider and one data
processing agreement cover both. A later move to another provider (Impossible
Cloud was evaluated) is a configuration change and a copy of the current
versions.

Three requirements meet here:

- **Recovery.** A bug in a conditional write (ADR 0011), in the planned
  account purge, or a mistake by the operator must not destroy data at once.
  IONOS offers no backups, snapshots or trash for buckets. Versioning with
  delete markers is the recovery mechanism; IONOS calls replication its backup
  method.
- **Erasure.** Account deletion (plan `account-deletion-and-privacy.md`,
  ADR 0024) promises that a deleted account is gone after a stated time. The
  privacy policy has to name that time, and the bucket must not make it
  longer, or make it impossible.
- **Cost.** Folders are rewritten on every change (ADR 0003, ADR 0011). With
  versioning, each rewrite leaves an old version behind that is billed until
  it is removed.

What IONOS Object Storage offers (from its docs, 2026-12):

- **Bucket types:** *contract-owned* (newer, owned by the contract;
  Frankfurt `eu-central-4`, Berlin `eu-central-3`, Lenexa `us-central-1`) and
  *user-owned* (owned by one user; Frankfurt `eu-central-1`, Berlin
  `eu-central-2`, Logroño `eu-south-2`). IONOS has announced user policies for
  contract-owned buckets.
- **Versioning:** can be turned on in the bucket settings. Once on, it cannot
  be turned off again, only suspended.
- **Object Lock** (Governance or Compliance, optional default retention):
  only when the bucket is created. A bucket created without it can never get
  it. Compliance cannot be shortened or lifted, not even by IONOS.
- **Lifecycle rules:** "Permanently delete noncurrent versions" (days after
  a version stops being current), "Delete expired object delete markers",
  "Delete incomplete multipart uploads" and "Expire current versions".
  - They are set in the console (DCD), the API or the CLI.
  - Only one storage class exists, so there are no transitions.
  - **One rule per prefix.**
  - `NewerNoncurrentVersions` is not supported.
  - "Delete expired object delete markers" cannot be combined with "Expire
    current versions".
- **Access:** an access key inherits all rights of its user, up to five keys
  per user. Separate rights need a separate (technical) user. Bucket policies
  support `Allow`/`Deny` per action, including `s3:DeleteObjectVersion`,
  `s3:PutLifecycleConfiguration`, `s3:PutBucketVersioning` and
  `s3:PutBucketPolicy`. The bucket owner can always read and write the policy.
- **Limits:** 50 million objects per versioned bucket (200 million
  unversioned). 5 GiB per single upload on contract-owned buckets.
- **Known issue:** IONOS documents that uploads from current AWS SDKs fail
  with `InvalidTrailer` unless request checksums are limited to
  `when_required`.
- **Not documented:** conditional writes (`If-None-Match`, `If-Match` on
  `PutObject`). The error code `412 PreconditionFailed` is listed.

## Decision

### 1. Bucket: contract-owned, Frankfurt

The bucket is a **contract-owned** bucket in **Frankfurt (`eu-central-4`,
endpoint `https://s3.eu-central-4.ionoscloud.com`)**:

```properties
storage.type=s3
storage.s3.region=eu-central-4
storage.s3.endpoint=https://s3.eu-central-4.ionoscloud.com
storage.s3.bucket=<bucket>
```

- The bucket belongs to the contract, not to one person's user, and IONOS's
  announced user policies apply to this bucket type.
- Data stays in Germany. The region cannot be changed later; a different
  region means a new bucket.

### 2. Versioning: enabled

Versioning is the backup. An overwrite or a delete keeps the previous version
as a noncurrent version, and the operator can restore it (§6). The
application never sees noncurrent versions: `get`, `exists` and `list` only
see current versions, and `delete` only writes a delete marker. Versioning is
never suspended, because suspended writes replace the previous version
instead of keeping it.

### 3. Object Lock: off

The bucket is created **without** Object Lock. That means no Compliance, no
Governance, no default retention and no legal holds.

- Compliance mode would make erasure impossible until the retention ends, for
  everyone including the operator. That contradicts the right to erasure
  (Art. 17 GDPR) and the deadline in the privacy policy.
- Governance mode protects against an attacker who holds the application's
  key. The restricted application user (§5) gives the same protection without
  making erasure depend on a bypass permission.
- Because Object Lock cannot be removed from a bucket, a bucket that has it
  **must be replaced** (§8). Mentioning it in the privacy policy is not
  enough.

### 4. Lifecycle: noncurrent versions expire after 30 days

The bucket carries exactly this lifecycle configuration. It is kept in the
repository as `ops/s3/lifecycle.json`, and that file is the source of truth.
It is **one** rule, because IONOS allows only one rule per prefix:

```json
{
  "Rules": [
    {
      "ID": "imagey-retention",
      "Status": "Enabled",
      "Filter": { "Prefix": "" },
      "NoncurrentVersionExpiration": { "NoncurrentDays": 30 },
      "Expiration": { "ExpiredObjectDeleteMarker": true },
      "AbortIncompleteMultipartUpload": { "DaysAfterInitiation": 7 }
    }
  ]
}
```

- **`NoncurrentVersionExpiration` 30 days** permanently removes overwritten
  and deleted versions 30 days after they stopped being current. This is the
  backup retention.
- **`ExpiredObjectDeleteMarker`** removes a delete marker once no version is
  left behind it. Otherwise the markers of purged accounts would stay forever
  and count toward the object limit.
- **`AbortIncompleteMultipartUpload`**: `S3BlobStore` writes single-part
  today. The rule only keeps a future multipart upload from leaving billed
  fragments behind.
- There is **no** expiration of current versions (`Expiration.Days`). It
  would delete live data, and IONOS does not allow it together with
  `ExpiredObjectDeleteMarker` anyway.

It is applied with the admin user's key (§5), through the console or with the
AWS CLI:

```bash
aws s3api put-bucket-lifecycle-configuration \
  --endpoint-url "$S3_ENDPOINT" \
  --bucket "$BUCKET" --lifecycle-configuration file://ops/s3/lifecycle.json
```

`$S3_ENDPOINT` and `$BUCKET` are the values of `storage.s3.endpoint` and
`storage.s3.bucket` in production.

### 5. Application user: least privilege

Because an access key always has all rights of its user, the server gets
**its own technical user**. Its key is the one in the deployment environment.

- A bucket policy allows this user `s3:GetObject`, `s3:PutObject`,
  `s3:DeleteObject` and `s3:ListBucket`.
- The same policy explicitly **denies** it `s3:DeleteObjectVersion`,
  `s3:PutLifecycleConfiguration`, `s3:PutBucketVersioning`,
  `s3:PutBucketPolicy` and `s3:BypassGovernanceRetention`.
- An attacker with the server's key can then write delete markers, but cannot
  destroy noncurrent versions, shorten the retention or suspend versioning.
  Only the lifecycle rule removes versions.
- The operator manages the bucket as the contract owner or with a separate
  admin user, whose key the server never holds.
- Whether the `Deny` is enforced for a user of the same contract is not
  documented as a worked example. It is verified in §8.

The policy lives next to the lifecycle as `ops/s3/bucket-policy.json`, with
the principal of the technical user (`arn:aws:iam:::user/<contract>:<uuid>`)
filled in at setup.

### 6. Client: checksums only when required

`BlobStoreProducer` builds the S3 client with `requestChecksumCalculation` and
`responseChecksumValidation` set to `WHEN_REQUIRED`
(`BlobStoreProducer.withS3CompatibleChecksums`).

- Without it, AWS SDK for Java 2.30 and later sends a CRC32 trailer with every
  upload, which IONOS rejects (`InvalidTrailer`).
- `S3BlobStoreTest` runs the storage contract against MinIO with exactly this
  configuration. TLS still protects the payload in transit.

### 7. Restoring

Restoring is an operator task. The application has no API for it.

- `aws s3api list-object-versions --prefix <key>` finds the versions.
- A deleted key comes back by deleting its delete marker
  (`delete-object --version-id <marker>`).
- An overwritten key comes back by copying the old version over the current
  one (`copy-object --copy-source <bucket>/<key>?versionId=<id>`).
- Only versions younger than 30 days can be restored.

### 8. Setup and verification

1. Create the bucket per §1 **without Object Lock**.
2. Turn on versioning.
3. Apply `ops/s3/lifecycle.json`.
4. Create the technical user, its key and the bucket policy (§5).
5. Check the result:

   ```bash
   aws s3api get-bucket-versioning              --endpoint-url "$S3_ENDPOINT" --bucket "$BUCKET"   # expect "Status": "Enabled"
   aws s3api get-object-lock-configuration      --endpoint-url "$S3_ENDPOINT" --bucket "$BUCKET"   # expect ObjectLockConfigurationNotFoundError
   aws s3api get-bucket-lifecycle-configuration --endpoint-url "$S3_ENDPOINT" --bucket "$BUCKET"   # expect ops/s3/lifecycle.json
   ```

6. With the **technical user's** key, `delete-object --version-id` on a test
   object must be refused (`403`). That proves the `Deny` of §5.
7. Run `BlobStoreContractTest` once against a **scratch bucket** configured
   like this one, with the technical user's key. This is mandatory before
   production data moves there, because IONOS does not document conditional
   writes. The test must show that
   - `putIfAbsent` (`If-None-Match: *`) rejects an existing key with `412`,
   - `putIfVersionMatches` (`If-Match`) rejects a stale ETag with `412`,
   - `putIfAbsent` succeeds again on a key whose current version is a delete
     marker.

   If conditional writes are not enforced, IONOS is unsuitable. The folder
   locking (ADR 0011) and every write-once key (ADR 0012) depend on them.

If an existing bucket turns out to have Object Lock:

1. Create a new bucket per this ADR.
2. Copy the current versions over (`aws s3 sync`).
3. Switch `storage.s3.bucket` in a maintenance window.
4. Empty the old bucket as soon as its retention allows.

Until then, the privacy policy has to name the old bucket's retention.

## Rejected

- **Versioning off.** That is the simplest erasure story, but a single bug or
  operator mistake would lose data for good.
- **Object Lock in Compliance mode.** It makes erasure impossible during the
  retention (§3).
- **Object Lock in Governance mode.** It adds nothing over §5, and it cannot
  be removed again if it ever gets in the way.
- **Retention of 90 days or more.** Deleted accounts would stay recoverable
  for up to four months, and that would have to be justified in the privacy
  policy. Bugs are usually noticed within days.
- **Replication as a backup.** IONOS offers replication, but on
  contract-owned buckets cross-region replication is not available yet. A
  second copy would also need its own erasure path. It can be added later with
  the same lifecycle on the destination.
- **User-owned bucket.** It works the same today, but it belongs to one
  person's user, and IONOS's announced user policies are for contract-owned
  buckets.
- **Impossible Cloud.** It is technically equivalent (versioning, lifecycle
  only through the API, Object Lock only at creation). It would mean a second
  provider and a second data processing agreement. It stays an option for
  later.

## Consequences

- **Deadline for erasure.** Data the application deletes is gone at the
  latest about 31 days after the `DELETE`: 30 days, plus counting to the next
  day, plus the eventual removal by the lifecycle. For an account that is 30
  days of grace period plus that, so **about 61 days after the deletion
  request**. This is the figure for the privacy policy. Until then the data
  stays end-to-end encrypted and is only used for restoring.
- **Overwritten data is kept as well.** Every overwritten folder and metadata
  version stays for 30 days too. It is ciphertext and covered by the same
  sentence in the privacy policy.
- **Cost and limits.** Storage grows by roughly 30 days of overwrites. A
  versioned bucket holds at most 50 million objects. Every message and every
  key file is an object, and it is not documented whether noncurrent versions
  count. The object count should be watched; a second bucket per brand would
  halve it.
- **One provider.** Server and storage are both at IONOS: one processor in
  the privacy policy and one data processing agreement.
- **The purge must respect `putIfVersionMatches`.** The guard in
  `putIfVersionMatches` assumes that the application never deletes a key that
  it updates conditionally. The purge (ADR 0024) deletes `account.json`, and
  it must do so only as the last step, after its own conditional write.
- **The configuration lives in the repository.** `ops/s3/lifecycle.json` and
  `ops/s3/bucket-policy.json` are the source of truth. A change to either is a
  change to this ADR and to the privacy policy.
