# ZRelay by Zenit

Hotspot via Wi-Fi Direct (sem root) + servidor proxy HTTP/SOCKS5 embutido,
otimizado para o trafego de midia do WhatsApp (audio, foto, video,
figurinha e documento).

## Como compilar

1. Abra a pasta no Android Studio (Hedgehog ou mais novo).
2. Deixe o Gradle sincronizar (baixa AGP 8.7.3, Kotlin 2.0.21, Compose BOM).
3. Rode no aparelho fisico (Wi-Fi Direct nao funciona bem em emulador),
   Android 10 ou mais novo. `minSdk = 26`, `targetSdk = 35`.

> Este projeto foi gerado em arquivos, sem compilacao no ambiente de
> origem (sem Android SDK). Se o Android Studio apontar algum ajuste de
> versao de dependencia, aceite a sugestao dele.

## Como usar

1. Ligue os dados moveis (ou conecte num Wi-Fi) no aparelho que vai
   compartilhar.
2. Abra o app, defina nome/senha/porta e toque em "Ligar".
3. Conceda as permissoes pedidas (dispositivos Wi-Fi proximos /
   localizacao em Android antigo, notificacoes).
4. No cliente, conecte no SSID `DIRECT-ZR-...` e configure o proxy
   manual para `192.168.49.1:8282` (a tela do app mostra os valores reais).
5. No WhatsApp do cliente, ative tambem Configuracoes > Armazenamento
   e dados > Proxy com o mesmo host/porta. E o caminho mais confiavel
   para midia, porque nem todo app respeita o proxy do sistema.

## Arquitetura

- `ui/` - Jetpack Compose (tela unica, instrucoes, trafego ao vivo)
- `service/HotspotService` - ForegroundService (tipo connectedDevice),
  notificacao persistente, WakeLock + WifiLock
- `network/WifiDirectManager` - WifiP2pManager: cria o grupo, le
  SSID/senha/IP/clientes
- `network/UpstreamNetwork` - mantem a rede com internet e prende nela
  todo socket de saida (anti-loop da interface P2P)
- `network/proxy/` - HTTP CONNECT + HTTP puro e SOCKS5 CONNECT +
  UDP ASSOCIATE na mesma porta (sniffing do primeiro byte)

## Por que a midia do WhatsApp nao trava

- Tunel TLS puro no CONNECT, sem interceptacao/inspecao SSL
- Buffer de 64 KB, TCP_NODELAY, keep-alive
- Sem timeout de leitura depois do handshake (video grande nao e cortado)
- Half-close correto no relay (upload nao trunca a resposta)
- Ate 192 conexoes simultaneas, cada uma com threads proprias de relay
  (pool dedicado; o teto de 64 threads do Dispatchers.IO fazia um sentido
  do relay esperar thread e a navegacao ficar lenta com muitos clientes)
- DNS resolvido no servidor, pela rede upstream, com cache de 60 s e
  happy eyeballs (enderecos tentados em paralelo, primeiro que conectar
  vence) em vez de espera serial de 15 s por endereco
- Timeout de ociosidade de 3 min no proxy generico (pre-conexoes
  especulativas nao seguram socket/thread); WhatsApp sem timeout
- Log de conexao com liga/desliga na tela (persistido): desligado nao
  grava nem renderiza nada, contadores de trafego continuam
- UDP ASSOCIATE para QUIC/HTTP3 e midia de chamada, com fallback TCP
  feito pelo proprio cliente

## Limitacoes conhecidas / proximos passos

- Modo cliente com VpnService (tun2socks) nao incluido: exige biblioteca
  nativa (ex.: hev-socks5-tunnel) para apps que ignoram proxy. O proxy
  interno do WhatsApp cobre o caso de midia sem VPN.
- Alguns aparelhos (Samsung/Xiaomi) limitam grupo P2P com dados moveis
  ou exigem Wi-Fi ligado mesmo sem rede conectada. Mantenha o Wi-Fi ligado.
- Operadoras podem detectar tethering por TTL/DPI em alguns planos;
  o proxy ajuda, mas nao e garantia contra bloqueio contratual.
- Autenticacao no proxy (usuario/senha SOCKS5 e Basic no HTTP) e um
  proximo passo natural se for usar em ambiente com terceiros por perto.

## CI/CD (GitHub Actions)

O workflow `.github/workflows/android.yml` compila o app a cada push na
`main`, em pull requests e manualmente (workflow_dispatch):

1. Checkout + JDK 17 (Temurin) + Gradle 8.9
2. `gradle assembleDebug` gera o APK instalavel
3. O APK fica disponivel como artefato `zrelay-apk` do run (30 dias)
4. Ao empurrar uma tag `v*` (ex.: `v1.0.0`), cria uma Release no GitHub
   com `zrelay.apk` anexado

