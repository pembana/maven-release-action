# Pembana Maven Release Action

Prepare signed Git releases, verify tested Maven artifacts and publish to Maven Central with JReleaser.

The two reusable workflows surround the project's own CI. A project can keep its
runtime matrix, compatibility checks and coverage gates. The signing job consumes
the files produced by CI. All publication runs start manually on `main` and
default to a dry run.

## Prepare the project

- Use a Maven wrapper, a root `pom.xml` at `X.Y.Z-SNAPSHOT`, an ignored `target/`
  directory and a `CHANGELOG.md` with one `## Unreleased` section.
- Provide a `versions` profile for `versions:set` and a `publication` profile
  that stages a clean Maven deploy into the local file repository
  `target/staging-deploy` at the root. Disable Maven GPG signing in this profile.
- Configure JReleaser at the root with in-memory PGP signing, POM checks,
  `mavenCentral.sonatype` for releases and `nexus2.snapshot-deploy` for
  snapshots. Both read the staging directory above. The workflows use
  [JReleaser staged deployments](https://jreleaser.org/guide/latest/reference/deploy/maven/maven-central.html#_staged_deployments)
  and have been tested locally with 1.27.0.
- Create `.github/release/artifacts.properties`. All artifacts share a group
  and version. A root POM is always included. Each extra module must live in
  a direct subdirectory named for its artifact ID. List its expected JAR
  suffixes, including classifiers.

```properties
groupId=org.example
root=example-parent
example-core=.jar -sources.jar -javadoc.jar
example-data=.jar -sources.jar -javadoc.jar -tests.jar
```

For a single JAR project, use `root=example-core` and keep just the
`groupId`, `root` and `example-core` entries.

## Configure GitHub.com

In each **calling repository**, open **Settings → Secrets and variables →
Actions** and add these **repository secrets**. The shared action repository
needs no signing key or Portal token.

| Name | Value |
| --- | --- |
| `JRELEASER_GPG_PUBLIC_KEY` | ASCII-armored public key published to a Central-supported keyserver |
| `JRELEASER_GPG_SECRET_KEY` | Matching ASCII-armored private key with one primary key |
| `JRELEASER_GPG_PASSPHRASE` | Private key passphrase |
| `JRELEASER_NEXUS2_USERNAME` | Central Portal token username for live publication |
| `JRELEASER_NEXUS2_PASSWORD` | Central Portal token password for live publication |

Register the public key with the GitHub account that has verified its primary
`Name <email>` identity. The workflow signs both commits, the annotated tag
and the Maven files. Allow the built-in GitHub token to advance `main`,
create `v*` tags and publish GitHub releases. Only those two jobs use write
access.

## Connect the workflows

Replace every `SHARED_REVISION` below with the **same reviewed commit SHA**
of this repository. Update the repository guard and project name.
The reusable jobs check out their own code at the
[called workflow revision](https://docs.github.com/en/actions/reference/workflows-and-actions/contexts#example-usage-of-job-context-workflow-identity).
The caller passes only the named repository secrets. Dry runs withhold the
Portal token. The build matrix receives no release secrets. Restrict write
access and review workflow changes because other workflows in the repository
can also use [repository secrets](https://docs.github.com/en/actions/reference/security/secure-use).

### Caller in `.github/workflows/release.yml`

```yaml
name: Maven publication

on:
  workflow_dispatch:
    inputs:
      mode:
        description: Publish a release or the current development snapshot
        type: choice
        options: [release, snapshot]
        required: true
        default: release
      release-version:
        description: Release version (e.g. 1.0.0-M1). Leave both version fields blank in snapshot mode.
        type: string
      next-snapshot-version:
        description: Next development version. Blank keeps the current snapshot for milestones and RCs. Required for stable releases.
        type: string
      dry-run:
        description: Verify and sign without uploading to Central, pushing refs or publishing notes
        type: boolean
        required: true
        default: true

permissions:
  contents: read

concurrency:
  group: maven-publication
  cancel-in-progress: false

jobs:
  prepare:
    name: Prepare publication from main
    if: github.repository == 'owner/example' && github.ref == 'refs/heads/main'
    uses: pembana/maven-release-action/.github/workflows/prepare.yml@SHARED_REVISION
    secrets:
      JRELEASER_GPG_SECRET_KEY: ${{ inputs.mode == 'release' && secrets.JRELEASER_GPG_SECRET_KEY || '' }}
      JRELEASER_GPG_PASSPHRASE: ${{ inputs.mode == 'release' && secrets.JRELEASER_GPG_PASSPHRASE || '' }}
    with:
      project-name: Example
      mode: ${{ inputs.mode }}
      release-version: ${{ inputs.release-version }}
      next-snapshot-version: ${{ inputs.next-snapshot-version }}

  compatibility:
    name: Verify and stage
    needs: prepare
    uses: ./.github/workflows/maven.yml
    with:
      release-artifact-id: ${{ needs.prepare.outputs.artifact-id }}
      release-tag: ${{ needs.prepare.outputs.tag }}
      publication-revision: ${{ needs.prepare.outputs.revision }}

  publish:
    needs: [prepare, compatibility]
    permissions:
      contents: write
    uses: pembana/maven-release-action/.github/workflows/publish.yml@SHARED_REVISION
    secrets:
      JRELEASER_GPG_SECRET_KEY: ${{ secrets.JRELEASER_GPG_SECRET_KEY }}
      JRELEASER_GPG_PASSPHRASE: ${{ secrets.JRELEASER_GPG_PASSPHRASE }}
      JRELEASER_GPG_PUBLIC_KEY: ${{ secrets.JRELEASER_GPG_PUBLIC_KEY }}
      JRELEASER_NEXUS2_USERNAME: ${{ !inputs.dry-run && secrets.JRELEASER_NEXUS2_USERNAME || '' }}
      JRELEASER_NEXUS2_PASSWORD: ${{ !inputs.dry-run && secrets.JRELEASER_NEXUS2_PASSWORD || '' }}
    with:
      project-name: Example
      mode: ${{ inputs.mode }}
      dry-run: ${{ inputs.dry-run }}
      revision: ${{ needs.prepare.outputs.revision }}
      version: ${{ needs.prepare.outputs.version }}
      tag: ${{ needs.prepare.outputs.tag }}
      artifact-id: ${{ needs.prepare.outputs.artifact-id }}
```

### Project CI in `.github/workflows/maven.yml`

Accept the three string inputs above under `on.workflow_call.inputs`.
Use a full checkout with `fetch-depth: 0` and `persist-credentials: false`.
Before building, restore a release in **every** job that tests the candidate.

```yaml
- uses: pembana/maven-release-action/checkout@SHARED_REVISION
  if: inputs.release-artifact-id != ''
  with:
    artifact-id: ${{ inputs.release-artifact-id }}
    tag: ${{ inputs.release-tag }}
    revision: ${{ inputs.publication-revision }}
- name: Confirm publication revision
  if: inputs.publication-revision != ''
  env:
    REVISION: ${{ inputs.publication-revision }}
  run: test "$(git rev-parse HEAD)" = "$REVISION"
```

When `publication-revision` is set, run `./mvnw -B -ntp -Ppublication clean deploy`
in one Java 21 build. After its checks, upload `target/staging-deploy/` with
`actions/upload-artifact` using the name `staging-${{ inputs.publication-revision }}`,
`if-no-files-found: error` and `overwrite: true` for retries. Keep ordinary
push and pull request builds on `clean verify`.

## Run and recover

1. Dispatch with **dry-run** checked. In `snapshot` mode leave both versions
   empty. In `release` mode, add changes under `## Unreleased` first. The
   release base must match the current POM. For a milestone or RC such as
   `1.0.0-M1` or `1.0.0-RC1`, leave `next-snapshot-version` blank to reuse
   `1.0.0-SNAPSHOT` or specify a later snapshot. For a stable release such
   as `1.0.0`, enter a later snapshot such as `1.0.1-SNAPSHOT`. The run
   summary shows the resolved next version.
2. Review the prepared notes, CI results, revision and `signed-*` artifact.
   The [composite action](action.yml) invokes JReleaser in dry-run mode,
   then checks the full file list, POMs, signatures, checksums, snapshot
   timestamps and release ZIP as applicable. Evidence is kept for 30 days.
   A dry run uses placeholder Central credentials and leaves remote refs alone.
3. Dispatch again on the reviewed tip with **dry-run** unchecked. A live
   snapshot ends after upload. For a release, the workflow waits for Central
   validation, pushes the two commits and tag atomically, publishes the
   recorded deployment ID, then creates the GitHub release. Milestones and
   release candidates are marked as prereleases.
4. After an upload failure, inspect [Central](https://central.sonatype.com/publishing/deployments)
   before retrying. If the branch advanced, discard the unused deployment and
   start from the new tip. For failures after validation, use **Re-run failed
   jobs** to retain the deployment ID and Git bundle. Keep the signed tag if
   it has already been pushed.

## Develop

Use JDK 21, Git, GnuPG with `gpgv`, Bash, OpenSSL and Zip. The Java tools run
directly from source and require no external runtime libraries.

```sh
./mvnw -B -ntp clean verify
bash src/test/smoke.sh
```

The smoke test generates a disposable key, prepares signed refs, pushes twice
to a local bare repository and tests rejection of modified artifacts. It needs
no GitHub or Central credentials. Sign contributions with `git commit -S`.
