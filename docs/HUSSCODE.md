# HussCode

HussCode é um fork de `mistqkw/cl0udly-mobile` (commit `247f729e`) com o runtime local substituído por Debian 12 Slim, Node 22.23.5 e OpenCode V2 2.4.5. A interface, os temas, a mascote, as equipes de agentes, os gráficos, os artefatos e a integração GitHub do cl0udly foram preservados.

## O que mudou

### Runtime (`app/src/main/java/app/ocmobile/runtime/`)

- `RuntimeArtifacts.kt` fixa versões e hashes: Node 22.23.5 (ARM64), Debian 12 Slim (camada OCI ARM64) e `@opencode/cli-linux-arm64@2.4.5`. Nenhum download é aceito sem SHA-256 igual.
- `RuntimeController.kt` instala o Debian no rootfs privado, usa o PRoot nativo de `jniLibs/arm64-v8a`, inicia `opencode serve --hostname 127.0.0.1`, exige Basic Auth com senha por instalação, vigia o processo e reinicia em falha. Health check em `GET /api/info` com verificação de versão e de autenticação.
- `RuntimeMigration.kt` arquiva o rootfs antigo em armazenamento privado e copia dados do usuário sem seguir links simbólicos e sem ativar o binário V1.
- `OcUpdater.kt` (atualizador V1 do OpenCode) foi removido. Não há segundo servidor local.
- O assistente de instalação (`MoreScreens.kt`) mostra etapas reais e progresso do bootstrap.
- Não há Termux externo, WARP, rotação de IP, credenciais padrão nem configuração que desative salvaguardas.

### API V2 (`app/src/main/java/app/ocmobile/api/` e `data/`)

- `OpenCodeApi.kt`: rotas V2 quando o servidor é local (`/api/info`, `/api/session`, `/api/message`, `/api/command`, `/api/skill`, `/api/provider`, `/api/model`, `/api/agent`, `/api/mcp`, `/api/permission/request`, `/api/location/reload`). Clientes remotos V1 continuam usando as rotas antigas.
- Respostas V2 com envelope `{ data, ... }` são desembrulhadas; `Session.Info.location.directory` vira `directory`; mensagens V2 são convertidas para o formato de bolhas do cl0udly; diff, status, abort e cancelamento usam os esquemas V2.
- Comandos são descobertos por projeto com `GET /api/command?location[directory]=...` e executados por `POST /api/session/{id}/command` com `{ name, text }`.
- `EventHub.kt` consome `/api/event` (SSE), lê `type` + `data` + `location`, e traduz `session.text.*` e `session.reasoning.*` para os eventos de streaming que o chat já entende.
- `Catalog.kt` e `SlashMenu.kt`: catálogo por projeto, pesquisa por nome e descrição e atualização ao abrir o menu.
- `ChatHub.kt`: permissões V2 usam `{ action, resource, effect }` e resposta `decision`; comandos do servidor não criam bolha local duplicada; execuções V2 recarregam as mensagens quando terminam.
- A permissão padrão passou de `auto` para `ask`: nenhuma ação é autorizada automaticamente sem escolha do usuário.

### WorkSpace e backup

- `Download/WorkSpace/` é criado e usado após o usuário conceder acesso ao diretório com SAF (`ACTION_OPEN_DOCUMENT_TREE` com persistência).
- Dentro do Linux, `/workspace` e `/root/work` apontam para o diretório privado `filesDir/workspace`, que suporta Git, dependências, binários executáveis e links simbólicos.
- Projetos são importados por pasta, ZIP ou clone HTTPS; `.git` e `node_modules` vindos de ZIP/shared storage não são confiáveis e são ignorados; clones usam `core.hooksPath=/dev/null`, sem credenciais na URL e sem submódulos.
- Exportação para a pasta pública copia somente arquivos de projeto permitidos, com nomes aleatórios para cada cópia.
- `Backup.kt` não grava mais `auth.json` nem credenciais em armazenamento público; o backup local usa armazenamento privado.

### Interface e CI

- Nome do app: HussCode (`strings.xml`). Nenhum tema, animação ou fluxo de navegação foi redesenhado.
- `.github/workflows/husscode-android.yml` compila ARM64 com Java 21 e `compileSdk 37.0`, executa unitários e lint e guarda logs e APK como artefatos.
- `targetSdk 28` e os binários nativos PRoot foram preservados.

## Verificação

Ambiente: servidor real `opencode v2.4.5` ARM64, executado localmente em `/tmp/opencode/huss-runtime-probe` com diretório temporário e senha descartável. Nenhum comando do anexo `instalar-termux` foi executado.

| Verificação | Resultado |
| --- | --- |
| Hashes Node 22.23.5, Debian 12 Slim ARM64 e OpenCode 2.4.5 | Conferidos localmente; iguais aos fixados em `RuntimeArtifacts.kt`. |
| `GET /api/info` sem autenticação | HTTP 401. |
| `GET /api/info` autenticado | HTTP 200, `{"version":"2.4.5",...}`. |
| `GET /api/event` | HTTP 200, `text/event-stream`, evento `server.connected` recebido. |
| `POST /api/session` | HTTP 200, sessão criada com `location.directory`. |
| `GET /api/session` | HTTP 200, lista com envelope `data`. |
| `GET /api/command` | HTTP 200, comandos reais (`init`, `review`, `goal`, ...). |
| `GET /api/skill`, `/api/provider`, `/api/model`, `/api/agent`, `/api/mcp` | HTTP 200, esquemas inspecionados e mapeados. |
| `GET /api/session/{id}/message`, `/api/session/{id}/diff` | HTTP 200 com `{data,...}`. |
| `POST /api/session/{id}/interrupt` | HTTP 200. |
| `POST /api/session/{id}/command` com `{name:"init",text:""}` | HTTP 204; SSE entregou `session.execution.started`, `session.text.started/delta/ended`, `session.tool.*`, `session.step.*`, `session.inbox.delivered`; `GET /api/session/{id}/message` retornou mensagens `user` e `assistant`. |
| `GET /api/permission/request` | HTTP 200 com `{location, data}`. |
| Rotas V1 `/session` e `/command` no V2 | Retornam HTML da interface web, não JSON; por isso a distinção `localV2`. |
| Testes JVM de migração e WorkSpace | 5 testes, OK (JUnit 4.13.2). |
| Build Android | Ver `android-build.log` no artefato `husscode-android-logs` e o relatório de testes. |
| Instalação via PRoot no Android 16 / HyperOS 3 | Não executada: nenhum dispositivo conectado a esta sessão. |
| Chat fim a fim com provedor real, permissões, diffs, MCP e artefatos no aparelho | Não executada; exige dispositivo e credenciais do usuário. |

O relatório completo, incluindo incompatibilidades e o que ficou sem verificação, está em `/root/outbox/HussCode-relatorio-testes.md` na sessão de entrega.

## Créditos e licenças

- cl0udly-mobile — MIT, Copyright (c) 2026 mistqkw. `LICENSE` preservado.
- OpenCode — MIT, anomalyco/opencode.
- Node.js — MIT, nodejs/node.
- Debian — licenças dos pacotes incluídos na imagem oficial.
- O anexo `instalar-termux` não foi redistribuído; o patch OpenCode Infinite (GPL v3 ou posterior, conforme `LICENSE` da fonte) não foi incorporado.
