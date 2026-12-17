# Referência da API SmartX RFID

Esta página resume os pontos públicos que um app normalmente usa. Para configuração Gradle e fluxo completo, consulte [INTEGRACAO_ANDROID.md](INTEGRACAO_ANDROID.md).

## Pacotes principais

| Pacote                       | Uso                                                      |
| ---------------------------- | -------------------------------------------------------- |
| `com.smartx.rfid.manager`    | `ReaderManager`, `ReaderRegistry`, estado do gerenciador |
| `com.smartx.rfid.core`       | interface do leitor, tags, conexão e configuração        |
| `com.smartx.rfid.tags`       | coleta e filtragem de tags                               |
| `com.smartx.rfid.ble`        | permissões e descoberta de dispositivos BLE              |
| `com.smartx.rfid.background` | serviço foreground e compartilhamento do manager         |
| `com.smartx.rfid`            | `SmartxRfid` e versão da biblioteca                      |

## Licenciamento

O pacote `com.smartx.rfid.license` gera pedidos de ativação e valida offline as licenças
emitidas pelo `LicenseManager` Python. A chave pública é lida de `public_license_key` em
`config.json` e incluída no build da biblioteca; a chave privada deve permanecer somente no
emissor Python. Se a chave pública mudar, publique/recompile a biblioteca para distribuir a nova.

```kotlin
val licenseManager = LicenseManager(context)
val requestString = licenseManager.buildLicenseRequestString()
// Envie requestString ao sistema de ativação e receba a string Base64 da licença.
when (val result = licenseManager.loadLicense(licenseString)) {
	is LicenseValidationResult.Valid -> {
		val customer = result.license.attributes["customer"]
		val stillValid = licenseManager.validateLicense()
	}
	is LicenseValidationResult.Invalid -> {
		// result.error identifica assinatura, expiração, dispositivo, formato ou chave.
	}
}
```

`buildLicenseRequestString()` retorna Base64 de JSON com `hardware_id` e `public_key`,
compatível com `LicenseManager.parse_license_request_string()` do Python. O emissor deve usar o
`hardware_id` recebido ao chamar `create_license(..., hardware_id=request["hardware_id"])`.
No Android, o ID é o valor original de `Settings.Secure.ANDROID_ID`, sem hash ou prefixo
(ou `unknown` quando indisponível); esse valor é estável para o escopo Android do usuário/app e
deve ser usado exatamente como recebido. Não use
`LicenseManager.get_hardware_id()` do Python para essa emissão, pois ele identifica a máquina
Python, não o Android.

O verificador aceita o formato existente do Python: Base64 de payload JSON UTF-8, seguido por
`||` e assinatura RSA PKCS#1 v1.5/SHA-256. A assinatura é verificada sobre os bytes originais do
JSON antes da leitura dos campos. A expiração Python sem fuso (`datetime.now().isoformat()`) é
interpretada no fuso local do aparelho; timestamps com fuso também são aceitos.

O app manual de validação pode ser instalado com `./gradlew :reader_tests:license:installDebug`.
Para o fluxo de inicialização bloqueada, persistência privada em `license.txt` e um prompt de integração para outro agente, consulte o [guia de licenciamento Android](LICENCIAMENTO_ANDROID.md).

## Leitores embutidos

Os IDs são estáveis e podem ser usados em `ReaderRegistry.create(...)` e `ReaderManager.findById(...)`:

| ID          | Leitor                  |
| ----------- | ----------------------- |
| `C72`       | Chainway C72            |
| `P80`       | Chainway P80            |
| `CF-H301`   | CF-H301                 |
| `IH25`      | Honeywell IH25          |
| `ZEBRA`     | Zebra                   |
| `TSL1128`   | TSL1128                 |
| `X714`      | UBX X714                |
| `XR2`       | XR2                     |
| `NEWLAND`   | Newland AIDC (SDK 13.1) |
| `SIMULATOR` | Simulador sem hardware  |

```kotlin
val todos: List<IRfidReader> = ReaderRegistry.createAll()
val selecionados = ReaderRegistry.create(listOf("C72", "SIMULATOR"))
val manager = ReaderManager(context, selecionados)
val leitor: IRfidReader? = manager.findById("SIMULATOR")
```

`ReaderRegistry.create(id)` retorna `null` para ID desconhecido. Na forma `create(ids)`, IDs desconhecidos são ignorados e registrados no log Android; uma coleção vazia significa todos os leitores.

## ReaderManager

O `ReaderManager` deve ser compartilhado pelo app enquanto as telas ou serviços precisarem da mesma conexão. Seus membros mais usados:

| Membro                                                | Tipo                             | Descrição                                                                           |
| ----------------------------------------------------- | -------------------------------- | ----------------------------------------------------------------------------------- |
| `readers`                                             | `List<IRfidReader>`              | Instâncias disponíveis                                                              |
| `state`                                               | `StateFlow<ReaderManagerState>`  | Conexão, inventário, configuração e erro                                            |
| `activeReader`                                        | `IRfidReader?`                   | Leitor atualmente conectado                                                         |
| `connectionLog`                                       | `StateFlow<List<String>>`        | Log da tentativa de conexão                                                         |
| `triggerEvents`                                       | `SharedFlow<ReaderTriggerEvent>` | Eventos de gatilho disponíveis durante a vida do processo                           |
| `tags`                                                | `TagCollector`                   | Coletor de tags do leitor ativo                                                     |
| `findById(id)`                                        | função                           | Procura leitor pelo ID                                                              |
| `connect(reader, request, maxAttempts, retryDelayMs)` | suspend                          | Conecta (valida o pedido, aplica `initialConfig`), observa os estados e coleta tags |
| `connect(readerId, request, ...)`                     | suspend                          | Igual, pelo ID do leitor (false se o ID não existir)                                |
| `connectionSchemas(reader/readerId)`                  | `List<ConnectionSchema>`         | Opções de conexão e parâmetros aceitos, para montar a tela dinamicamente            |
| `commands`                                            | `ReaderCommands?`                | Catálogo/execução de comandos do leitor ativo (X714)                                |
| `disconnect()`                                        | suspend                          | Para inventário, desconecta e limpa tags                                            |
| `startInventory()` / `stopInventory()`                | funções                          | Inicia ou para inventário                                                           |
| `toggleInventory()`                                   | função                           | Alterna inventário; retorna se ficou ligado                                         |
| `onTriggerPressed()` / `onTriggerReleased()`          | funções                          | Encaminha eventos do gatilho                                                        |
| `readConfig()` / `applyConfig(config)`                | suspend                          | Lê ou aplica configuração                                                           |
| `clearTags()`                                         | função                           | Limpa as tags consolidadas                                                          |
| `release()`                                           | suspend                          | Desconecta e cancela o escopo do gerenciador; não reutilizar depois                 |

O padrão de `connect()` é até 3 tentativas com 1 segundo entre tentativas (ou `request.maxAttempts`/`request.retryDelayMs`). A conexão deve ser chamada em coroutine.

### Conexão com parâmetros

| Tipo                                                                                   | Descrição                                                                                                                                                                                     |
| -------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `ConnectionRequest(option, address, params, initialConfig, maxAttempts, retryDelayMs)` | Tudo que o app informa para conectar; `withParam`, `withParams`, `toMap()`, `fromMap(...)`, `of(...)`                                                                                         |
| `ConnectionSchema(readerId, option, params)`                                           | Descrição de uma forma de conexão; `defaultRequest(address)`, `groups()`                                                                                                                      |
| `ReaderParam`                                                                          | Parâmetro descrito: `key`, `label`, `type` (`BOOLEAN`, `INT`, `TEXT`, `PASSWORD`, `CHOICE`), `defaultValue`, `options`, `min`/`max`/`unit`, `pattern`, `group`, `advanced`, `validate(valor)` |
| `ParamValues`                                                                          | Valores (texto) com leitura tipada, `withDefaults`, `validate`, `toMap`                                                                                                                       |
| `IRfidReader.connectionParams(option)`                                                 | Parâmetros aceitos pelo leitor para a opção                                                                                                                                                   |
| `IRfidReader.validateConnection(request)`                                              | Mensagens de erro (vazio = ok); o `ReaderManager` chama antes de conectar                                                                                                                     |
| `IRfidReader.commands`                                                                 | `ReaderCommands?`: `catalog`, `execute(id, args)`, `sendRaw`, `lines`                                                                                                                         |

Chaves não informadas usam o `defaultValue` do leitor; `defaultValue = null` significa "não enviar/alterar nada".

### ReaderManagerState

`manager.state` expõe `activeReader`, `connectionState`, `isConnecting`, `isInventorying`, `config` e `lastError`. `isConnected` é uma propriedade derivada de `connectionState == CONNECTED`. Os estados de conexão são `DISCONNECTED`, `CONNECTING`, `CONNECTED` e `ERROR`.

## Tags e coleta

### RfidTag

Cada leitura é representada por `RfidTag`:

| Campo       | Tipo     | Observação                               |
| ----------- | -------- | ---------------------------------------- |
| `epc`       | `String` | EPC da etiqueta                          |
| `rssi`      | `String` | RSSI reportado pelo leitor; padrão vazio |
| `tid`       | `String` | TID, se disponível                       |
| `user`      | `String` | Memória User, se disponível              |
| `antenna`   | `Int`    | Antena reportada; padrão 1               |
| `readCount` | `Int`    | Leituras; padrão 1                       |
| `timestamp` | `Date`   | Horário da leitura                       |

### TagCollector

`manager.tags.tags` é um `StateFlow<List<RfidTag>>` consolidado, deduplicado por EPC. A lista é publicada em intervalos de até aproximadamente 200 ms. Uma releitura do mesmo EPC incrementa `readCount` e atualiza RSSI e timestamp.

