# Changelog

Formato baseado em [Keep a Changelog](https://keepachangelog.com/). Este arquivo é atualizado por `scripts/commit.sh`.

## [1.5.0]

- Conexão com parâmetros em todos os leitores: `ReaderParam`, `ParamValues`, `ConnectionRequest` (com `params`, `initialConfig`, `maxAttempts`, `retryDelayMs`, `toMap`/`fromMap`) e `ConnectionSchema`; `ReaderManager.connectionSchemas(...)` e `connect(readerId, request)`.
- X714: modos Bluetooth e serial integrada, parâmetros de setup (RF, buzzer, rede, webhook, etc.) e catálogo completo de comandos (`reader.commands`).
- Parâmetros de conexão para CF-H301, IH25, TSL1128, Newland, Zebra, XR2 e P80.

## [1.0.0] - 2026-11-06

- Primeira versão: contrato `IRfidReader`, `ReaderManager`, `TagCollector`, `BleScanner` e drivers C72, CF-H301, IH25, Zebra, TSL1128, X714 e XR2.
