# X714 - Manual de Comunicacao

## Visao geral

O X714 recebe comandos pelas interfaces:

- Serial (UART)
- USB CDC (porta virtual)
- BLE
- Ethernet/Telnet (TCP porta 23)

O mesmo parser processa os comandos para todas as interfaces.

## Regras do parser

1. Comandos sao case-insensitive no identificador do comando.
2. Parametros textuais sensiveis (exemplo: SSID, senha Wi-Fi, URL) preservam o texto original apos `:`.
3. Caracteres de controle (`\r`, `\n`, `\0`) sao removidos na entrada.
4. `\t` vira espaco.
5. Caracteres fora de ASCII imprimivel sao descartados.

## Comandos em lote

### Lote geral (multiplos comandos)

No parser atual, o lote geral e separado por novo inicio de comando `#`.

Exemplo valido:

```text
#read:on#clear#buzzer:on
```

### Lote especial do `#set_cmd:`

Dentro de `#set_cmd:` o separador e `|`, e os subcomandos devem ser enviados sem `#`.

Exemplo valido:

```text
#set_cmd:session:1|read_power:30|buzzer:on|start_reading:on
```

## Comandos suportados

### Conectividade e informacoes

| Comando           | Descricao                         | Resposta                                                                            |
| ----------------- | --------------------------------- | ----------------------------------------------------------------------------------- |
| `#ping` ou `ping` | Teste de conectividade            | `#PONG`                                                                             |
| `#get_state`      | Estado de leitura                 | `#READING` ou `#IDLE`                                                               |
| `#get_info`       | Informacoes gerais                | `#NAME:...`, `#BT_MAC:...`, `#ETH_MAC:...`, `#IP:...`, `#VERSION:...`, `#POWER:...` |
| `#get_serial`     | Nome/serial logico do dispositivo | `#SERIAL:...`                                                                       |
| `#restart`        | Reinicia ESP                      | sem resposta (reinicia)                                                             |

### Leitura de tags e buffer

| Comando                      | Descricao                                 | Resposta                                                      |
| ---------------------------- | ----------------------------------------- | ------------------------------------------------------------- |
| `#read:on` ou `readtag on`   | Liga leitura                              | `#READ:ON` (evento, so se o estado mudou) e limpeza de buffer |
| `#read:off` ou `readtag off` | Desliga leitura                           | `#READ:OFF` (evento, so se o estado mudou)                    |
| `#get_tags`                  | Lista EPCs em buffer                      | `#tags:@EPC1@EPC2...` e depois `#TAGS_CLEARED`                |
| `#get_tags_all`              | Lista EPC/TID/ANT/RSSI                    | #tags:@EPC\|TID\|ANT\|RSSI... e depois #TAGS_CLEARED          |
| `#clear`                     | Limpa buffer de tags                      | `#TAGS_CLEARED`                                               |
| `initreadtag:on`             | Habilita leitura automatica no boot/fluxo | `#INIT_READ_TAG:on`                                           |
| `initreadtag:off`            | Desabilita leitura automatica             | `#INIT_READ_TAG:off`                                          |

### Escrita e protecao de tags

| Comando                                      | Descricao                                     | Formato                                                                                           |
| -------------------------------------------- | --------------------------------------------- | ------------------------------------------------------------------------------------------------- |
| `#write:[EPC];[PASSWORD]`                    | Escrita sem filtro                            | `#write:000102030405060708090A0B;12345678`                                                        |
| `#write:[EPC];[PASSWORD];epc;[TARGET]`       | Escrita filtrando por EPC atual               | `#write:...;...;epc;AABB...`                                                                      |
| `#write:[EPC];[PASSWORD];tid;[TARGET]`       | Escrita filtrando por TID                     | `#write:...;...;tid;E280...`                                                                      |
| `#change_password:[EPC];[NEW_PWD];[OLD_PWD]` | Altera senha da tag                           | `#change_password:000102...;ABCD1234;00000000`                                                    |
| `#protected_mode:[EPC];[PASSWORD];[ENABLE]`  | Ativa/desativa modo protegido da tag          | `#protected_mode:000102...;12345678;on`                                                           |
| `#protected_inventory:[ENABLE];[PASSWORD]`   | Inventario protegido global                   | `#protected_inventory:on;12345678` (pode emitir tambem uma linha auxiliar `1 senha` ou `0 senha`) |
| `#get_protected_inventory`                   | Le estado/senha atual do inventario protegido | `#PROTECTED_INVENTORY:...` e `#PROTECTED_INVENTORY_PASSWORD:...`                                  |

