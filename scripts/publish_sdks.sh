#!/usr/bin/env bash
# Regenera vendor-sdks/repo (repositório Maven dos SDKs de fabricantes) a partir de vendor-sdks/aars.
# Rode sempre que adicionar/atualizar um AAR/JAR em vendor-sdks/aars (e ajustar config.json -> vendorSdks).
#   ./scripts/publish_sdks.sh            -> atualiza vendor-sdks/repo (versionado no git)
#   ./scripts/publish_sdks.sh --remote   -> publica TODOS os SDKs configurados que ainda faltam
set -euo pipefail
source "$(dirname "$0")/_common.sh"

echo "▶ Gerando vendor-sdks/repo..."
gradle :vendor-sdks:publishAllPublicationsToLocalRepoRepository --quiet
echo "✓ vendor-sdks/repo atualizado"

if [[ "${1:-}" == "--remote" ]]; then
  require_gpr_credentials
  require_cmd curl

  # curl também precisa das credenciais que Gradle lê para publicar. No workflow elas vêm
  # do GITHUB_TOKEN; localmente podem vir de ~/.gradle/gradle.properties.
  GITHUB_ACTOR="${GITHUB_ACTOR:-$(sed -n 's/^gpr.user=//p' "$HOME/.gradle/gradle.properties" 2>/dev/null | head -n 1)}"
  GITHUB_TOKEN="${GITHUB_TOKEN:-$(sed -n 's/^gpr.key=//p' "$HOME/.gradle/gradle.properties" 2>/dev/null | head -n 1)}"
  if [[ -z "$GITHUB_ACTOR" || -z "$GITHUB_TOKEN" ]]; then
    echo "Erro: GITHUB_ACTOR/GITHUB_TOKEN (ou gpr.user/gpr.key) são necessários para publicar os SDKs."
    exit 1
  fi
  export GITHUB_ACTOR GITHUB_TOKEN

  MAVEN_URL="$(cfg '.repository.mavenUrl')"
  GROUP_PATH="$(cfg '.vendorSdks.groupId' | tr '.' '/')"
  echo "▶ Conferindo e publicando todos os SDKs configurados em config.json..."

  while IFS=$'\t' read -r artifact version extension; do
    pom_url="${MAVEN_URL%/}/${GROUP_PATH}/${artifact}/${version}/${artifact}-${version}.pom"
    artifact_url="${MAVEN_URL%/}/${GROUP_PATH}/${artifact}/${version}/${artifact}-${version}.${extension}"
    pom_status="$(curl --silent --show-error --location --connect-timeout 15 --max-time 60 \
      --user "$GITHUB_ACTOR:$GITHUB_TOKEN" --output /dev/null --write-out '%{http_code}' \
      "$pom_url")"
    artifact_status="$(curl --silent --show-error --location --connect-timeout 15 --max-time 60 \
      --user "$GITHUB_ACTOR:$GITHUB_TOKEN" --output /dev/null --write-out '%{http_code}' \
      "$artifact_url")"

    if [[ "$pom_status" == "200" && "$artifact_status" == "200" ]]; then
        echo "  ✓ $artifact:$version já está publicado"
    elif [[ "$pom_status" == "404" || "$artifact_status" == "404" ]]; then
        publication="$(printf '%s' "$artifact" | sed 's/[^A-Za-z0-9]/_/g')"
        publication="${publication^}"
        task=":vendor-sdks:publish${publication}PublicationToGitHubPackagesRepository"
        echo "  ▶ Publicando $artifact:$version..."
        gradle "$task"

        pom_status="$(curl --silent --show-error --location --connect-timeout 15 --max-time 60 \
          --user "$GITHUB_ACTOR:$GITHUB_TOKEN" --output /dev/null --write-out '%{http_code}' \
          "$pom_url")"
        artifact_status="$(curl --silent --show-error --location --connect-timeout 15 --max-time 60 \
          --user "$GITHUB_ACTOR:$GITHUB_TOKEN" --output /dev/null --write-out '%{http_code}' \
          "$artifact_url")"
        if [[ "$pom_status" != "200" || "$artifact_status" != "200" ]]; then
          echo "Erro: $artifact:$version não ficou disponível no GitHub Packages (POM HTTP $pom_status, arquivo HTTP $artifact_status)."
          exit 1
        fi
        echo "  ✓ $artifact:$version publicado e verificado"
    else
        echo "Erro: não foi possível verificar $artifact:$version no GitHub Packages (POM HTTP $pom_status, arquivo HTTP $artifact_status)."
        exit 1
    fi
  done < <(jq -r '.vendorSdks.artifacts[] | [.artifactId, .version, .type] | @tsv' "$CONFIG_JSON")

  echo "✓ Todos os SDKs configurados estão disponíveis no GitHub Packages"
fi