O APK gerado e o de debug (assinado com a chave de debug, instalavel em
qualquer aparelho). Para distribuicao assinada de producao, configure uma
keystore nos Secrets do repositorio e troque para `assembleRelease`.


## Proxy do WhatsApp (importante)

O proxy das configuracoes do WhatsApp NAO e SOCKS5 nem HTTP: e
encaminhamento TCP puro, igual ao servidor oficial WhatsApp/proxy.
O ZRelay expoe os listeners compativeis:

- Chat: porta 5222 (puro) ou 8443 (TLS terminado no aparelho, cert
  autoassinado) -> g.whatsapp.net:5222 com cabecalho PROXY protocol
- Midia: porta 7777 (ou 8587) -> whatsapp.net:443, TLS ponta a ponta

Portas privilegiadas (443/80/587) nao podem ser abertas por app Android
sem root, por isso os listeners usam portas altas. Alem disso, o proxy
generico mapeia pedidos CONNECT/SOCKS5 para o IP do proprio aparelho nas
portas 443/80/5222/8443 (chat) e 587/7777/8587 (midia) para os destinos
reais - cliente configurado com as portas classicas 443/587 e com proxy
de sistema apontando para o host tambem funciona.

No WhatsApp do cliente (Configuracoes > Armazenamento e dados > Proxy):
endereco = IP do host (ex.: 192.168.49.1), porta do chat = 5222 (ou 8443),
porta de midia = 7777. A porta 8282 e so do proxy generico HTTP/SOCKS5
para o restante da internet. Chamadas de voz/video nao passam por proxy
(limitacao do WhatsApp).

## Tiers Free / Pro (v1.5)

Modulo unico de entitlements em `core/Entitlements.kt`: todos os limites
sao constantes nomeadas num lugar so, consultadas por UI e proxies.

| Recurso | Free | Pro |
|---|---|---|
| Clientes conectados | 1 | Ilimitados |
| Sessoes | 30 min renovaveis (um toque, sem derrubar a rede) | Sem limite |
| WhatsApp chat (texto) | Sim | Sim |
| WhatsApp midia (foto/audio/video) | Nao | Sim |
| Proxy HTTP/SOCKS5 | Sim | Sim |
| SOCKS5 com usuario/senha | Nao (aceita qualquer credencial) | Sim, configuravel |
| Estatisticas | Totais gerais | Por cliente (bytes/conexoes) |
| Log de conexoes | Ultimas 20 | Ultimas 100 + exportar/compartilhar |

Preco sugerido: **R$ 29,90, compra unica** (texto em
`Entitlements.PRICE_TEXT`). Selo FREE/PRO na tela principal abre a tela
de upgrade com o comparativo.

Enforcement: cliente alem do limite no Free e recusado (log + aviso na
tela, quem ja esta conectado nao cai); sessao Free expirada pausa os
proxies mantendo o hotspot de pe, com botao "Renovar +30 min"; midia do
WhatsApp no Free e recusada nos listeners diretos e no mapeamento
loopback (CONNECT 403 / SOCKS5 negado), com log `WA-midia bloqueado no
Free`; chat continua funcionando.

### Billing: estado atual e como publicar

A UI fala com a interface `BillingRepository` (`core/Billing.kt`).
Hoje o provedor e o **de teste** (`TestBillingRepository`): o padrao ao
atualizar/instalar e **Pro de teste ativo**, para ninguem ser bloqueado
de surpresa, e a tela de upgrade tem botoes rotulados de teste para
alternar Free/Pro e validar os dois tiers no aparelho.

Para ligar o Google Play Billing real:

1. Play Console > seu app > Monetizar > Produtos > Produtos no app >
   Criar produto: produto gerenciado (compra unica), ID
   **`zrelay_pro`** (`Entitlements.PRODUCT_ID`), nome "ZRelay Pro",
   preco R$ 29,90, ativar.
2. Adicionar a dependencia `com.android.billingclient:billing-ktx`
   (versao atual) em `app/build.gradle.kts` e a permissao
   `com.android.vending.BILLING` no manifest.
3. Implementar `PlayBillingRepository`: `BillingClient` com
   `PurchasesUpdatedListener`, `queryProductDetails` para preco real,
   `launchBillingFlow` na compra, `acknowledgePurchase` apos sucesso e
   `queryPurchasesAsync` em "Restaurar compra"; em sucesso chamar
   `Entitlements.setTier(Tier.PRO, TierSource.PURCHASE)`.
4. Trocar `Billing.provider` para `PlayBillingRepository`, remover a
   area de teste da tela de upgrade e o padrao Pro de teste em
   `Entitlements.init` (primeira execucao passa a ser Free).
5. Testar com conta de teste de licenca no Play Console (trilha interna)
   antes de publicar: compra, restauracao apos reinstalar e reembolso.