Observacoes de validacao:

- `ENABLE`: `on/off` ou `true/false`.
- `#write` valida hex e tamanho multiplo de 4 caracteres para campos hex.
- `#change_password` exige EPC com 24 hex e senhas com 8 hex.

### Operacoes avancadas sobre tags (leitura/escrita de bloco, lock, kill, erase)

Parametros:

- `MEM`: `reserved` (ou `0`), `epc` (`1`), `tid` (`2`), `user` (`3`).
- `ADDR` / `WORDS`: enderecos e quantidades em palavras de 16 bits (decimal).
- `PWD`: senha de acesso com 8 hex (`00000000` se a tag nao tiver senha).
- `TYPE;VALUE`: filtro da tag alvo, `epc;[EPC]` ou `tid;[TID 24 hex]`.
- `AREA` do lock: `kill`, `access`, `epc`, `tid`, `user`.
- `PROTECT` do lock: `open`, `permopen`, `password`, `permlock`.

| Comando                                                              | Descricao                                                    | Resposta                                         |
| -------------------------------------------------------------------- | ------------------------------------------------------------ | ------------------------------------------------ |
| `#read_data:[MEM];[ADDR];[WORDS];[PWD];[TYPE];[VALUE]`               | Le um bloco de memoria da tag                                | `#READ_DATA:OK:[mem];[addr];[hex]`               |
| `#write_block:[MEM];[ADDR];[HEX];[PWD];[TYPE];[VALUE]`               | Escreve bloco (HEX multiplo de 4 chars) em reserved/epc/user | `#TAG_WRITE:OK` ou `#TAG_WRITE:ERROR:[motivo]`   |
| `#erase:[MEM];[ADDR];[WORDS];[PWD];[TYPE];[VALUE]`                   | Apaga (zera) bloco de memoria                                | `#ERASE:OK` ou `#ERASE:ERROR`                    |
| `#lock:[AREA];[PROTECT];[PWD];[TYPE];[VALUE]`                        | Bloqueia/desbloqueia area da tag                             | `#LOCK:OK` ou `#LOCK:ERROR`                      |
| `#kill:[KILL_PWD];[TYPE];[VALUE];confirm`                            | Mata a tag (IRREVERSIVEL)                                    | `#KILL:OK` ou `#KILL:ERROR`                      |
| `#write_lock:[NEW_EPC];[CUR_PWD];[TYPE];[VALUE];[NEW_PWD][;[AREAS]]` | Grava senha + EPC e trava, em sequencia                      | `#WRITE_LOCK:OK` ou `#WRITE_LOCK:ERROR:[motivo]` |

`#write_lock`: `AREAS` e uma lista (`epc`, `access`, `user`, separada por virgula; padrao `epc,access`). Sequencia: grava `NEW_PWD` como access password, grava o EPC novo e aplica lock `password` em cada area (usando `NEW_PWD`). Cada passo responde `#TAG_WRITE:OK`/`#LOCK:OK`; se um passo falhar os seguintes sao cancelados e vem `#WRITE_LOCK:ERROR:step=[n]/[total]`. `NEW_PWD` nao pode ser `00000000`. Para regravar depois: `#lock:epc;open;[NEW_PWD];epc;[NEW_EPC]` (e `access;open` se travou o access) e use `[NEW_PWD]` nos comandos de escrita.

