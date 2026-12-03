# WhatsApp com Evolution API

## Fase 1 — pedido

> Vamos começar usando como teste de envio de mensagens o Evolution API, open-source, apenas em testes. Quero configurar o nr. de telefone via arquivo .env inicialmente.
>
> Vamos usar a versão docker.

Depois, o pedido incluiu uma **tela de configuração de integradores**, para cadastrar dados como o telefone do WhatsApp do Evolution.

## O que foi implementado

| Parte | Como funciona |
| --- | --- |
| Evolution API | `compose.evolution.yaml`: `evoapicloud/evolution-api:v2.3.7` com PostgreSQL 15 e Redis 7 próprios. API e painel `/manager` em `http://127.0.0.1:8090`. |
| Configuração | `.env` traz a URL, a chave global e os valores iniciais. A tela **Integrações** do painel grava alterações no SQLite (`integration_settings`) e tem prioridade sobre o `.env`. Campo vazio na tela volta a usar o `.env`. |
| Envio | Spring Boot chama o Evolution (`/instance/*`, `/group/fetchAllGroups/{instância}` e `/message/sendText/{instância}`). **Só os números de teste e os grupos cadastrados recebem mensagens.** |
| Avisos automáticos | Quando ligados, uma mudança de status de compra para um dos status escolhidos gera mensagem aos números de teste e aos grupos, em segundo plano. |
| Segurança | A chave do Evolution fica só no `.env`; a tela mostra apenas “Configurada” ou “Ausente”. As rotas `/api/integrations/*` exigem login. |

### Variáveis

| Variável | Na tela | Uso |
| --- | --- | --- |
| `EVOLUTION_API_KEY` | não | Chave global do Evolution. Obrigatória para subir o `compose.evolution.yaml`. Gere com `openssl rand -hex 24`. |
| `EVOLUTION_API_URL` | não | URL usada pelo Spring Boot nos scripts `dev-*.sh` (padrão `http://127.0.0.1:8090`). No Docker, a URL interna `http://evolution-api:8080` é fixa. |
| `EVOLUTION_LISTEN_HOST`, `EVOLUTION_PORT` | não | Endereço e porta publicados (padrão `127.0.0.1:8090`). |
| `EVOLUTION_POSTGRES_PASSWORD` | não | Senha do PostgreSQL interno do Evolution. Defina antes da primeira subida; mudar depois exige recriar o volume. |
| `EVOLUTION_INSTANCE` | sim | Nome da instância (conexão de WhatsApp). Padrão `intergado`. |
| `EVOLUTION_INSTANCE_NUMBER` | sim | WhatsApp que envia, só dígitos com DDI e DDD (ex.: `5591999990000`). Com ele, o Evolution também gera um código de pareamento. |
| `WHATSAPP_TEST_NUMBERS` | sim | Destinatários de teste, separados por vírgula. |
| `WHATSAPP_GROUPS` | sim | Grupos de destino: identificadores terminados em `@g.us`, separados por vírgula. Mais fácil pela tela (**Buscar grupos**). |
| `WHATSAPP_ENABLED` | sim | `true` liga os avisos automáticos de mudança de status. |
| `WHATSAPP_NOTIFY_STATUSES` | sim | Status que geram aviso (ex.: `AWAITING_APPROVAL,APPROVED`). Vazio: todos. |

## Como testar

1. Preencha no `.env` ao menos `EVOLUTION_API_KEY`. Os números podem ir no `.env` ou na tela.
2. Suba o Evolution:
   - com a aplicação no Docker: `docker compose -f compose.yaml -f compose.evolution.yaml up -d`;
   - com os scripts de desenvolvimento: `docker compose -f compose.evolution.yaml up -d` e, depois, `./dev-purchases.sh`.
