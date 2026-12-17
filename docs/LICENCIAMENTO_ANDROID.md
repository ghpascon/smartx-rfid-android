# Integração do licenciamento Android

Este guia descreve como integrar a API de licenças da SmartX RFID em um aplicativo. A biblioteca fornece geração do pedido e validação criptográfica; **o aplicativo consumidor é responsável por controlar a navegação e bloquear suas funcionalidades**.

## Contrato Android ↔ Python

A classe pública fica em `com.smartx.rfid.license.LicenseManager`.

- `buildLicenseRequestString()` gera Base64 de JSON com `hardware_id` e `public_key`, para o sistema de ativação Python.
- `loadLicense(licenseString)` verifica assinatura RSA PKCS#1 v1.5/SHA-256, hardware e expiração. Retorna `LicenseValidationResult.Valid` ou `Invalid`.
- `validateLicense()` revalida o estado carregado e deve ser usado antes de ações protegidas quando apropriado.
- `licenseData.attributes` expõe campos extras do payload (`customer`, `product`, `features`, etc.).

```kotlin
val licenses = LicenseManager(applicationContext)
val activationRequest = licenses.buildLicenseRequestString()
// Mostrar/copiar activationRequest; enviar ao serviço ou à pessoa que emite licenças.

when (val result = licenses.loadLicense(receivedLicense)) {
    is LicenseValidationResult.Valid -> {
        val customer = result.license.attributes["customer"]
        // Só permitir a aplicação depois de persistir a licença com sucesso.
    }
    is LicenseValidationResult.Invalid -> {
        // Manter a aplicação no fluxo de ativação e apresentar result.error/message.
    }
}
```

### Emissão no Python

O valor `hardware_id` do pedido deve ser usado diretamente; não substitua por `get_hardware_id()` da máquina emissora.

```python
request = LicenseManager.parse_license_request_string(activation_request)
license_text = issuer.create_license(
    data={"customer": "Cliente", "product": "SmartX RFID", "features": ["rfid"]},
    duration_days=365,
    hardware_id=request["hardware_id"],
)
```

`issuer` é uma instância Python configurada com a **chave privada** correspondente à chave pública do Android. A chave privada não deve ser empacotada no app, nesta biblioteca ou no repositório Android. A chave pública é o campo `public_license_key` de `config.json`, em PEM dentro de uma string JSON. Alterar a chave pública exige recompilar/publicar a biblioteca e distribuir a versão atualizada aos apps.

O ID Android é o valor original de `Settings.Secure.ANDROID_ID`, sem hash ou prefixo. Se a plataforma não disponibilizar o valor, o SDK retorna `unknown`. O emissor Python grava exatamente esse texto no campo `hardware_id`. O ID é estável no escopo Android do usuário/app e da assinatura do app, mas pode mudar em cenários como restauração de fábrica ou alteração de assinatura.

O formato da licença continua compatível com o Python existente: Base64 de `payload JSON UTF-8 + b"||" + assinatura RSA`. Não reserializar o JSON depois de assinado; a verificação usa os bytes originais do payload.

## Bloqueio da aplicação e recuperação

A validação é local e não navega automaticamente nem bloqueia o app consumidor. Para exigir licença antes de qualquer uso:

1. Inicialize o estado de autorização como **não autorizado** no começo de cada processo.
2. No início, leia `license.txt` do armazenamento privado interno do app (`filesDir`/`openFileInput`). Não use armazenamento externo, preferências como fonte de verdade, nem um booleano persistido `licensed=true`.
3. Se o arquivo existir, passe seu conteúdo a `loadLicense()`. Só `Valid` autoriza o acesso. Arquivo ausente, vazio, inválido, expirado, adulterado ou de outro aparelho mantém o usuário na tela de ativação.
4. Antes da autorização, disponibilize somente o fluxo de ativação: gerar/mostrar/copiar pedido, colar ou importar o texto de licença, validar, salvar uma licença válida e sair/ajuda. Não iniciar leitores, serviços em segundo plano, operações de negócio, navegação para telas protegidas ou chamadas protegidas.
5. Ao receber uma licença, valide primeiro. Escreva em `license.txt` somente quando o resultado for `Valid`; faça escrita atômica (por exemplo, `android.util.AtomicFile`) e só então altere o estado central do app para autorizado. Se a persistência falhar, continue bloqueado e apresente o erro.
6. Mantenha uma guarda central também nos pontos de entrada das ações (ViewModel/use cases/serviços), não apenas esconda botões. Antes de uma ação protegida, confira o estado autorizado e `validateLicense()`.
7. Em cada novo processo, revalide a licença armazenada. Não reutilize em disco um resultado de validação anterior. Se a licença expirar enquanto o app estiver aberto, revoque o estado e retorne ao fluxo de ativação.