Identificacao da tag: apos cada resposta de operacao de tag (`#READ_DATA`, `#TAG_WRITE`, `#LOCK`, `#KILL`, `#ERASE`, `#TAG_PROTECTED`, inclusive em erro) o firmware emite `#TAG_INFO:op=[op];[step=n/total;action=...;]target=[epc|tid];[epc|tid]=[VALOR];...` (sem senhas), ex.: `#TAG_INFO:op=write_block;target=tid;tid=E2801170200000000000AAAA;mem=user;addr=0;words=2`.

Observacoes:

- `kill` exige `;confirm` no final. `lock` com `permlock` ou `permopen` (permanente/irreversivel) tambem exige `;confirm`.
- Em falha, alem de `#<OP>:ERROR`, e emitida a linha `#READER_ERROR:[cmd]:[status]:[nome]` (com `:[codigo]:[nome]` da tag quando o leitor informa, ex.: senha incorreta, memoria bloqueada).
- O filtro por TID usa mascara sobre a memoria TID da tag (12 bytes).
- Operacoes de tag sao enfileiradas e executadas fora da janela de inventario.

Exemplos:

```text
#read_data:user;0;4;00000000;epc;E2801170200000000000AAAA
#write_block:user;0;11223344;00000000;tid;E2801170200000000000AAAA
#lock:user;password;00000000;epc;E2801170200000000000AAAA
#kill:12345678;epc;E2801170200000000000AAAA;confirm
#erase:user;0;2;00000000;epc;E2801170200000000000AAAA
```

### Parametros de leitura, RF mode e escrita

Salvos em `config.txt`. Os que alteram o setup do modulo (`rf_mode`, `write_retry`, `write_power`, `ant_check`) reaplicam o setup automaticamente.

| Comando                                                                          | Descricao                                                                                                           | Resposta                                                        |
| -------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------- |
| `#rf_mode:[N]`                                                                   | Define o RF mode (padrao `5`); valores validos em `#rf_modes`                                                       | `#RF_MODE:[n]`                                                  |
| `#get_rf_mode`                                                                   | Mostra o valor local e consulta o ativo no modulo                                                                   | `#RF_MODE:[n]` e `#RF_MODE_READER:[n]`                          |
| `#rf_modes`                                                                      | Lista RF modes validos                                                                                              | `#RF_MODES:[n1],[n2],...`                                       |
| `#rf_modes_info`                                                                 | Lista cada RF mode com descricao (modulacao, Tari, LF, codificacao)                                                 | `#RF_MODE_INFO:[n]=[descricao]` por linha e `#RF_MODE_INFO:END` |
| `#read_tid:on/off`                                                               | Inventario le EPC+TID (`on`) ou somente EPC (`off`; chave da tag passa a ser o EPC)                                 | `#READ_TID:on/off`                                              |
| `#q_value:[0-15]`                                                                | Valor Q inicial do inventario                                                                                       | `#Q_VALUE:[n]`                                                  |
| `#inv_target:a/b`                                                                | Target do inventario                                                                                                | `#INV_TARGET:A/B`                                               |
| `#scan_time:[0-255]`                                                             | Tempo de varredura por antena (x100 ms; 0 = minimo)                                                                 | `#SCAN_TIME:[n]`                                                |
| `#inv_mask:[epc/tid/user];[HEX]` ou `#inv_mask:[epc/tid/user];[ADDR_BITS];[HEX]` | Filtro (mascara) no inventario; tamanho em bits calculado pelo HEX (4 bits/caractere); sem ADDR: epc=32, tid/user=0 | `#INV_MASK:[mem];[addr];[hex]`                                  |
| `#inv_mask:off`                                                                  | Remove filtro                                                                                                       | `#INV_MASK:off`                                                 |
| `#get_inventory_config`                                                          | Resumo da configuracao de inventario                                                                                | `#INVENTORY_CONFIG:rf_mode=..;read_tid=..;...`                  |
| `#write_retry:[0-7]`                                                             | Tentativas de escrita do modulo                                                                                     | `#WRITE_RETRY:[n]`                                              |
| `#write_power:auto/[dBm]`                                                        | Potencia dedicada para escrita (`auto` = a de leitura)                                                              | `#WRITE_POWER:auto/[n]`                                         |
| `#ant_check:on/off`                                                              | Verificacao de antena conectada                                                                                     | `#ANT_CHECK:on/off`                                             |
| `#get_reader_config`                                                             | Mostra todos os parametros acima                                                                                    | uma linha por parametro                                         |
| `#get_reader_info`                                                               | Firmware, tipo, faixa de frequencia, potencia e antenas do modulo                                                   | `#READER_INFO:fw=..;type=..;...`                                |
| `#get_temp`                                                                      | Temperatura do modulo                                                                                               | `#TEMPERATURA:[valor]`                                          |
| `#read_interval:[MS]`                                                            | Intervalo minimo entre envios da mesma tag (minimo 50 ms)                                                           | `#READ_INTERVAL:[ms]`                                           |
| `#get_read_interval`                                                             | Le o intervalo de leitura                                                                                           | `#READ_INTERVAL:[ms]`                                           |
| `#get_config`                                                                    | Dump de todas as variaveis configuraveis (sem senhas)                                                               | `#CFG:[chave]=[valor]` por linha e `#CFG:END`                   |