3. Entre no painel e abra **Integrações** no menu lateral.
4. Confira “Chave global do Evolution API: Configurada”. Preencha **WhatsApp que envia** e **Números de teste** e clique em **Salvar**.
5. Em **Conexão do WhatsApp**, clique em **Conectar / gerar código**. No celular que envia: WhatsApp → Dispositivos conectados → Conectar dispositivo. Escaneie o QR Code ou, se apareceu um código, escolha “Conectar com número de telefone” e digite-o.
6. Clique em **Verificar conexão** até aparecer **Conectado**. Depois, **Enviar mensagem de teste**.
7. Para grupos: em **Grupos de destino**, clique em **Buscar grupos**, marque os grupos que devem receber mensagens e clique em **Salvar**. O WhatsApp que envia precisa participar de cada grupo; em grupos onde só administradores enviam, ele precisa ser administrador. Envie a mensagem de teste de novo para conferir.
8. Para os avisos automáticos, ligue **Enviar avisos automáticos**, escolha os status, salve e mude o status de uma solicitação no painel.

Use um número de WhatsApp de testes para enviar: integrações não oficiais podem levar o WhatsApp a restringir o número.

## Comportamento e diagnóstico

- Sem conexão ativa (estado diferente de `open`), o envio falha na hora com “WhatsApp não conectado” e nada é enviado.
- Com o Evolution fora do ar, a tela mostra “Evolution API não respondeu” e os avisos automáticos são apenas registrados no log.
- Falhas de envio aparecem no log do Spring Boot como `Falha ao enviar WhatsApp`.
- O painel do próprio Evolution (`http://127.0.0.1:8090/manager`, com a chave global) também mostra a instância.
- `docker compose -f compose.evolution.yaml down` mantém a sessão do WhatsApp; `down -v` apaga volumes e exige parear de novo.

## Rotas

| Método | Rota | Uso |
| --- | --- | --- |
| `GET` | `/api/integrations` | Integrações, campos, origem do valor (tela, `.env` ou padrão) e variáveis de ambiente |
| `PUT` | `/api/integrations/{evolution\|resend}` | Salva campos, ex.: `{ "testNumbers": "5591999990001", "enabled": "true" }` |
| `GET` | `/api/integrations/evolution/connection` | Estado da instância |
| `POST` | `/api/integrations/evolution/connect` | Cria a instância, se preciso, e devolve QR Code e código de pareamento |
| `GET` | `/api/integrations/evolution/groups` | Grupos do WhatsApp conectado (`id`, `subject`, `size`, `announce`); `409` se não estiver conectado |
| `POST` | `/api/integrations/evolution/logout` | Desconecta o WhatsApp |
| `POST` | `/api/integrations/evolution/test` | Envia mensagem de teste aos números de teste e grupos |
| `GET` | `/api/integrations/evolution/webhook` | Webhook configurado na instância: `enabled`, `url`, `events` e se há header `Authorization` (o token não é devolvido) |
| `POST` | `/api/integrations/evolution/webhook` | Ativa o recebimento: aponta o webhook para `webhookUrl` com `Authorization: Bearer INGEST_TOKEN` e os eventos `MESSAGES_UPSERT` e `MESSAGES_EDITED` |
| `POST` | `/api/ingest/evolution/webhook` | Chamado pelo Evolution, não pelo painel. Exige o `INGEST_TOKEN` |
| `GET`, `POST` | `/api/cases/{id}/ask` | Pergunta de autorização do caso, enviada a uma conversa autorizada para captura |

## Verificado em 30/10/2026

Com o Evolution 2.3.7 em Docker e o Spring Boot apontando para ele: leitura e gravação da configuração, validação de telefone, status e nome da instância, prioridade tela > `.env` > padrão, criação da instância e geração de QR Code real pelo WhatsApp, recusa imediata do envio sem pareamento, aviso automático disparado e barrado pela mesma regra, erro `502` com o Evolution parado. **O envio de uma mensagem a um número real não foi testado**, porque exige parear um celular.

## Grupos

Um único WhatsApp conectado envia para vários grupos. **Buscar grupos** lista os grupos de que o número participa, com nome, quantidade de participantes e se só administradores enviam. Grupos principais de comunidades não aparecem, porque não aceitam mensagens. O identificador salvo é o do WhatsApp (`120363...@g.us`); o nome não é guardado.

Use grupos criados para os testes: mensagens automáticas em grupos grandes aumentam o risco de restrição do número.

A validação dos identificadores tem teste unitário (`IntegrationSettingsTest`). A busca e o envio para grupos reais não foram testados, porque exigem um WhatsApp pareado.

## Recebimento de mensagens

