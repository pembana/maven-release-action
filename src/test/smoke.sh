#!/usr/bin/env bash
# Exercise Git, GnuPG and the source launcher without network access or real credentials.
set -euo pipefail
action=$(pwd)
work=$(mktemp -d)
export GNUPGHOME="$work/gnupg"
trap 'gpgconf --kill gpg-agent; rm -rf "$work"' EXIT
mkdir -m 700 "$GNUPGHOME"
gpg --batch --pinentry-mode loopback --passphrase '' --quick-generate-key \
  'Test Release <release@example.invalid>' rsa2048 sign 1d
export JRELEASER_GPG_PUBLIC_KEY JRELEASER_GPG_SECRET_KEY JRELEASER_GPG_PASSPHRASE=''
JRELEASER_GPG_PUBLIC_KEY=$(gpg --armor --export)
JRELEASER_GPG_SECRET_KEY=$(gpg --armor --export-secret-keys)

git init -q --initial-branch=main "$work/project"
cd "$work/project"
git config user.name 'Test Release'
git config user.email 'release@example.invalid'
git config gpg.format openpgp
# Keep this fixture independent of Maven downloads. Simulate only the two version commands.
cat > mvnw <<'WRAPPER'
#!/usr/bin/env bash
set -eu
for arg in "$@"; do
  case "$arg" in
    help:evaluate) cat pom.xml; exit ;;
    -DnewVersion=*) echo "${arg#*=}" > pom.xml; exit ;;
  esac
done
exit 1
WRAPPER
chmod +x mvnw
echo 1.0.0-SNAPSHOT > pom.xml
printf '## Unreleased\n\nFirst release\n' > CHANGELOG.md
git add mvnw pom.xml CHANGELOG.md
git commit -q -S -m 'Start fixture'
git clone --bare -q . "$work/remote.git"
git remote add origin "$work/remote.git"
base=$(git rev-parse HEAD)
export GITHUB_SHA="$base" GITHUB_REF=refs/heads/main GITHUB_OUTPUT="$work/outputs"
# A blank next version for a milestone must restore the original snapshot.
git clone -q . "$work/milestone"
(
  cd "$work/milestone"
  export GITHUB_OUTPUT="$work/milestone-outputs" GITHUB_STEP_SUMMARY="$work/summary"
  bash "$action/scripts/prepare.sh" release 1.0.0-M1 "" "$work/milestone-refs" https://example.invalid/project Fixture
  test "$(git show v1.0.0-M1:pom.xml)" = 1.0.0-M1
  test "$(git show release-next:pom.xml)" = 1.0.0-SNAPSHOT
  test "$(git log -1 --format=%s release-next)" = "chore(release): begin 1.0.0-SNAPSHOT"
  grep -Fx 'Next development version `1.0.0-SNAPSHOT`' "$GITHUB_STEP_SUMMARY"
)

bash "$action/scripts/prepare.sh" release 1.0.0 1.0.1-SNAPSHOT "$work/refs" https://example.invalid/project Fixture
git bundle verify "$work/refs/release.bundle"
test "$(git show v1.0.0:pom.xml)" = 1.0.0
test "$(git show release-next:pom.xml)" = 1.0.1-SNAPSHOT
git switch -q --detach v1.0.0
grep -Fx "revision=$(git rev-parse HEAD)" "$GITHUB_OUTPUT"
bash "$action/scripts/push.sh" "$base" v1.0.0
bash "$action/scripts/push.sh" "$base" v1.0.0
test "$(git --git-dir="$work/remote.git" rev-parse main)" = "$(git rev-parse release-next)"

# Build the layout produced for a single-module Maven Central release.
staging=target/staging-deploy
module="$staging/org/example/sample"
prefix="$module/1.0.0/sample-1.0.0"
bundle_dir=target/jreleaser/deploy/mavenCentral/sonatype
mkdir -p "$module/1.0.0" "$bundle_dir"
printf 'groupId=org.example\nroot=sample\nsample=.jar\n' > artifacts.properties
echo metadata > "$module/maven-metadata.xml"
cp pom.xml "$prefix.pom"
echo library > "$prefix.jar"

checksums() {
  local file=$1 algorithm
  shift
  for algorithm in "$@"; do
    openssl dgst "-$algorithm" "$file" | awk '{print $NF}' > "$file.$algorithm"
  done
}
checksums "$module/maven-metadata.xml" md5 sha1
for file in "$prefix.pom" "$prefix.jar"; do
  checksums "$file" md5 sha1 sha256 sha512
  gpg --batch --armor --detach-sign "$file"
done
(cd "$staging" && zip -q "../../$bundle_dir/test-bundle.zip" org/example/sample/1.0.0/*)
verify() {
  java "$action/src/main/java/com/pembana/release/VerifyPublication.java" 1.0.0 artifacts.properties
}
expect_failure() {
  if verify > "$work/verification.log" 2>&1; then
    echo "Unexpectedly accepted $1" >&2
    exit 1
  fi
  grep -F "$1" "$work/verification.log"
}
verify
echo extra > "$module/unexpected"
expect_failure 'Unexpected staged file'
mv "$module/unexpected" "$work/extra"
echo broken > "$prefix.jar.sha256"
expect_failure 'Incorrect sha256'
echo altered > "$prefix.jar"
checksums "$prefix.jar" md5 sha1 sha256 sha512
expect_failure 'Bad signature'
gpg --batch --yes --armor --detach-sign "$prefix.jar"
expect_failure 'Bundle mismatch'