Exemplos:

```text
#read_tid:off
#q_value:6#inv_target:b#scan_time:5
#inv_mask:epc;e280
#rf_mode:5
```

### Potencia, sessao, antena e modo

| Comando                                    | Descricao                                                                   | Resposta                                          |
| ------------------------------------------ | --------------------------------------------------------------------------- | ------------------------------------------------- |
| `#get_power`                               | Le potencia atual da antena 1                                               | `#ANT_POWER:[valor]`                              |
| `#read_power:[VALOR]`                      | Define potencia de leitura global                                           | `#READ_POWER:[valor]` e `#POWER:[valor]`          |
| `readpower:[VALOR]`                        | Alias para potencia de leitura                                              | `#READ_POWER:[valor]`                             |
| `#get_session`                             | Le sessao atual                                                             | `#SESSION:[valor]`                                |
| `#session:[VALOR]`                         | Define sessao                                                               | `#SESSION:[valor]`                                |
| `gen2session:[VALOR]`                      | Alias legacy de sessao                                                      | `#GEN2_SESSION:[valor]`                           |
| `#set_ant:[N],[ATIVO],[POTENCIA],[RSSI]`   | Configura antena                                                            | `#ANT_CONFIGURED:N,on/off,power,rssi`             |
| `#setup_reader`                            | Reinicia sequencia de setup do modulo reader                                | `#SETUP_STARTED` (e depois eventos de setup)      |
| `readmode hid`                             | Saida em modo teclado                                                       | `#READ_MODE:HID`                                  |
| `readmode normal`                          | Saida normal (USB CDC)                                                      | `#READ_MODE:USB`                                  |
| `#buzzer:on` / `#buzzer:off`               | Liga/desliga buzzer                                                         | `#BUZZER:on/off`                                  |
| `#buzzer_pwm:on` / `#buzzer_pwm:off`       | Buzzer passivo (PWM/tom) ou ativo (nivel DC)                                | `#BUZZER_PWM:on/off`                              |
| `#set_buzzer_freq:[100-10000]`             | Frequencia do tom (Hz) quando `buzzer_pwm` ligado                           | `#BUZZER_FREQ:[hz]`                               |
| `#get_buzzer_freq`                         | Le a frequencia do buzzer                                                   | `#BUZZER_FREQ:[hz]`                               |
| `#decode_gtin:on` / `#decode_gtin:off`     | Liga/desliga conversao EPC para GTIN                                        | `#DECODE_GTIN:on/off`                             |
| `#keyboard:on` / `#keyboard:off`           | Liga/desliga envio em teclado HID                                           | `#KEYBOARD:on/off`                                |
| `#always_send:on` / `#always_send:off`     | Forca envio continuo de tags                                                | `#ALWAYS_SEND:on/off`                             |
| `#simple_send:on` / `#simple_send:off`     | Envio simplificado de tag                                                   | `#SIMPLE_SEND:on/off`                             |
| `#simple_send_format:[INICIO];[FIM]`       | Define recorte EPC (fim exclusivo); aceita `rchlo` e `renner` (SKU decimal) | `#SIMPLE_SEND_FORMAT:[inicio];[fim]`              |
| `#get_simple_send_format`                  | Le o formato de envio simplificado                                          | `#SIMPLE_SEND_FORMAT:[inicio];[fim]`              |
| `#gpi_start:on` / `#gpi_start:off`         | Modo GPI controla leitura ou apenas reporta entradas                        | `#GPI_START:on/off`                               |
| `#gpi_stop_delay:[MS]`                     | Delay de parada GPI                                                         | `#GPI_STOP_DELAY:[ms]`                            |
| `#start_reading:on` / `#start_reading:off` | Leitura automatica (tambem liga/desliga a leitura atual)                    | `#START_READING:on/off` (+ evento `#READ:ON/OFF`) |
| `#set_indicator_time:[MS]`                 | Duracao (ms) do buzzer/LED ao ler tag                                       | `#INDICATOR_TIME:[ms]`                            |
| `#get_indicator_time`                      | Le a duracao dos indicadores                                                | `#INDICATOR_TIME:[ms]`                            |
| `#measure_rl:[ANT]`                        | Mede RL com frequencia padrao (915000 kHz)                                  | `#RETURN_LOSS:[ant]:[dB]`                         |
| `#measure_rl:[ANT],[FREQ]`                 | Mede RL em frequencia especifica (kHz)                                      | `#RETURN_LOSS:[ant]:[dB]`                         |

