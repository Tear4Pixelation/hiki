#!/usr/bin/env bash
# publish-image.sh: builds the Hiki server's container image from a release archive and (with --push) publishes it as
# ghcr.io/tear4pixelation/hiki-server:<version> and :stable (docs/deploy.md §8 "Updates"). The servers that run the
# Quadlet with AutoUpdate=registry pick :stable up on their next podman-auto-update run.
#
#   hiki/deploy/publish-image.sh                      # the newest archive in hiki/server/build/release, build only
#   hiki/deploy/publish-image.sh --build              # first build the release archive with Gradle
#   hiki/deploy/publish-image.sh --push               # build, then push both tags (needs: podman login ghcr.io)
#   hiki/deploy/publish-image.sh --archive FILE --allow-dev
#
# The image is the archive's own Dockerfile run on the extracted archive: exactly what path A/B users build themselves.
set -euo pipefail

script_name=${0##*/}
die() { printf '%s: %s\n' "$script_name" "$*" >&2; exit 2; }
say() { printf '%s\n' "$*" >&2; }

usage() {
	cat <<'EOF'
Usage: hiki/deploy/publish-image.sh [options]

  --archive FILE     The release archive (default: the newest hiki/server/build/release/hiki-server-*-linux-x64.tar.gz)
  --build            Build the release archive first (./gradlew --no-daemon --max-workers=2 :server:releaseArchiveLinuxX64)
  --push             Push :<version> and :stable to the registry (default: build and tag only)
  --allow-dev        Allow a -dev version to be tagged :stable (refused otherwise)
  --no-stable        Tag and push only :<version>
  --dockerfile FILE  Use this Dockerfile instead of the archive's (e.g. for an archive older than the notices COPY)
  --repository REPO  Default ghcr.io/tear4pixelation/hiki-server (lower case)
  --help, -h         This text
EOF
}

deploy_directory=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
project_directory=$(dirname "$deploy_directory")
repository=ghcr.io/tear4pixelation/hiki-server
archive="" build_first=0 push=0 allow_dev=0 tag_stable=1 dockerfile_override=""

while (($#)); do
	case $1 in
		--archive) archive=${2:?--archive needs a file}; shift 2 ;;
		--build) build_first=1; shift ;;
		--push) push=1; shift ;;
		--allow-dev) allow_dev=1; shift ;;
		--no-stable) tag_stable=0; shift ;;
		--dockerfile) dockerfile_override=${2:?--dockerfile needs a file}; shift 2 ;;
		--repository) repository=${2:?--repository needs a name}; shift 2 ;;
		--help | -h) usage; exit 0 ;;
		*) die "unknown option '$1' (--help lists them)" ;;
	esac
done

command -v podman >/dev/null 2>&1 || die "podman is needed"
[[ $repository =~ ^[a-z0-9]([a-z0-9._/-]*[a-z0-9])?$ ]] || die "registry paths are lower case: '$repository'"

if ((build_first)); then
	[[ -z $archive ]] || die "--build makes its own archive; leave out --archive"
	say "Building the release archive with Gradle..."
	(cd "$project_directory" && ./gradlew --no-daemon --max-workers=2 :server:releaseArchiveLinuxX64)
fi

if [[ -z $archive ]]; then
	archive=$(ls -1 "$project_directory"/server/build/release/hiki-server-*-linux-x64.tar.gz 2>/dev/null | sort -V | tail -1 || true)
	[[ -n $archive ]] || die "no release archive in $project_directory/server/build/release (use --build or --archive FILE)"
fi
[[ -f $archive ]] || die "no archive at $archive"
archive_name=${archive##*/}
[[ $archive_name =~ ^hiki-server-(.+)-linux-x64\.tar\.gz$ ]] || die "'$archive_name' isn't named hiki-server-<version>-linux-x64.tar.gz"
version=${BASH_REMATCH[1]}
[[ $version =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || die "version '$version' isn't a valid image tag"

if ((tag_stable)) && [[ $version == *-dev* ]] && ((!allow_dev)); then
	die "$version is a development version: refusing to tag it :stable (--allow-dev to do it anyway, --no-stable for :$version only)"
fi

work_directory=$(mktemp -d)
trap 'rm -rf -- "$work_directory"' EXIT
tar xzf "$archive" -C "$work_directory"
context="$work_directory/hiki-server-$version-linux-x64"
[[ -x $context/hiki-server && -f $context/Dockerfile ]] || die "$archive_name has no hiki-server-$version-linux-x64/{hiki-server,Dockerfile}"
[[ -f $context/THIRD-PARTY-NOTICES.txt ]] || die "$archive_name has no THIRD-PARTY-NOTICES.txt"
dockerfile="$context/Dockerfile"
if [[ -n $dockerfile_override ]]; then
	[[ -f $dockerfile_override ]] || die "no Dockerfile at $dockerfile_override"
	cp -- "$dockerfile_override" "$context/Dockerfile.override"
	dockerfile="$context/Dockerfile.override"
fi

revision=$(git -C "$project_directory" rev-parse HEAD 2>/dev/null || true)
created=$(date -u +%Y-%m-%dT%H:%M:%SZ)
version_tag="$repository:$version"
stable_tag="$repository:stable"
tags=("$version_tag")
((tag_stable)) && tags+=("$stable_tag")

# OCI labels: only what is true. Hiki has no license yet, so no org.opencontainers.image.licenses; the bundled
# components' licenses are in /opt/hiki/THIRD-PARTY-NOTICES.txt.
labels=(
	--label "org.opencontainers.image.title=Hiki server"
	--label "org.opencontainers.image.description=Hiki's sync and web server (hosted mode), with the web app"
	--label "org.opencontainers.image.version=$version"
	--label "org.opencontainers.image.created=$created"
	--label "org.opencontainers.image.base.name=docker.io/library/debian:stable-slim"
)
[[ -n $revision ]] && labels+=(--label "org.opencontainers.image.revision=$revision")

say "Building $version_tag from $archive_name..."
# --format docker keeps the Dockerfile's HEALTHCHECK in the image (OCI images drop it); --pull refreshes the base.
podman build --pull=newer --format docker --file "$dockerfile" "${labels[@]}" --tag "$version_tag" "$context"

# Checks: it runs, reports the archive's version, and carries the notices.
reported=$(podman run --rm --network none "$version_tag" --version)
[[ $reported == "hiki-server $version "* ]] || die "the image reports '$reported', expected hiki-server $version"
podman run --rm --network none --entrypoint /bin/cat "$version_tag" /opt/hiki/THIRD-PARTY-NOTICES.txt >/dev/null 2>&1 ||
	die "/opt/hiki/THIRD-PARTY-NOTICES.txt is missing in the image (the archive's Dockerfile predates it: --dockerfile $deploy_directory/Dockerfile)"
say "Checked: $reported, THIRD-PARTY-NOTICES.txt present."
if ((tag_stable)); then podman tag "$version_tag" "$stable_tag"; fi

image_id=$(podman image inspect --format '{{.Id}}' "$version_tag")
if ((push)); then
	digest_file="$work_directory/digest"
	for tag in "${tags[@]}"; do
		say "Pushing $tag..."
		podman push --digestfile "$digest_file" "$tag"
	done
	digest=$(cat "$digest_file")
	say ""
	say "Pushed: ${tags[*]}"
	printf '%s@%s\n' "$repository" "$digest"
else
	say ""
	say "Built (not pushed): ${tags[*]}"
	say "Image ID: $image_id (the registry digest is known only after --push)"
	printf '%s\n' "$image_id"
fi
