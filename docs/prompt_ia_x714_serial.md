# Prompt: X714 serial (autodetecção por USB 0001:0001) e comandos

Contexto: a lib `smartx-rfid` (repo `smartx-rfid-android`) e o app X-SCAN (`../X-SCAN/rfid-app`).
Regra: o app NÃO tem parâmetro de leitor fixo; tudo vem de `connectionSchemas` / `ReaderParam`.

## Já feito (não refazer)

- `X714SerialTransport.autodetect()` agora procura primeiro a porta cujo dispositivo USB tem
  VID 0x0001 / PID 0x0001 (lê `/sys/class/tty/<porta>/device/../idVendor|idProduct`, sobe até 6 níveis),
  e só depois cai em `ttyACM*` / `ttyUSB*`. O log de conexão diz a porta e o USB ID escolhidos.
- App de teste (`reader_tests/general`): após cada comando (catálogo ou cru) mostra os campos
  `#chave:valor`, os pares `chave=valor` e, se nada vier, as linhas cruas (ex.: `rf_mode`, `rf_modes_info`).

## Tarefas

1. Revisar `X714Transports.kt` (`usbIdOf`, `findByUsbId`, `autodetect`): robustez de sysfs sem permissão,
   portas que não são USB (ttyMT*, ttyGS*) devem ser ignoradas sem erro.
2. Expor `X714Reader.findSerialPort(): String?` (público) para a UI mostrar a porta detectada.
3. Parâmetros opcionais no schema SERIAL: `serial_vid` e `serial_pid` (INT, advanced, padrão 1 e 1)
   para trocar o USB ID sem recompilar; `serial_port` preenchido continua tendo prioridade.
4. Garantir que, ao conectar por serial, o X714 devolve `get_rf_mode`, `rf_modes`, `rf_modes_info` etc.
   com `CommandResult.fields()` corretos (testar no `X714Test`, com transporte falso).
5. Testes unitários: autodetecção por USB ID (injetar um resolvedor de sysfs para teste) e fallback.
6. Atualizar `docs/REFERENCIA_API.md` e `CHANGELOG.md`, bump de versão e publicar (`scripts/publish.sh`).

## Validação

- `./scripts/build.sh` (testes + AAR) e `./scripts/run_test_app.sh --logcat`.
- No app de teste: X714 + SERIAL, deixar `serial_port` vazio, conectar; o log deve mostrar
  "Porta detectada automaticamente: /dev/ttyXXX (USB 0001:0001)". Rodar `get_rf_mode` e `rf_modes_info`.
