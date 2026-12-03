#!/usr/bin/env bash
# Publica a versão atual da lib (config.json) no GitHub Packages.
# Normalmente quem faz isso é o workflow .github/workflows/publish.yml ao criar a tag vX.Y.Z
# (scripts/commit.sh). Use este script para publicar manualmente.
#   ./scripts/publish.sh -> todos os SDKs configurados + lib
set -euo pipefail
source "$(dirname "$0")/_common.sh"

require_gpr_credentials

"$ROOT_DIR/scripts/publish_sdks.sh" --remote

echo "▶ Publicando $LIB_GROUP:$LIB_ARTIFACT:$LIB_VERSION no GitHub Packages..."
gradle :smartx-rfid:testDebugUnitTest :smartx-rfid:publishReleasePublicationToGitHubPackagesRepository
echo "✓ Publicado: $(cfg '.repository.mavenUrl')"