### Prefixo e regravacao assistida

| Comando                 | Descricao                                           | Resposta                |
| ----------------------- | --------------------------------------------------- | ----------------------- |
| `#prefix:[VALOR]`       | Filtro de prefixo para aceitar tags                 | `#PREFIX:[valor]`       |
| `#get_prefix`           | Le prefixo configurado                              | `#PREFIX:[valor]`       |
| `#write_prefix:[VALOR]` | Prefixo de destino para fluxo de regravacao por TID | `#WRITE_PREFIX:[valor]` |
| `#get_write_prefix`     | Le `write_prefix` atual                             | `#WRITE_PREFIX:[valor]` |

### Rede, Wi-Fi e webhook

| Comando                        | Descricao                                                   | Resposta                    |
| ------------------------------ | ----------------------------------------------------------- | --------------------------- |
| `#hotspot:on` / `#hotspot:off` | Liga/desliga hotspot                                        | `#HOTSPOT:ON/OFF`           |
| `#hotspot_name:[NOME]`         | Nome (SSID) do hotspot; vale apos reiniciar; vazio = padrao | `#HOTSPOT_NAME:[nome]`      |
| `#dhcp:on` / `#dhcp:off`       | Liga/desliga DHCP da Ethernet                               | `#DHCP:ENABLED/DISABLED`    |
| `#static_ip:[IP]`              | Define IP estatico                                          | `#STATIC_IP:[ip]`           |
| `#gateway_ip:[IP]`             | Define gateway                                              | `#GATEWAY_IP:[ip]`          |
| `#subnet_mask:[MASK]`          | Define mascara                                              | `#SUBNET_MASK:[mask]`       |
| `#wifi_ssid:[SSID]`            | Define SSID de STA                                          | `#WIFI_SSID:[ssid]`         |
| `#wifi_password:[SENHA]`       | Define senha de STA                                         | `#WIFI_PASSWORD:[senha]`    |
| `#webhook:on` / `#webhook:off` | Liga/desliga envio webhook                                  | `#WEBHOOK:ENABLED/DISABLED` |
| `#webhook_url:[URL]`           | Define URL do webhook                                       | `#WEBHOOK_URL:[url]`        |
| `#webhook_interval:[MS]`       | Intervalo de envio do webhook                               | `#WEBHOOK_INTERVAL:[ms]`    |

