#!/usr/bin/env bash
set -euo pipefail

fail() {
  echo "$*" >&2
  exit 1
}

mode=$1
release_version=$2
requested_snapshot=$3
output=$4
repository_url=$5
tag="v$release_version"
project_name=${6:?Missing project name}
action_dir=$(cd "$(dirname "$0")/.." && pwd)

[[ $GITHUB_REF == refs/heads/main ]] || fail "Publish only from main."
base=$(git rev-parse HEAD)
[[ $base == "$GITHUB_SHA" && -z $(git status --porcelain) ]] || fail "Expected a clean dispatch revision."
key=${JRELEASER_GPG_SECRET_KEY:-}
unset JRELEASER_GPG_SECRET_KEY
current_version=$(env -u JRELEASER_GPG_PASSPHRASE ./mvnw -B -ntp -q -N help:evaluate \
  -Dexpression=project.version -DforceStdout -Dstyle.color=never)
previous_tag=$(git describe --first-parent --match 'v[0-9]*' --abbrev=0 "$base" 2>/dev/null || true)
next_snapshot=$(env -u JRELEASER_GPG_PASSPHRASE java "$action_dir/src/main/java/com/pembana/release/ReleasePlan.java" \
  "$mode" "$current_version" "$release_version" "$requested_snapshot" "$output" "$repository_url" "$previous_tag")
if [[ $mode == snapshot ]]; then
  printf 'revision=%s\nversion=%s\n' "$base" "$current_version" >> "$GITHUB_OUTPUT"
  exit 0
fi
printf 'Next development version `%s`\n\n' "$next_snapshot" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
if git show-ref --verify --quiet "refs/tags/$tag"; then
  fail "Tag $tag already exists."
fi
if git show-ref --verify --quiet refs/heads/release-next; then
  fail "The local release-next branch already exists."
fi

# Use a temporary keyring and derive the Git identity from the signing key.
[[ -n $key ]] || fail "Set JRELEASER_GPG_SECRET_KEY."
export GNUPGHOME
GNUPGHOME=$(mktemp -d)
trap 'gpgconf --kill gpg-agent; rm -rf "$GNUPGHOME"' EXIT
printf '%s' "$key" | gpg --batch --import
unset key
key_info=$(gpg --batch --with-colons --fingerprint --list-secret-keys)
[[ $(grep -c '^sec:' <<< "$key_info") == 1 ]] || fail "Supply exactly one private key."
fingerprint=$(awk -F: '$1 == "fpr" { print $10; exit }' <<< "$key_info")
uid=$(awk -F: '$1 == "uid" { print $10; exit }' <<< "$key_info")
printf -v identity '%b' "$uid"
uid_pattern='^(.+)[[:blank:]]+<([^<>[:space:]]+@[^<>[:space:]]+)>$'
[[ $identity =~ $uid_pattern && -n $fingerprint ]] || fail "Use a key with a Name <email> primary identity."
git config user.name "${BASH_REMATCH[1]}"
git config user.email "${BASH_REMATCH[2]}"
git config user.signingkey "$fingerprint"
cat > "$GNUPGHOME/gpg" <<'GPG'
#!/usr/bin/env bash
exec gpg --batch --pinentry-mode loopback --passphrase-fd 3 "$@" 3<<<"${JRELEASER_GPG_PASSPHRASE:-}"
GPG
chmod 700 "$GNUPGHOME/gpg"
export GIT_CONFIG_COUNT=2 GIT_CONFIG_KEY_0=gpg.program GIT_CONFIG_VALUE_0="$GNUPGHOME/gpg"
export GIT_CONFIG_KEY_1=gpg.format GIT_CONFIG_VALUE_1=openpgp

set_version() {
  env -u JRELEASER_GPG_PASSPHRASE ./mvnw -B -ntp -Pversions versions:set \
    "-DnewVersion=$1" -DgenerateBackupPoms=false
}

cp "$output/release.md" CHANGELOG.md
set_version "$release_version"
git add -u -- CHANGELOG.md ':(glob)**/pom.xml'
git commit -S -m "chore(release): prepare $release_version"
git tag -s "$tag" -m "$project_name $release_version"
git verify-commit HEAD
git verify-tag "$tag"

cp "$output/snapshot.md" CHANGELOG.md
set_version "$next_snapshot"
git add -u -- CHANGELOG.md ':(glob)**/pom.xml'
git commit -S -m "chore(release): begin $next_snapshot"
git verify-commit HEAD
git branch release-next HEAD
git bundle create "$output/release.bundle" "refs/tags/$tag" refs/heads/release-next "^$base"
rm "$output/release.md" "$output/snapshot.md"
printf 'revision=%s\nversion=%s\ntag=%s\n' "$(git rev-parse "$tag^{commit}")" "$release_version" "$tag" >> "$GITHUB_OUTPUT"
