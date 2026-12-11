# Guia de integração: criando um app Android com a SmartX RFID

Este guia mostra, passo a passo, como usar a biblioteca para fazer um app que **escolhe um leitor, conecta, lê tags e encerra a conexão**. Todo o fluxo passa por uma única classe, o `ReaderManager`; o app nunca chama diretamente os SDKs dos fabricantes.

Para consultar cada classe e campo em detalhe, veja a [referência da API](REFERENCIA_API.md).
Para validar licenças emitidas pelo Python e bloquear o app antes da ativação, veja o [guia de licenciamento Android](LICENCIAMENTO_ANDROID.md).

## Visão geral do fluxo

```mermaid
flowchart LR
    A[1. Dependência] --> B[2. Manifest]
    B --> C[3. Criar ReaderManager]
    C --> D[4. Escolher leitor]
    D --> E[5. Conectar]
    E --> F[6. Observar tags]
    F --> G[7. Iniciar/parar inventário]
    G --> H[8. Desconectar]
```

| Passo | O que você faz                             | API principal                            |
| ----- | ------------------------------------------ | ---------------------------------------- |
| 1     | Adiciona a biblioteca ao projeto           | Gradle                                   |
| 2     | Ajusta o manifesto e as permissões         | `AndroidManifest.xml`                    |
| 3     | Cria um `ReaderManager` para o app inteiro | `ReaderManager`, `ReaderRegistry`        |
| 4     | Lista e escolhe o leitor                   | `manager.readers`, `findById`            |
| 5     | Conecta (integrado ou Bluetooth)           | `manager.connect`, `ConnectionRequest`   |
| 6     | Recebe estado e tags                       | `manager.state`, `manager.tags`          |
| 7     | Inicia/para a leitura (botão ou gatilho)   | `startInventory`, `onKeyDown`, `onKeyUp` |
| 8     | Ajusta potência/filtros e desconecta       | `applyConfig`, `TagFilter`, `disconnect` |

## Requisitos

- Android com `minSdk 26` ou superior (veja o passo 1 se for usar o leitor **Zebra**).
- JDK 17 e Android Gradle Plugin 8.x.
- Kotlin e coroutines (a biblioteca já traz `kotlinx-coroutines-android`).
- Token do GitHub com permissão `read:packages` (o GitHub Packages exige autenticação até para baixar).
- Para leitores BLE, permissões Bluetooth declaradas e concedidas em runtime.

Os exemplos usam a versão `1.3.4`. Confira a última versão publicada na página do pacote antes de integrar.

---

## Passo 1. Adicionar a biblioteca ao projeto

### 1.1 Repositório Maven

No `settings.gradle.kts` do app (ou `settings.gradle`, em Groovy), inclua o repositório ao lado de `google()` e `mavenCentral()`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://maven.pkg.github.com/ghpascon/smartx-rfid-android")
            credentials {
                username = providers.gradleProperty("gpr.user").orNull
                    ?: System.getenv("GITHUB_ACTOR")
                password = providers.gradleProperty("gpr.key").orNull
                    ?: System.getenv("GITHUB_TOKEN")
            }
        }
    }
}
```

Guarde as credenciais em `~/.gradle/gradle.properties` (arquivo da sua máquina, fora do projeto). **Nunca** coloque o token no controle de versão:

```properties
gpr.user=SEU_USUARIO_GITHUB
gpr.key=SEU_TOKEN_COM_READ_PACKAGES
```

Em CI, use secrets protegidos expostos como `GITHUB_ACTOR` e `GITHUB_TOKEN`.

### 1.2 Dependência

No `build.gradle.kts` do módulo `app`:

```kotlin
dependencies {
    implementation("com.smartx.rfid:smartx-rfid:1.3.4")

    // Usados nos exemplos deste guia
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.4")
    implementation("androidx.activity:activity-ktx:1.9.1")
}
```

Os SDKs dos fabricantes vêm como dependências transitivas; **não** copie AARs para o app.

No `gradle.properties` do app, habilite o Jetifier (necessário para as bibliotecas legadas do SDK TSL):

```properties
android.enableJetifier=true
```

### 1.3 Ajustes de merge do manifesto (SDK Zebra)

O SDK da Zebra, incluído na biblioteca, declara `minSdk 29` e um `android:label` próprio. Se o build do app falhar em `processDebugMainManifest`, aplique:

```xml
<!-- AndroidManifest.xml do app -->
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <!-- Só necessário se o app tiver minSdk < 29. O leitor ZEBRA só funciona no Android 10+. -->
    <uses-sdk tools:overrideLibrary="com.zebra.rfid.api3" />

    <application
        android:label="@string/app_name"
        tools:replace="android:label"
        ... >
