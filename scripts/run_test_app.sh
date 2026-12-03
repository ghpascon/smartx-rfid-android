#!/usr/bin/env bash
# Instala e abre o app de teste de leitores (reader_tests/general) no dispositivo conectado.
#   ./scripts/run_test_app.sh              -> usa o único dispositivo (ou pergunta se houver vários)
#   ./scripts/run_test_app.sh SERIAL       -> usa o dispositivo indicado
#   ./scripts/run_test_app.sh --logcat     -> depois de abrir, acompanha o log do app
set -euo pipefail
source "$(dirname "$0")/_common.sh"

require_cmd adb

APP_ID="com.smartx.rfid.readertests.general"
ACTIVITY="$APP_ID/.ReaderTestActivity"

SERIAL=""
LOGCAT=0
for arg in "$@"; do
  case "$arg" in
    --logcat) LOGCAT=1 ;;
    *) SERIAL="$arg" ;;
  esac
done

if [[ -z "$SERIAL" ]]; then
  mapfile -t DEVICES < <(adb devices | awk 'NR>1 && $2=="device" {print $1}')
  case "${#DEVICES[@]}" in
    0)
      echo "Erro: nenhum dispositivo conectado (verifique o cabo e a depuração USB; 'adb devices')."
      exit 1 ;;
    1)
      SERIAL="${DEVICES[0]}" ;;
    *)
      echo "Vários dispositivos conectados:"
      for i in "${!DEVICES[@]}"; do
        model="$(adb -s "${DEVICES[$i]}" shell getprop ro.product.model | tr -d '\r')"
        echo "  $((i + 1))) ${DEVICES[$i]}  $model"
      done
      read -rp "Escolha [1-${#DEVICES[@]}]: " choice
      [[ "$choice" =~ ^[0-9]+$ && "$choice" -ge 1 && "$choice" -le ${#DEVICES[@]} ]] || { echo "Escolha inválida."; exit 1; }
      SERIAL="${DEVICES[$((choice - 1))]}" ;;
  esac
fi

MODEL="$(adb -s "$SERIAL" shell getprop ro.product.model | tr -d '\r')"
echo "▶ Dispositivo: $SERIAL ($MODEL)"

echo "▶ Instalando app de teste..."
ANDROID_SERIAL="$SERIAL" gradle :reader_tests:general:installDebug --quiet

echo "▶ Abrindo $ACTIVITY"
adb -s "$SERIAL" shell am force-stop "$APP_ID"
adb -s "$SERIAL" shell am start -n "$ACTIVITY" >/dev/null
echo "✓ App aberto em $SERIAL"

if [[ "$LOGCAT" -eq 1 ]]; then
  echo "▶ Logcat (Ctrl+C para sair)"
  PID=""
  for _ in 1 2 3 4 5; do
    PID="$(adb -s "$SERIAL" shell pidof "$APP_ID" | tr -d '\r' || true)"
    [[ -n "$PID" ]] && break
    sleep 1
  done
  if [[ -n "$PID" ]]; then
    adb -s "$SERIAL" logcat --pid="$PID"
  else
    echo "Não foi possível obter o PID do app."
    exit 1
  fi
fi