### GPIO de saida (GPO)

| Comando               | Descricao           | Resposta        |
| --------------------- | ------------------- | --------------- |
| `#gpo:[N],on`         | Liga saida GPO N    | `#GPO:N,ON`     |
| `#gpo:[N],off`        | Desliga saida GPO N | `#GPO:N,OFF`    |
| `#gpo:[N],true/false` | Alias booleano      | `#GPO:N,ON/OFF` |

### `#set_cmd:` (atalho de multiplas configuracoes)

Formato:

```text
#set_cmd:cmd1|cmd2|cmd3
```

Subcomandos suportados (sem `#` dentro do payload):

- `set_ant:[N],[ATIVO],[POTENCIA],[RSSI]`
- `session:[VALOR]`
- `read_power:[VALOR]`
- `buzzer:on/off`
- `gpi_stop_delay:[MS]`
- `decode_gtin:on/off`
- `start_reading:on/off`
- `gpi_start:on/off`
- `always_send:on/off`
- `simple_send:on/off`
- `simple_send_format:[INICIO];[FIM]`
- `keyboard:on/off`

Observacao importante:

- O firmware atual nao envia `#SET_CMD:OK/NOK` nem `#CMD:...`.
- Cada subcomando responde individualmente com sua propria resposta normal.

## Mensagens emitidas pelo leitor sem pergunta (eventos espontaneos)

Esta secao lista mensagens que podem chegar sem um comando imediato do host.

### Fluxo de tags

| Mensagem                                   | Quando ocorre                                          |
| ------------------------------------------ | ------------------------------------------------------ |
| `#T+@EPC\|TID\|ANT\|RSSI\|on/off`          | Nova leitura de tag em modo normal (`simple_send=off`) |
| `EPC` (recortado pelo formato configurado) | Nova leitura em modo simplificado (`simple_send=on`)   |
| `#ADDED_TO_TARGET_MAP:TID->TARGET`         | Fluxo de `write_prefix` adiciona alvo por TID          |
| `#REMOVED_FROM_TARGET_MAP:TID`             | Tag ja chegou com prefixo alvo e sai do mapa           |

### Estado de leitura e entradas

| Mensagem                 | Quando ocorre                                         |
| ------------------------ | ----------------------------------------------------- |
| `#READ:ON` / `#READ:OFF` | Mudanca de estado da leitura (comando ou logica GPI)  |
| `#IN_1:ON/OFF`           | Mudanca da entrada digital 1 (quando `gpi_start=off`) |
| `#IN_2:ON/OFF`           | Mudanca da entrada digital 2 (quando `gpi_start=off`) |
| `#IN_3:ON/OFF`           | Mudanca da entrada digital 3 (quando `gpi_start=off`) |

### Setup, watchdog e reconexao do reader

| Mensagem                                  | Quando ocorre                                 |
| ----------------------------------------- | --------------------------------------------- |
| `#STEP:[N]`                               | Avanco da maquina de setup do modulo reader   |
| `#ONE_ANT:true/false`                     | Descoberta de configuracao de antena no setup |
| `#SETUP_DONE`                             | Fim do setup do reader                        |
| `#TIMEOUT`                                | Timeout de comunicacao com o reader           |
| `#TRY_CHANGE_BAUDRATE`                    | Tentativa automatica de ajuste de baudrate    |
| `change_baudrate_ok`                      | Baudrate ajustado com sucesso                 |
| `change_baudrate_retry`                   | Nova tentativa de ajuste de baudrate          |
| `change_baudrate_nok`                     | Falha de ajuste, seguido de restart           |
| `#RECONNECT_115200 (x/y)`                 | Tentativa de reconexao no baud atual          |
| `#RECONNECT_FAILED: restart`              | Reconexao esgotada, reinicializando           |
| `#SESSION:[valor]`                        | Sessao reaplicada durante setup               |
| `#NAME:...`, `#VERSION:...`, `#POWER:...` | Informacoes emitidas ao final do setup        |