Etapa 2 do [plano do Fluxo 1](PLANO_FLUXO_PAGAMENTO.md). O Evolution manda cada mensagem ao `purchases-api`, que converte o evento para o formato comum de `/api/ingest/messages` e grava só as conversas autorizadas em `/api/integrations/ingest-chats`.

Para ativar:

1. Defina `INGEST_TOKEN` no `.env` (`openssl rand -hex 32`) e reinicie o `purchases-api`.
2. Confira o campo **Endereço do webhook** na tela Integrações. No Compose, o padrão `http://purchases-api:8080/api/ingest/evolution/webhook` serve. Com o Spring Boot fora do Docker, use `http://host.docker.internal:8080/api/ingest/evolution/webhook`, `API_LISTEN_HOST=0.0.0.0` e recrie o contêiner do Evolution para ele receber o `extra_hosts` do `compose.evolution.yaml`.
3. Autorize as conversas (`POST /api/integrations/ingest-chats` com `connector: "evolution"` e o `chatId` do grupo, `120363...@g.us`).
4. Chame `POST /api/integrations/evolution/webhook`. Ainda não há botão na tela.

O que o adaptador (`EvolutionWebhook`) faz, conferido no código do Evolution 2.3.7:

- `messages.upsert` vira mensagem nova. O remetente é o telefone (`participantAlt`) quando o WhatsApp manda um identificador `@lid`. Mensagens enviadas pelo próprio número entram com a conta como remetente, porque a etapa 5 precisa delas.
- Edição e exclusão chegam só como `messages.edited`, com o `protocolMessage` da mensagem original: tipo `14` vira `EDIT`, tipo `0` (`REVOKE`) vira `DELETE`, ambos com o ID da mensagem original.
- Reações, atualizações de leitura, status (`status@broadcast`) e demais eventos são respondidos com `200` e descartados.
- O JSON bruto é gravado sem `apikey` e sem mídia em base64.

Os anexos ficam `PENDING` e o `MediaDownloader` os baixa a cada 20 s por `POST /chat/getBase64FromMediaMessage`, mandando a mensagem completa guardada no JSON bruto (assim o Evolution não precisa do próprio banco). O arquivo vai para `MEDIA_DIR` (`/data/media` no volume do SQLite) em `AAAA/MM/<id>.<ext>`, com `sha256` e tamanho calculados do arquivo. Se o `sha256` difere do anunciado pelo WhatsApp, ou o arquivo passa de `MEDIA_MAX_BYTES` (50 MB), o anexo fica `FAILED` sem arquivo. Falha do conector é tentada de novo em 1, 5, 30 e 120 minutos; depois da quinta fica `FAILED` com o motivo, até um operador chamar `POST /api/messages/attachments/{id}/retry`. O arquivo baixado sai em `GET /api/messages/attachments/{id}/file`, sempre como download.

Verificado em 02/12/2026 com o JAR e um SQLite temporário: `401` sem token, `201` na primeira entrega, `200` com o mesmo `id` na reentrega, conversa não autorizada e evento de conexão descartados, `apikey` fora do banco, webhook aceito pelo Evolution 2.3.7 local com header e eventos, e download recusado pelo Evolution (mensagem inventada) registrado como `PENDING` com nova tentativa em 1 minuto. **Não foi testado com um WhatsApp pareado**: a recepção real, a edição, a exclusão e o download de mídia verdadeira dependem disso.

### Pergunta a partir do caso

Etapa 5 do plano. **Perguntar no WhatsApp**, no caso, chama `POST /message/sendText` e guarda o `key.id` da resposta do Evolution. A pergunta volta pelo webhook como mensagem `fromMe` e entra no caso. A resposta de alguém que **cita** a pergunta traz esse ID em `contextInfo.stanzaId` e também entra no caso; uma resposta solta vai para a Entrada. O envio exige o WhatsApp conectado (`503` caso contrário) e só vai para grupos com captura autorizada. Verificado com o JAR simulando a pergunta e a resposta pelo webhook; **o envio real não foi testado**, porque o WhatsApp de teste não está pareado.

## Próximas fases (fora do escopo)

Transcrição de áudio e imagem, resumo com IA e envio para destinatários reais (não só números de teste) — ver [OPORTUNIDADES_MELHORIAS.md](OPORTUNIDADES_MELHORIAS.md).