```

Alternativa à linha `uses-sdk`: usar `minSdk 29` no app.

---

## Passo 2. Declarar permissões

A biblioteca já declara no próprio manifesto (e o Gradle as inclui no app): `INTERNET`, `BLUETOOTH`, `BLUETOOTH_ADMIN`, `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN` e `ACCESS_FINE_LOCATION` (esta só até a API 30).

| Tipo de leitor                                           | Permissão em runtime?                                                                             |
| -------------------------------------------------------- | ------------------------------------------------------------------------------------------------- |
| Integrado (C72, P80, XR2, NEWLAND) e `SIMULATOR`         | Não                                                                                               |
| Bluetooth (IH25, ZEBRA, TSL1128, X714, CF-H301, NEWLAND) | Sim: `BLUETOOTH_SCAN` e `BLUETOOTH_CONNECT` no Android 12+; localização no Android 11 ou anterior |

A solicitação em runtime está no [passo 5.3](#53-leitor-bluetooth).

---

## Passo 3. Criar o ReaderManager

O `ReaderManager` guarda a conexão e as tags lidas. Crie **uma instância por processo**, na classe `Application`, para que telas e serviços compartilhem o mesmo leitor:

```kotlin
class RfidApplication : Application() {

    lateinit var readerManager: ReaderManager
        private set

    override fun onCreate() {
        super.onCreate()
        readerManager = ReaderManager(
            context = this,
            // Somente os leitores que o seu app suporta:
            readers = ReaderRegistry.create(listOf("SIMULATOR", "C72", "P80", "ZEBRA"))
        )
    }
}
```

Registre a classe no manifesto:

```xml
<application
    android:name=".RfidApplication"
    ... >
```

Sem argumento de leitores, `ReaderManager(context)` cria todos os leitores embutidos. Os IDs válidos estão na [referência da API](REFERENCIA_API.md#leitores-embutidos); para listá-los em código, use `SmartxRfid.supportedReaderIds()`.

Em qualquer tela, acesse a instância:

```kotlin
val manager = (application as RfidApplication).readerManager
```

---

## Passo 4. Escolher o leitor

`manager.readers` traz os leitores disponíveis. Cada um informa o que precisa:

```kotlin
manager.readers.forEach { reader ->
    reader.readerId                 // "C72", "ZEBRA"... (estável)
    reader.displayName              // "Chainway C72" (para exibir ao usuário)
    reader.isBle                    // true: precisa escolher um dispositivo Bluetooth
    reader.connectionOptions        // INTEGRATED, BLUETOOTH, SERIAL
    reader.capabilities             // gatilho por tecla, reconexão automática...
}

// Ou direto pelo ID:
val reader = manager.findById("P80") ?: return
```

Se o app for dedicado a um só equipamento, fixe o ID. Se for genérico, mostre `displayName` em uma lista (`Spinner`, `RecyclerView`, etc.) e guarde o ID escolhido para reconectar depois (salvando-o em `SharedPreferences` ou `DataStore`).

---

## Passo 5. Conectar

`manager.connect(...)` é uma função **suspensa**: chame-a em uma coroutine (`lifecycleScope` ou `viewModelScope`). Por padrão tenta conectar até 3 vezes, com 1 segundo entre as tentativas. Ao conectar, ela lê e reaplica a configuração do leitor, publica o leitor em `manager.activeReader` e começa a coletar as tags.

Retorna `true` se conectou. Em caso de falha, veja `manager.state.value.lastError` e o log de conexão em `manager.connectionLog`.

### 5.1 Leitor integrado (C72, P80, XR2, NEWLAND) e simulador

```kotlin
lifecycleScope.launch {
    val reader = manager.findById("P80") ?: return@launch
    val ok = manager.connect(reader)
    if (!ok) {
        showError(manager.state.value.lastError)
        // manager.connectionLog.value: linhas de diagnóstico da tentativa
    }
}
```

### 5.2 Mostrar o log da conexão (opcional)

```kotlin
lifecycleScope.launch {
    manager.connectionLog.collect { linhas ->
        logTextView.text = linhas.joinToString("\n")
    }
}
```

### 5.3 Leitor Bluetooth

Fluxo: pedir permissões, procurar dispositivos, o usuário escolher um e o app conectar com o endereço MAC.

**a) Permissões em runtime**

```kotlin
class ReaderActivity : AppCompatActivity() {