### Retornos de operacoes de escrita/protecao

| Mensagem                                        | Origem                                                                   |
| ----------------------------------------------- | ------------------------------------------------------------------------ |
| `#TAG_WRITE:OK` / `#TAG_WRITE:ERROR[:motivo]`   | Resultado de `#write` e `#write_block`                                   |
| `#READ_DATA:OK:...` / `#READ_DATA:ERROR`        | Resultado de `#read_data`                                                |
| `#KILL:OK/ERROR`, `#ERASE:OK/ERROR`             | Resultado de `#kill` e `#erase`                                          |
| `#READER_ERROR:[cmd]:[status]:[nome]`           | Detalhe do erro retornado pelo modulo                                    |
| `#LOCK:OK` / `#LOCK:ERROR`                      | Resultado de `#change_password` e `#lock`                                |
| `#TAG_PROTECTED:OK` / `#TAG_PROTECTED:ERROR`    | Resultado de `#protected_mode`                                           |
| `#WRITE_LOCK:OK` / `#WRITE_LOCK:ERROR:[motivo]` | Fim da sequencia de `#write_lock` (`step=n/m` na falha)                  |
| `#TAG_INFO:op=...;target=...`                   | Identificacao da tag alvo, apos cada operacao de tag (inclusive em erro) |
| `#ANT_ERROR:`                                   | Erro de antena retornado pelo modulo reader                              |
| `#TEMPERATURA:[valor]`                          | Telemetria de temperatura do reader                                      |

### Rede/Telnet e telemetria de integracao

| Mensagem                                           | Quando ocorre                                 |
| -------------------------------------------------- | --------------------------------------------- |
| `#CONNECTED`                                       | Cliente conectou no Telnet                    |
| `#BUSY:ONLY_ONE_CLIENT_ALLOWED`                    | Segundo cliente tentou conectar no Telnet     |
| `#DISCONNECTING`                                   | Segundo cliente sera desconectado             |
| `#CONNECTED_CLIENT:[ip]`                           | IP do cliente Telnet que permaneceu conectado |
| `#ERROR:CMD_TOO_LONG`                              | Linha Telnet acima do limite de parser        |
| `Ethernet state: ...`                              | Mudanca de estado da Ethernet                 |
| `WiFi state: connected/disconnected`               | Mudanca de estado do Wi-Fi                    |
| `BLE stopped due to Ethernet connection`           | BLE desligado por conexao Ethernet ativa      |
| `BLE stopped due to WiFi connection`               | BLE desligado por conexao Wi-Fi ativa         |
| `Sending batch N`                                  | Envio de lote webhook                         |
| `Posting HTTP/HTTPS to ...`                        | Inicio de envio webhook                       |
| HTTP code: ... \| Response: ...                    | Resposta HTTP do webhook                      |
| `HTTP POST failed: ...` / `HTTPS POST failed: ...` | Falha no webhook                              |
| `Failed to start HTTP(S) connection`               | Falha de abertura de conexao webhook          |

## Erros e mensagens de fallback