A restrição deve ser aplicada pela aplicação em todas as rotas, inclusive deep links, notificações, serviços e callbacks. Não inicialize ou inicie `ReaderManager`/`ReaderBackgroundService` antes da licença se essas funções devem ser bloqueadas.

## App de validação deste repositório

O projeto contém `reader_tests/license`, uma tela manual para gerar/copiar o pedido, colar uma licença Python e conferir validade e dados. Para detectar o dispositivo, compilar, instalar e abrir o app:

```sh
./reader_tests/license/install.sh
```

Se houver vários aparelhos conectados, o script pede a seleção. Também aceita `--serial SERIAL` ou a variável `ANDROID_SERIAL=SERIAL`. Para apenas compilar/instalar sem abrir a tela, use `./gradlew :reader_tests:license:installDebug`.

Para validar persistência em um app consumidor, aprove uma licença, encerre o processo e abra novamente; o app deve ler `license.txt` e validar antes de mostrar o conteúdo protegido. Teste também licença alterada, expirada e emitida para outro `hardware_id`.

## Prompt reutilizável para outra IA

Copie o texto abaixo e forneça junto com o projeto Android consumidor:

> Implemente neste aplicativo Android o bloqueio de funcionalidades por licença usando a API existente da biblioteca SmartX RFID (`com.smartx.rfid.license.LicenseManager`). Primeiro inspecione a arquitetura, a navegação, o ponto de inicialização do app, os ViewModels/use cases e qualquer `ReaderManager`, serviço, deep link ou notificação; adapte-se ao framework atual sem reescrever telas nem remover funcionalidades existentes.
>
> Requisitos obrigatórios:
>
> 1. Criar uma única instância de `LicenseManager(applicationContext)` no escopo do app. A chave pública já vem de `config.json` na biblioteca; não incluir chave privada no APK e não duplicar/hardcodar uma chave diferente.
> 2. Em todo início de processo, começar em estado **não autorizado** e ler `license.txt` do armazenamento privado interno (`filesDir`, por exemplo `openFileInput`). Chamar `loadLicense(text)` e liberar somente se o resultado for `LicenseValidationResult.Valid`. Ausente, vazio, malformado, assinatura inválida, hardware diferente, expirada ou erro de leitura deve manter bloqueio e abrir a ativação. Nunca confiar em `licensed=true` persistido nem em um resultado de processo anterior.
> 3. Antes da licença válida, a única área acessível é a tela de ativação: gerar e exibir `buildLicenseRequestString()`, copiar/compartilhar esse pedido, permitir colar/digitar a licença recebida do emissor Python, validá-la, salvá-la e oferecer ajuda/sair. Todo o restante da aplicação deve estar inacessível.
> 4. Validar o texto recebido com `loadLicense()` antes de salvá-lo. Persistir somente resultado `Valid` em `license.txt` privado, usando escrita atômica (`android.util.AtomicFile` ou mecanismo equivalente). Só marcar o estado central como autorizado depois que a escrita terminar com sucesso. Se salvar falhar, permanecer bloqueado e informar o erro.
> 5. Impor a regra centralmente em navegação e também nos pontos de execução de ações/use cases. Incluir telas, menus, botões, intents/deep links, atalhos, notificações, inicialização de leitor, `ReaderManager`, inventário RFID, comandos e `ReaderBackgroundService`; não basta esconder os controles da UI. Não iniciar serviços ou recursos protegidos antes da autorização. Não bloquear a tela de ativação nem a criação/compartilhamento do pedido.
> 6. Revalidar `validateLicense()` antes das ações protegidas e tratar expiração durante o processo: revogar acesso e voltar à ativação. Evitar loops de navegação e manter a licença válida entre reinícios por meio do arquivo. Não apagar automaticamente um arquivo inválido até que uma licença nova tenha sido validada e salva.
> 7. Preservar o design e a arquitetura já existentes. Fazer uma experiência de ativação profissional, com estados distintos para carregando/verificando, válido, expirado, dispositivo divergente, assinatura inválida e falha de armazenamento; exibir mensagens compreensíveis, sem revelar dados sensíveis.
> 8. Adicionar testes para primeiro uso sem licença, restauração válida do arquivo, licença inválida/expirada/de outro dispositivo, fluxo de ativação e falha de persistência. Executar os testes/build disponíveis e corrigir regressões.
>
> Contrato do emissor: o pedido Android é compatível com `LicenseManager.parse_license_request_string()` do Python. Ao emitir, o Python deve passar `request["hardware_id"]` como argumento `hardware_id` de `create_license()`. Não usar o ID da máquina Python para uma licença Android. A licença segue o formato atual RSA PKCS#1 v1.5 com SHA-256; não alterar o payload após assinar.
>
> Ao terminar, liste os arquivos alterados, explique o fluxo de inicialização/guarda, informe os testes/build executados e destaque qualquer rota protegida que não pôde ser integrada.