    private val bluetoothPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result.values.all { it }) startScan() else showError("Permissão Bluetooth negada")
        }

    private fun ensureBlePermissionsAndScan() {
        val missing = BlePermissions.missing(this)
        if (missing.isEmpty()) startScan()
        else bluetoothPermissions.launch(missing.toTypedArray())
    }
}
```

**b) Procurar dispositivos**

O scan dura 15 segundos por padrão, pode incluir dispositivos já pareados e pode repetir o mesmo endereço. Deduplique por `address`:

```kotlin
private val found = linkedMapOf<String, BleDevice>()

private fun startScan() {
    found.clear()
    lifecycleScope.launch {
        BleScanner(this@ReaderActivity).scan().collect { device ->
            found[device.address] = device          // evita duplicatas
            adapter.submit(found.values.toList())   // atualiza a lista na tela
        }
    }
}
```

`BleDevice` tem `name`, `address` e `isPaired`. Também é possível filtrar pelo nome no app, para mostrar apenas os dispositivos do modelo escolhido.

**c) Conectar no dispositivo escolhido**

```kotlin
private fun connectTo(reader: IRfidReader, device: BleDevice) {
    lifecycleScope.launch {
        val request = ConnectionRequest(
            option = ConnectionOption.BLUETOOTH,
            address = device.address
        )
        val ok = manager.connect(reader, request)
        if (!ok) showError(manager.state.value.lastError)
    }
}
```

O leitor **Zebra** aceita `ConnectionOption.USB`, `ConnectionOption.INTEGRATED` e `ConnectionOption.BLUETOOTH`. Para o RFD40 conectado por cabo, selecione `USB` (API3 `SERVICE_USB`) e conecte o leitor ao USB host do Android; conectá-lo à porta USB do computador não o torna acessível ao app no celular. `INTEGRATED` usa o serviço RFID serial do handheld (`SERVICE_SERIAL`) e requer um coletor Zebra compatível. No Bluetooth, a API3 procura leitores Zebra já pareados no Android (não usa BLE GATT); emparelhe o RFD40 nas configurações Bluetooth do sistema e selecione o dispositivo pareado no app. O **NEWLAND** aceita `INTEGRATED` (PDA Newland, porta serial) e `BLUETOOTH` (leitor externo, exige o MAC). Quando `reader.connectionOptions` tiver mais de uma opção, pergunte ao usuário qual usar.

### 5.4 Conectar passando parâmetros (qualquer leitor, sem hard code)

Cada leitor declara os parâmetros que aceita ao conectar. O app lê o esquema, monta a tela e devolve os valores no `ConnectionRequest`; nada precisa ser fixo no app.

```kotlin
// 1) Descobrir o que o leitor aceita (uma entrada por opção de conexão)
val schemas: List<ConnectionSchema> = manager.connectionSchemas("X714")
val serial = schemas.first { it.option.id == "serial" }
serial.groups().forEach { (grupo, params) ->      // agrupa por tela/seção
    params.filter { !it.advanced }.forEach { p ->
        // p.key, p.label, p.type (BOOLEAN/INT/TEXT/PASSWORD/CHOICE), p.defaultValue,
        // p.options, p.min/max/unit, p.description, p.pattern, p.multiline
    }
}

// 2) Montar o pedido com os valores escolhidos (chaves ausentes usam o padrão)
val request = serial.defaultRequest()
    .withParam("serial_port", "/dev/ttyS1")
    .withParam("serial_baud", 115200)
    .copy(
        initialConfig = ReaderConfig(txPower = 25, session = 1), // aplicada ao conectar
        maxAttempts = 3, retryDelayMs = 1000
    )