| Mensagem                                                                 | Significado                                                                                                                                                          |
| ------------------------------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `#INVALID_CMD: [comando]`                                                | Comando nao reconhecido pelo parser                                                                                                                                  |
| `#ERROR:Invalid command prefix`                                          | Prefixo invalido para comandos estruturados                                                                                                                          |
| `#ERROR:Missing parameters`                                              | Parametros faltando                                                                                                                                                  |
| `#ERROR:Invalid parameters count`                                        | Quantidade de parametros invalida                                                                                                                                    |
| `#ERROR:Invalid EPC`                                                     | EPC invalido                                                                                                                                                         |
| `#ERROR:Invalid password`                                                | Senha invalida                                                                                                                                                       |
| `#ERROR:Invalid new password`                                            | Nova senha invalida                                                                                                                                                  |
| `#ERROR:Invalid old password`                                            | Senha antiga invalida                                                                                                                                                |
| `#ERROR:Invalid enable parameter`                                        | Parametro de enable invalido                                                                                                                                         |
| `#ERROR:Invalid command format`                                          | Formato invalido (ex.: `#measure_rl`, `#set_ant`, `#gpo`)                                                                                                            |
| `#ERROR:Invalid [parametro] (...)`                                       | Valor fora da faixa em `#rf_mode`, `#q_value`, `#inv_target`, `#scan_time`, `#inv_mask`, `#write_retry`, `#write_power`, `#ant_check`, `#read_tid`, `#read_interval` |
| `#ERROR:Usage #[comando]:...`                                            | Faltam campos em `#read_data`, `#write_block`, `#erase`, `#lock`, `#kill`, `#write_lock`                                                                             |
| `#ERROR:Missing EPC or password`                                         | Parametros obrigatorios ausentes em `#write`                                                                                                                         |
| `#ERROR:Too many separators`                                             | Separadores `;` em excesso em `#write`                                                                                                                               |
| `#ERROR:Invalid target type/value (must be hex and multiple of 4 chars)` | Filtro `epc/tid` invalido em `#write`                                                                                                                                |

## Notas finais

1. O parser interno converte o comando para minusculas antes de validar.
2. Em algumas configuracoes, um comando pode gerar mais de uma linha de resposta.
3. O equipamento pode emitir eventos espontaneos a qualquer momento durante a operacao.
4. O host deve tratar o protocolo como stream de linhas, e nao como request/response estrito.
5. `#read:on`/`#read:off` e `#restart` nao tem resposta direta: o evento `#READ:ON/OFF` so chega se o estado realmente mudou.
6. `#hotspot_name` so vale depois de reiniciar.

## Programa de teste via serial (Python + Poetry)

A pasta `test_program/` tem um validador interativo que envia cada comando, mostra o que foi enviado (`TX`) e recebido (`RX`) e compara com a resposta esperada (PASS/FAIL/SKIP).

```bash
cd test_program
poetry install
poetry run python main.py --port /dev/ttyACM0   # menu interativo
poetry run python main.py --list                 # lista os testes
poetry run python main.py --port /dev/ttyACM0 --run "conn.*,rf.q_value" --yes   # sem perguntas
```

- Menu inicial: executar tudo, escolher grupos, escolher testes, selecionar por expressao (`1,3,5-7`, `g2`, `rf.*`), selecionar tag, alternar filtro EPC/TID, ver configuracao atual, comando livre e resumo.
- Antes de cada teste mostra a descricao, o comando e a resposta esperada e pergunta se deve executar (opcoes: executar, alterar parametros, pular, executar sem perguntar, voltar).
- Testes com tag leem as tags disponiveis (`#read:on`) e deixam escolher uma; o EPC/TID escolhido preenche os comandos.
- A configuracao e lida com `#get_config` no inicio e restaurada depois dos testes que a alteram.
- Testes que alteram a tag ou a rede pedem confirmacao; `kill` e lock permanente exigem digitar `CONFIRMAR`. Em modo `--yes` esses testes sao pulados.
- Relatorio JSON e log completo da sessao (TX/RX) ficam em `test_program/reports/`.
- Use a porta CDC de debug (a mesma que imprime logs) ou a USB CDC; ambas aceitam os mesmos comandos.

---

## Uso na biblioteca Android (SmartX RFID)

O X714 aceita dois transportes com o mesmo protocolo de texto deste manual: `ConnectionOption.BLUETOOTH` (Nordic UART, exige o MAC) e `ConnectionOption.SERIAL` (UART integrada, `/dev/tty*`). Os parâmetros de conexão e o catálogo de comandos (`reader.commands`) estão descritos em [docs/INTEGRACAO_ANDROID.md](docs/INTEGRACAO_ANDROID.md) (passos 5.4 a 5.6) e [docs/REFERENCIA_API.md](docs/REFERENCIA_API.md).
