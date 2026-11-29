#!/usr/bin/env bash
# Rewrites a CycloneDX dependency list as <output directory>/gradle.lockfile.
#
# OSV-Scanner 2.7.1 reads only the artifact name ("HikariCP") from a Java CycloneDX file when it
# looks up licences, so every one comes back unknown. From a Gradle lockfile it reads the full
# name ("com.zaxxer:HikariCP"). Delete this script once the scanner reads the SBOM correctly.
#
# Usage: sbom-to-lockfile.sh <sbom.cdx.json> <output directory>
set -euo pipefail

sbom="$1"
mkdir -p "$2"

# A component that cannot be rewritten would go unchecked, so it stops the scan instead.
jq -er '
  if (.components | length) == 0 then error("the dependency list is empty") else . end
  | .components[]
  | if ((.purl // "") | startswith("pkg:maven/")) and .group and .name and .version
    then "\(.group):\(.name):\(.version)=sbom"
    else error("cannot scan component: \(.name)")
    end
' "$sbom" | sort -u > "$2/gradle.lockfile"