// 3) Conectar (valida os parâmetros antes; erros ficam em state.lastError)
val ok = manager.connect("X714", request)
```

Para persistir a escolha do usuário: `request.toMap()` devolve um `Map<String, String>` (SharedPreferences/DataStore/JSON) e `ConnectionRequest.fromMap(mapa, reader.connectionOptions)` o restaura. O mapa pode conter senhas (ex.: `wifi_password`): proteja o armazenamento.

Parâmetros de conexão dos leitores:

| Leitor                          | Parâmetros                                     |
| ------------------------------- | ---------------------------------------------- |
| IH25, TSL1128, NEWLAND, CF-H301 | `connect_timeout_ms`; CF-H301 também `mtu`     |
| ZEBRA                           | `unique_tag_report`, `handheld_trigger_events` |
| XR2                             | `power_on_delay_ms`, `configure_scan_keys`     |
| P80                             | `release_scan_keys`                            |
| C72, SIMULATOR                  | nenhum                                         |
| X714                            | ver 5.5                                        |

### 5.5 X714: Bluetooth ou serial integrada

O X714 aceita `ConnectionOption.BLUETOOTH` (exige o MAC) e `ConnectionOption.SERIAL` (UART integrada do coletor, sem dispositivo). O protocolo de texto é o mesmo ([commands.md](../commands.md)). Parâmetros principais (a lista completa vem de `manager.connectionSchemas("X714")`):

- Transporte: `connect_timeout_ms`, `setup_timeout_ms`, `wait_setup_done`; BLE `ble_mtu`; serial `serial_port` (vazio = automático), `serial_baud` (115200), `serial_configure`, `command_interval_ms` (opções seriais avançadas).
- Inventário (BLE e serial): `rf_mode` (5), `read_tid` (ligado), `q_value` (4), `inv_target` (`a`), `scan_time` (0) e `inv_mask` (avançado; vazio = `off`, exemplo `epc;e280`).
- Serial automática: sem `serial_port`, procura a porta USB cujo VID é 1 e PID é 1; se não localizar, lista as portas com acesso e usa a única porta disponível. Se houver várias, envia apenas `#ping` e escolhe a que responder `#pong`; os detalhes ficam no log de conexão.
- Configuração atual do leitor: `manager.readDeviceInfo()` (ou `reader.readDeviceInfo()`) executa `#get_reader_info` e `#get_config` e devolve chave → valor (`rf_mode`, `read_tid`, `q_value`, `inv_target`, `scan_time`, `inv_mask`, versão...). Após conectar, esses campos podem ser ajustados na requisição; alterações posteriores podem usar `reader.commands`.
- Leitor fixo (sempre enviado, sem opção de alterar; `X714ConnectionParams.FIXED_COMMANDS`): envio simplificado desligado, `always_send` ligado, teclado HID e GTIN desligados, leitura automática e GPI do leitor desligados, inventário protegido desligado, hotspot ligado, webhook desligado, buzzer ligado e prefixo limpo. Potência e sessão vêm do `ReaderConfig`; qualquer outro ajuste (RF, rede, escrita) é feito pelo catálogo `reader.commands`.

A UART interna não tem uma permissão runtime Android própria: o acesso a `/dev/tty*` depende das permissões Linux e da política SELinux do aparelho. `X714Reader.listSerialPorts()` lista as portas candidatas.

