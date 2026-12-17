#!/usr/bin/env bash
# Descarta TODAS as alterações locais e deixa o repositório igual ao origin/main.
set -euo pipefail

git fetch origin

echo "Alterações locais que serão PERDIDAS:"
git status --short
echo
echo "Arquivos não rastreados que serão REMOVIDOS:"
git clean -fdn
echo
echo "Commits locais que serão PERDIDOS:"
git log --oneline origin/main..HEAD
echo

read -r -p "Digite 'sim' para descartar tudo e igualar ao origin/main: " resposta
if [[ "$resposta" != "sim" ]]; then
    echo "Cancelado."
    exit 1
fi

git reset --hard origin/main
git clean -fd
