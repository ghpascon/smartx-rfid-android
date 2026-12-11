#!/usr/bin/env bash
# Build, instala e abre o SmartX License Lab em um dispositivo Android.
# Uso: ./reader_tests/license/install.sh [--serial SERIAL]
#      ANDROID_SERIAL=SERIAL ./reader_tests/license/install.sh
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd -- "$SCRIPT_DIR/../.." && pwd)"
APP_ID="com.smartx.rfid.readertests.license"
ACTIVITY="$APP_ID/.LicenseTestActivity"
SERIAL="${ANDROID_SERIAL:-}"

usage() {
  cat <<'USAGE'
Uso:
  reader_tests/license/install.sh [--serial SERIAL]
  ANDROID_SERIAL=SERIAL reader_tests/license/install.sh

Sem serial explícito, usa o único dispositivo autorizado ou pede para escolher
quando há vários. O script compila, instala e abre o License Lab.
USAGE
}

while (($#)); do
  case "$1" in
    -s|--serial)
      (($# >= 2)) || { echo "Erro: informe o serial depois de $1." >&2; exit 2; }
      SERIAL="$2"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Argumento desconhecido: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

command -v adb >/dev/null 2>&1 || { echo "Erro: adb não encontrado no PATH (instale/configure Android Platform Tools)." >&2; exit 1; }

if [[ -n "$SERIAL" ]]; then
  DEVICE_STATE="$(adb -s "$SERIAL" get-state 2>/dev/null || true)"
  [[ "$DEVICE_STATE" == "device" ]] || {
    echo "Erro: dispositivo '$SERIAL' não está conectado e autorizado para depuração USB." >&2
    adb devices -l
    exit 1
  }
else
  mapfile -t DEVICES < <(adb devices | awk 'NR > 1 && $2 == "device" { print $1 }')
  case "${#DEVICES[@]}" in
    0)
      echo "Erro: nenhum dispositivo Android autorizado foi encontrado." >&2
      echo "Conecte o aparelho, habilite a depuração USB e aceite a autorização RSA." >&2
      adb devices -l
      exit 1
      ;;
    1)
      SERIAL="${DEVICES[0]}"
      ;;
    *)
      echo "Dispositivos Android encontrados:"
      for index in "${!DEVICES[@]}"; do
        model="$(adb -s "${DEVICES[$index]}" shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
        echo "  $((index + 1))) ${DEVICES[$index]}${model:+  ($model)}"
      done
      if [[ ! -t 0 ]]; then
        echo "Erro: escolha um dispositivo com --serial SERIAL ou ANDROID_SERIAL=SERIAL." >&2
        exit 1
      fi
      read -r -p "Selecione [1-${#DEVICES[@]}]: " choice
      [[ "$choice" =~ ^[0-9]+$ && "$choice" -ge 1 && "$choice" -le ${#DEVICES[@]} ]] || {
        echo "Erro: seleção inválida." >&2
        exit 2
      }
      SERIAL="${DEVICES[$((choice - 1))]}"
      ;;
  esac
fi

MODEL="$(adb -s "$SERIAL" shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
echo "▶ Dispositivo selecionado: $SERIAL${MODEL:+ ($MODEL)}"
echo "▶ Compilando e instalando SmartX License Lab..."
(
  cd "$ROOT_DIR"
  ANDROID_SERIAL="$SERIAL" bash ./gradlew :reader_tests:license:installDebug --no-daemon --quiet
)

echo "▶ Abrindo o aplicativo..."
adb -s "$SERIAL" shell am force-stop "$APP_ID"
adb -s "$SERIAL" shell am start -W -n "$ACTIVITY"
echo "✓ SmartX License Lab instalado e aberto em $SERIAL"