`manager.tags.events` é um `SharedFlow<RfidTag>` que emite cada leitura aceita sem esperar a atualização consolidada. Use-o para ações imediatas. Outras propriedades/métodos úteis:

- `count`: total atual de EPCs únicos.
- `snapshot()`: cópia imediata da lista, sem esperar o intervalo de publicação.
- `clear()`: limpa dados consolidados.
- `filter`: filtro aplicado às próximas tags recebidas.

`TagFilter(prefixes = listOf("E200"), minRssi = -80)` aceita apenas EPCs que começam por um dos prefixos (sem diferenciar maiúsculas/minúsculas) e descarta RSSI numérico menor que o mínimo. Uma lista `prefixes` vazia aceita qualquer EPC; RSSI vazio ou não numérico não é descartado por RSSI.

## Conexão

- `ConnectionOption.INTEGRATED`: leitor integrado ao equipamento.
- `ConnectionOption.BLUETOOTH`: dispositivo Bluetooth externo; geralmente requer seleção de dispositivo. O Zebra usa o transporte Bluetooth clássico API3 descrito abaixo, não BLE GATT.
- `ConnectionOption.SERIAL`: serviço serial do equipamento/leitor.
- `ConnectionOption.USB`: leitor Zebra conectado diretamente ao Android por USB host (por exemplo, RFD40); usa `ENUM_TRANSPORT.SERVICE_USB`.
- Para Zebra, `ConnectionOption.INTEGRATED` usa o serviço serial RFID do handheld (`SERVICE_SERIAL`); requer coletor Zebra e serviço RFID/API3 compatível.
- `ConnectionOption.BLUETOOTH` no Zebra usa `ENUM_TRANSPORT.BLUETOOTH` da API3, que procura leitores RFD40/RFD8500/RFD90 já pareados no Android (Bluetooth clássico); emparelhe primeiro nas configurações do sistema. Não é uma conexão BLE GATT.
- `ConnectionRequest(option, address)`: escolha para a conexão; `address` recebe o MAC para BLE.

Cada leitor anuncia `connectionOptions` e `capabilities`. A capability `usesKeyEventTrigger` indica quando o app deve encaminhar `KeyEvent` para `onTriggerPressed()` e `onTriggerReleased()`. `inventoryStateFlow` existe em leitores que podem mudar inventário sem comando do app.

### Segundo plano

`ReaderBackgroundService.start(context, keepCpuAwake = true)` mantém um serviço foreground do tipo `connectedDevice`; o wake lock parcial padrão aumenta a confiabilidade com tela apagada, mas consome bateria. `stop(context)` para o inventário e desconecta o manager fornecido pela `Application`, que deve implementar `ReaderManagerProvider`. Colete `ReaderManager.triggerEvents` num escopo de `Application`/serviço. Os callbacks SDK de IH25, Zebra e TSL1128 são publicados nesse fluxo. `KeyEvent` continua limitado à janela focada e não pode ser encaminhado genericamente ao serviço. Android 13+ pode exigir que o app solicite `POST_NOTIFICATIONS` para exibir a notificação normalmente; o início do serviço deve partir de uma ação explícita enquanto o app está visível.

## Configuração

`ReaderConfig` possui:

- `txPower`: potência em dBm (padrão 30).
- `session`: sessão Gen2 (0 a 3; padrão 1).
- `rssiFilter`: RSSI mínimo configurável no leitor (padrão -120).
- `inventoryMode`: `EPC_ONLY`, `EPC_TID` ou `EPC_TID_USER` (padrão `EPC_TID`). Em modos com TID, tags sem TID não são publicadas (`InventoryMode.accepts(tid)`).
- `region`: região RF; padrão -1 (usar valor padrão do hardware quando aplicável).

Os leitores podem ter limites e suporte diferentes. Confira o retorno booleano de `applyConfig()`; a configuração unificada não garante que todo hardware implemente todos os campos.

## BLE

- `BlePermissions.required()` lista permissões runtime exigidas para a versão do Android.
- `BlePermissions.missing(context)` retorna as permissões ainda não concedidas.
- `BlePermissions.hasAll(context)` verifica se todas foram concedidas.
- `BleScanner(context).scan(timeoutMs, includeBonded)` devolve um `Flow<BleDevice>`; timeout padrão 15 segundos.
- `BleDevice` contém `name`, `address` e `isPaired`.

Solicite permissões no manifesto e em runtime antes de escanear. O fluxo pode reportar o mesmo endereço mais de uma vez; deduplicate por MAC no app.

## Simulator

O leitor `SIMULATOR` implementa o mesmo contrato de conexão, inventário, configuração e gatilho. Após conectar e iniciar inventário, emite uma leitura a cada segundo. Os EPCs começam por `00`, TIDs por `e28000` e o sufixo sequencial começa em 1. É destinado a testes de integração e UI, sem simular características físicas de rádio.