Serial por USB host: com `serial_port` vazio e um dispositivo USB VID 1 / PID 1 conectado, o transporte usa [usb-serial-for-android](https://github.com/mik3y/usb-serial-for-android) (CDC-ACM) e o Android exibe a janela de autorização USB (aguarda 30 s). Sem esse dispositivo, cai na UART nativa descrita acima. O log lista os dispositivos USB (VID/PID/permissão) e se o aparelho tem USB host. Requisitos: `<uses-feature android:name="android.hardware.usb.host" android:required="false" />` (já declarado pela biblioteca; use `true` apenas se o app só deve ser instalado em aparelhos com USB host) e o repositório `maven { url = uri("https://jitpack.io") }` no `settings.gradle` do app, usado para baixar `com.github.mik3y:usb-serial-for-android`.

### 5.6 Comandos do leitor (catálogo dinâmico)

Leitores com protocolo de comandos (X714) expõem `reader.commands` (`manager.commands` para o ativo): `catalog` (`ReaderCommandSpec` com id, grupo, parâmetros tipados e se é perigoso), `execute(id, args)`, `sendRaw(texto)` e `lines` (respostas e eventos). Assim o app monta menus de diagnóstico sem conhecer o protocolo:

```kotlin
val cmds = manager.commands ?: return
val r = cmds.execute("read_power", mapOf("value" to 28))
if (!r.ok) showError(r.error)
val info = cmds.execute("get_info").fields()   // name, version, bt_mac...
cmds.execute("kill", mapOf("kill_pwd" to "12345678", "type" to "epc", "value" to epc, "confirm" to true)) // irreversível: exige confirm (veja o catálogo para os parâmetros)
```

### 5.7 Reconexão automática

Se `reader.capabilities.supportsAutoReconnect` for `true`, o app pode guardar o ID (e, em BLE, o MAC) do último leitor e conectar de novo ao abrir. Quando for `false` (como no Zebra), peça ao usuário para escolher novamente.

---

## Passo 6. Acompanhar estado e tags

Colete os fluxos respeitando o ciclo de vida da tela, com `repeatOnLifecycle`:

```kotlin
lifecycleScope.launch {
    repeatOnLifecycle(Lifecycle.State.STARTED) {

        // 1) Estado geral (conexão, inventário, erro)
        launch {
            manager.state.collect { s ->
                s.connectionState   // DISCONNECTED, CONNECTING, CONNECTED, ERROR
                s.isConnected
                s.isConnecting
                s.isInventorying    // true enquanto está lendo
                s.activeReader      // leitor conectado (ou null)
                s.config            // configuração atual do leitor
                s.lastError         // mensagem do último erro
            }
        }

        // 2) Lista consolidada por EPC (ideal para a tela)
        launch {
            manager.tags.tags.collect { lista: List<RfidTag> ->
                adapter.submit(lista)
                totalTextView.text = "${lista.size} tags"
            }
        }

        // 3) Cada leitura, imediatamente (ideal para bipe/vibração/contador)
        launch {
            manager.tags.events.collect { tag: RfidTag ->
                beep()
            }
        }
    }
}
```

**Diferença entre os dois fluxos de tags**

| Fluxo                 | Entrega                                                   | Use para                         |
| --------------------- | --------------------------------------------------------- | -------------------------------- |
| `manager.tags.tags`   | Lista sem repetições (por EPC), atualizada a cada ~200 ms | Listas e contadores na interface |
| `manager.tags.events` | Toda leitura aceita, sem espera                           | Bipe, vibração, regras imediatas |

Cada `RfidTag` traz `epc`, `tid`, `user`, `rssi`, `antenna`, `readCount` (quantas vezes foi lida) e `timestamp`.

Também há `manager.tags.count` (EPCs únicos), `manager.tags.snapshot()` (cópia imediata da lista) e `manager.clearTags()` (limpa a lista, por exemplo no botão "Nova contagem").

---

## Passo 7. Iniciar e parar a leitura

### 7.1 Por botão na tela

```kotlin
startButton.setOnClickListener {
    if (!manager.startInventory()) showError("Conecte um leitor antes de iniciar")
}
stopButton.setOnClickListener { manager.stopInventory() }

// Ou um único botão que alterna:
toggleButton.setOnClickListener { manager.toggleInventory() }
```

`startInventory()` retorna `false` se não houver leitor conectado ou se ele não iniciar. O estado atual fica em `manager.state.value.isInventorying`.

### 7.2 Pelo gatilho físico

Há dois comportamentos, dependendo do leitor (`reader.capabilities.usesKeyEventTrigger`):

| Leitor                          | Como o gatilho funciona                                         | O que o app faz                                         |
| ------------------------------- | --------------------------------------------------------------- | ------------------------------------------------------- |
| C72, P80, XR2, NEWLAND (`true`) | O botão chega à janela focada como tecla Android (`KeyEvent`)   | Encaminhar as teclas ao manager (abaixo)                |
| IH25, ZEBRA, TSL1128 (`false`)  | O SDK/protocolo informa o estado do gatilho                     | O manager atualiza inventário e publica `triggerEvents` |
| Outros modelos (`false`)        | Não implica que exista um evento físico de gatilho implementado | Verifique o suporte específico do adapter               |

Para os leitores de gatilho por tecla, encaminhe os eventos na Activity. Ignore as repetições da tecla segurada:

```kotlin
override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    val handled = when (event.action) {
        KeyEvent.ACTION_DOWN ->
            event.repeatCount == 0 && manager.onKeyDown(event.keyCode)
        KeyEvent.ACTION_UP ->
            manager.onKeyUp(event.keyCode)
        else -> false
    }
    return handled || super.dispatchKeyEvent(event)
}
```

Comportamento "segurou, lê; soltou, para": `onKeyDown` inicia a leitura e `onKeyUp` para.

- `onKeyDown(keyCode)` e `onKeyUp(keyCode)` só reagem às teclas listadas em `reader.capabilities.triggerKeyCodes` (no P80: `131, 139, 280, 291, 293, 294, 295, 311`) e retornam `true` quando tratam a tecla. As demais teclas passam direto.
- A tecla recebida é registrada no Logcat com a tag `ReaderManager`, o que ajuda a descobrir o código do botão do seu aparelho.
- Se a lista `triggerKeyCodes` do leitor estiver vazia, qualquer tecla é tratada como gatilho, e você pode chamar `manager.onTriggerPressed()` / `onTriggerReleased()` diretamente.

> Há um app de teste geral em `reader_tests/general`: lista dinamicamente todos os leitores do `ReaderRegistry`, conecta (inclusive BLE), ajusta a configuração e lê pelo botão da tela ou pelo gatilho, mostrando as teclas recebidas e as tags lidas. Instale com `./gradlew :reader_tests:general:installDebug`.

### 7.3 Eventos e leitura em segundo plano

Para continuar mantendo a conexão e receber callbacks do SDK com a tela fora de foco, o app deve manter o mesmo `ReaderManager` numa `Application`, implementar `ReaderManagerProvider` e iniciar `ReaderBackgroundService` enquanto a Activity ainda está visível. O serviço exibe uma notificação persistente e mantém o processo em primeiro plano:

```kotlin
class MyApplication : Application(), ReaderManagerProvider {
    override val readerManager: ReaderManager by lazy { ReaderManager(this) }
}

// Depois da ação explícita de conectar, ainda com a Activity visível:
ReaderBackgroundService.start(this, keepCpuAwake = true)

// Para encerrar a sessão (o serviço também desconecta o leitor):
ReaderBackgroundService.stop(this)
```

Colete eventos com um escopo pertencente à `Application` ou ao serviço, não ao ciclo de vida da tela:

```kotlin
applicationScope.launch {
    (application as ReaderManagerProvider).readerManager.triggerEvents.collect { event ->
        if (event.pressed) onReaderTriggerPressed(event.readerId)
        else onReaderTriggerReleased(event.readerId)
    }
}
```

O serviço mantém o processo/conexão e expõe os callbacks de SDK recebidos por IH25, Zebra e TSL1128 pelo fluxo `triggerEvents`. `keepCpuAwake = true` (padrão) mantém um partial wake lock enquanto a sessão está ativa para permitir processamento com a tela apagada; isso aumenta o consumo de bateria. Passe `false` se preferir economia, aceitando que a entrega em sono profundo pode atrasar. **Isso não transforma `KeyEvent` em evento de serviço**: Android entrega teclas à janela focada, então C72/P80/XR2/Newland não podem ser acionados em background por esse caminho genérico. Para esses modelos é necessário suporte do fabricante (broadcast/SDK de gatilho em background) ou manter o app em primeiro plano. O serviço também não impede encerramento forçado do app, reinicialização ou restrições específicas do fabricante; teste no aparelho-alvo.

---

## Passo 8. Configuração, filtros e desconexão

### 8.1 Configuração do leitor

```kotlin
lifecycleScope.launch {
    val atual: ReaderConfig? = manager.readConfig()

    val aplicou = manager.applyConfig(
        ReaderConfig(
            txPower = 25,                                   // potência em dBm
            session = 1,                                    // sessão Gen2: 0 a 3
            rssiFilter = -70,                               // ignora tags mais fracas
            inventoryMode = ReaderConfig.InventoryMode.EPC_TID, // EPC_ONLY, EPC_TID ou EPC_TID_USER
        )
    )
    if (!aplicou) showError("O leitor não aceitou a configuração")
}
```

Nem todo hardware suporta todos os campos; confira o retorno de `applyConfig()`. O parâmetro `region` só vale para o C72 (`-1` usa o padrão do hardware).

**Modo de leitura (`inventoryMode`)**: todos os leitores aceitam `EPC_ONLY` (só o EPC) e `EPC_TID` (EPC e TID). Em `EPC_TID` o TID chega no campo `tid` na mesma leitura do EPC e a tag que não devolve o TID **não é publicada**; em `EPC_ONLY` o `tid` fica vazio. Como cada SDK entrega isso:

| Leitor   | `EPC_ONLY`              | `EPC_TID`                                                                                                                                |
| -------- | ----------------------- | ---------------------------------------------------------------------------------------------------------------------------------------- |
| C72, P80 | `setEPCMode()`          | `setEPCAndTIDMode()` (TID na mesma leitura)                                                                                              |
| XR2      | `setQueryMode(0)`       | `setQueryMode(1)`                                                                                                                        |
| IH25     | `read(option)`          | `read(TID_BANK, option)` (TID anexado à leitura)                                                                                         |
| ZEBRA    | inventário simples      | sequência de acesso com leitura do banco TID (se o leitor não suportar, cai para EPC)                                                    |
| TSL1128  | Fast ID desligado       | Fast ID ligado                                                                                                                           |
| NEWLAND  | dado embutido desligado | dado embutido = banco TID (12 bytes)                                                                                                     |
| CF-H301  | inventário do EPC       | o inventário com TID do protocolo devolve o TID no lugar do EPC; por isso o TID é lido internamente e a tag só é publicada com EPC e TID |
| X714     | ignora o TID da linha   | descarta linhas sem TID (filtro no app)                                                                                                  |

### 8.2 Filtro de tags no app

```kotlin
manager.tags.filter = TagFilter(
    prefixes = listOf("E200", "3008"),  // só EPCs que começam assim (sem diferenciar maiúsculas)
    minRssi = -80                       // descarta RSSI numérico menor que -80
)
```

O filtro vale para as próximas tags recebidas. Lista `prefixes` vazia aceita qualquer EPC.

### 8.3 Desconectar

```kotlin
lifecycleScope.launch {
    manager.disconnect()   // para o inventário, desconecta e limpa as tags
}
```

Como o `ReaderManager` pertence à `Application`, **não** chame `release()` ao fechar uma tela. Use `release()` só quando o gerenciador não for mais reutilizado: ele desconecta e cancela o escopo interno.

Sem modo background, pare a leitura quando a tela sair de primeiro plano. Se o usuário habilitou o serviço background, **não** chame `stopInventory()` em `onPause()`; pare e desconecte quando ele encerrar explicitamente a sessão:

```kotlin
override fun onPause() {
    manager.stopInventory()
    super.onPause()
}
```

---

## Exemplo completo

Um app mínimo com um `Spinner` de leitores, botões Conectar/Ler/Desconectar, contador e lista de EPCs. Use `SIMULATOR` para testar sem hardware.

**`activity_reader.xml`**

```xml
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical"
    android:padding="16dp">

    <Spinner android:id="@+id/readerSpinner"
        android:layout_width="match_parent" android:layout_height="wrap_content" />

    <Button android:id="@+id/connectButton"
        android:layout_width="match_parent" android:layout_height="wrap_content"
        android:text="Conectar" />

    <Button android:id="@+id/readButton"
        android:layout_width="match_parent" android:layout_height="wrap_content"
        android:text="Iniciar leitura" android:enabled="false"
        android:focusable="false" />

    <Button android:id="@+id/clearButton"
        android:layout_width="match_parent" android:layout_height="wrap_content"
        android:text="Limpar" android:focusable="false" />

    <TextView android:id="@+id/statusText"
        android:layout_width="match_parent" android:layout_height="wrap_content"
        android:paddingTop="8dp" />

    <ListView android:id="@+id/tagList"
        android:layout_width="match_parent" android:layout_height="0dp"
        android:layout_weight="1" />
</LinearLayout>
```

**`ReaderActivity.kt`**

```kotlin
class ReaderActivity : AppCompatActivity() {

    private val manager by lazy { (application as RfidApplication).readerManager }
    private lateinit var tagAdapter: ArrayAdapter<String>

    private lateinit var readerSpinner: Spinner
    private lateinit var connectButton: Button
    private lateinit var readButton: Button
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_reader)

        readerSpinner = findViewById(R.id.readerSpinner)
        connectButton = findViewById(R.id.connectButton)
        readButton = findViewById(R.id.readButton)
        statusText = findViewById(R.id.statusText)

        // 4. Escolher o leitor
        readerSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            manager.readers.map { it.displayName }
        )

        tagAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1)
        findViewById<ListView>(R.id.tagList).adapter = tagAdapter

        // 5. Conectar / desconectar
        connectButton.setOnClickListener {
            lifecycleScope.launch {
                if (manager.state.value.isConnected) {
                    manager.disconnect()
                } else {
                    val reader = manager.readers[readerSpinner.selectedItemPosition]
                    // Para leitores BLE, veja o passo 5.3 (permissões, scan e MAC)
                    manager.connect(reader)
                }
            }
        }

        // 7. Iniciar/parar leitura
        readButton.setOnClickListener { manager.toggleInventory() }
        findViewById<Button>(R.id.clearButton).setOnClickListener { manager.clearTags() }

        // 6. Observar estado e tags
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { manager.state.collect(::renderState) }
                launch { manager.tags.tags.collect(::renderTags) }
            }
        }
    }

    private fun renderState(s: ReaderManagerState) {
        connectButton.text = if (s.isConnected) "Desconectar" else "Conectar"
        connectButton.isEnabled = !s.isConnecting
        readerSpinner.isEnabled = !s.isConnected
        readButton.isEnabled = s.isConnected
        readButton.text = if (s.isInventorying) "Parar leitura" else "Iniciar leitura"
        statusText.text = when {
            s.isConnecting -> "Conectando..."
            s.isConnected -> "Conectado em ${s.activeReader?.displayName}" +
                if (s.isInventorying) " (lendo)" else ""
            s.lastError != null -> s.lastError.orEmpty()
            else -> "Desconectado"
        }
    }

    private fun renderTags(tags: List<RfidTag>) {
        tagAdapter.clear()
        tagAdapter.addAll(tags.map { "${it.epc}  x${it.readCount}  RSSI ${it.rssi}" })
        tagAdapter.notifyDataSetChanged()
    }

    // 7.2 Gatilho físico (C72, P80, XR2, NEWLAND)
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handled = when (event.action) {
            KeyEvent.ACTION_DOWN -> event.repeatCount == 0 && manager.onKeyDown(event.keyCode)
            KeyEvent.ACTION_UP -> manager.onKeyUp(event.keyCode)
            else -> false
        }
        return handled || super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        manager.stopInventory()
        super.onPause()
    }
}
```

Imports usados: `com.smartx.rfid.manager.ReaderManagerState`, `com.smartx.rfid.core.RfidTag`, `androidx.lifecycle.Lifecycle`, `androidx.lifecycle.lifecycleScope`, `androidx.lifecycle.repeatOnLifecycle` e `kotlinx.coroutines.launch`. O botão Iniciar leitura e o Limpar têm `focusable="false"` para a tecla do gatilho não acionar o botão focado.

---

## Testar sem hardware

Inclua `"SIMULATOR"` na lista de leitores, conecte e inicie a leitura. O simulador emite uma tag por segundo (EPC começando por `00`, TID por `e28000`, com sufixo sequencial a partir de 1). Serve para validar interface e fluxo, não alcance, potência ou comportamento RF de um leitor real.

## Checklist de integração

- [ ] Repositório do GitHub Packages e credenciais configurados (passo 1).
- [ ] `RfidApplication` registrada no manifesto, com um único `ReaderManager` (passo 3).
- [ ] `connect()` chamado dentro de coroutine e `false` tratado com `lastError` (passo 5).
- [ ] Em leitores BLE: permissões em runtime, scan sem repetições e MAC enviado no `ConnectionRequest` (passo 5.3).
- [ ] Coleta de `state` e `tags` com `repeatOnLifecycle` (passo 6).
- [ ] Em C72, P80, XR2 e NEWLAND: `dispatchKeyEvent` encaminhando `onKeyDown`/`onKeyUp` (passo 7.2).
- [ ] `stopInventory()` ao sair de primeiro plano e `disconnect()` ao encerrar (passo 8.3).

## Problemas comuns

| Sintoma                                              | O que verificar                                                                                                        |
| ---------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------- |
| HTTP 401 ao baixar a dependência                     | URL do repositório, usuário, token com `read:packages` e acesso ao pacote. Nunca versione o token.                     |
| `minSdkVersion 26 cannot be smaller than version 29` | SDK Zebra: use `minSdk 29` ou `tools:overrideLibrary="com.zebra.rfid.api3"` (passo 1.3).                               |
| `Attribute application@label ... is also present`    | Adicione `tools:replace="android:label"` na tag `<application>` (passo 1.3).                                           |
| BLE não encontra dispositivos                        | Bluetooth ligado, permissões de manifesto e de runtime concedidas, e o scan coletado dentro de uma coroutine.          |
| `connect()` retorna `false`                          | Veja `manager.state.value.lastError` e `manager.connectionLog`; confirme que o leitor está ligado e próximo.           |
| Tags não aparecem                                    | Leitor conectado, `startInventory()` retornou `true`, filtro `TagFilter` não está descartando tudo, potência adequada. |
| Gatilho físico não inicia a leitura                  | Em C72/P80/XR2/NEWLAND, confirme o `dispatchKeyEvent`; veja o `keyCode` recebido no Logcat (tag `ReaderManager`).      |
| Configuração não aplicada                            | O hardware pode não suportar todos os campos; verifique o retorno de `applyConfig()`.                                  |
| Aparelho sem permissão de Bluetooth no Android 12+   | `BLUETOOTH_SCAN` e `BLUETOOTH_CONNECT` precisam ser concedidas em runtime (`BlePermissions.missing(context)`).         |
