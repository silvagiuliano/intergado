# Memória do projeto Intergado

**Atualizada em:** 30/10/2026 (login por e-mail)

**Natureza:** registro do estado observado no repositório e das decisões tomadas durante a construção da demonstração.
**Ponto de entrada:** [README](../README.md) e [roteiro de avaliação](ROTEIRO_AVALIACAO_APP.md).

## 1. Objetivo e contexto

O projeto começou como uma aplicação web para apresentar dashboards rurais a partir de documentos das fazendas. O usuário pediu Java, React, Spring Boot, Maven, Quarkus e PostgreSQL. Para facilitar a demonstração sem instalar um servidor de banco de dados, a implementação atual usa **SQLite**. PostgreSQL permanece uma possibilidade para uma implantação futura; não há configuração PostgreSQL funcional neste repositório.

O escopo entregue até agora combina dois assuntos:

1. **Compras rurais:** cadastro de solicitações, mudança de status e indicadores agregados.
2. **Fazendas:** quatro registros iniciais com o último saldo datado do controle de gado, extraídos das planilhas e exibidos separadamente no dashboard.

Os documentos de origem e de análise estão em [`docs/`](.). A avaliação detalhada das planilhas está em [AVALIACAO_PLANILHAS_DASHBOARDS.md](AVALIACAO_PLANILHAS_DASHBOARDS.md). A arquitetura e o fluxo de uso estão em [DIAGRAMAS_ARQUITETURA_SEQUENCIA.md](DIAGRAMAS_ARQUITETURA_SEQUENCIA.md), também disponíveis como [SVG de arquitetura](ARQUITETURA_APP.svg) e [SVG de sequência](SEQUENCIA_APP.svg).

O material de contexto inclui o [resumo executivo](01_Resumo_Executivo_Caso_Augusto.pdf), os [fluxos revisados](02_Fluxos_Revisados_01_a_08.pdf), o [diagnóstico preliminar](03_Diagnostico_Preliminar_Processos_POPs.pdf), as transcrições de [13/05/2026](04_Transcricao_Reuniao_13-05-2026.pdf) e [19/06/2026](05_Transcricao_Reuniao_19-06-2026.pdf), além das [oportunidades de melhoria](OPORTUNIDADES_MELHORIAS.md). Esses arquivos são contexto de negócio; esta memória descreve sobretudo o software presente no repositório.

## 2. O que está implementado

| Área | Estado atual |
| --- | --- |
| Interface | React 19 com Vite em desenvolvimento; Nginx serve o build no Docker. Mostra fazendas, quatro indicadores de compras, atividade de sete dias, categorias e solicitações recentes. |
| API de escrita | Spring Boot 4.1.2, Java 17 e Maven. Cadastra e edita fazendas e compras; altera o status de compras. |
| API de leitura analítica | Quarkus 3.40.1.1, Java 17 e Maven Wrapper. Calcula indicadores a partir das compras. |
| Persistência | Arquivo SQLite compartilhado pelas duas APIs. O Spring Boot cria tabelas e insere exemplos ausentes na inicialização. |
| Documentação de API | Swagger/OpenAPI separado para Spring Boot e Quarkus. |
| Login | Código de 6 dígitos enviado por e-mail via Resend para usuários ativos da tabela `users`. Sessão em cookie `HttpOnly` validada pelo Spring Boot e pelo Quarkus em todas as rotas `/api/*`. |
| Usuários e perfis | Tela **Usuários** (React, `#usuarios`, só `ADMIN`) e API `/api/users`. Perfis `LEITOR` (consulta), `OPERADOR` (escreve compras e fazendas) e `ADMIN` (também usuários e integrações), verificados pelo `AuthFilter` do Spring Boot a cada requisição (`Role.required`). Administrador inicial por `AUTH_ADMIN_EMAILS`, desativável na tela. |
| Integrações | Tela **Integrações** (React, `#integracoes`) e API `/api/integrations` para Evolution API (WhatsApp, fase de testes) e Resend. Valores da tela ficam em `integration_settings` e têm prioridade sobre o `.env`; segredos ficam só no `.env`. |
| WhatsApp | Evolution API 2.3.7 em `compose.evolution.yaml`. Mensagem de teste e aviso automático de mudança de status, **apenas para números de teste e grupos cadastrados** (grupos escolhidos na tela com **Buscar grupos**). Detalhes em [EVOLUTION_API.md](EVOLUTION_API.md). |
| Telegram | Bot API oficial, chamada direto pelo Spring Boot (sem container). Mesmo aviso de mudança de status e mensagem de teste, só para os `chat_id` cadastrados (escolhidos com **Buscar conversas**). Detalhes em [TELEGRAM.md](TELEGRAM.md). |
| HTTPS | Mesmo padrão do projeto `jev`: Caddy geral do host (`caddy.service`, um arquivo por projeto em `/etc/caddy/sites/`) na frente do Nginx publicado em `127.0.0.1:WEB_PORT`. Site gerado de `caddy/host/intergado.caddy.template` por `scripts/install-host-caddy.sh` (headers de segurança, HSTS só em domínio real, limite de 2 MB, log em `/var/log/caddy/intergado.log`). Alternativa sem Caddy no host: serviço `caddy` (`caddy:2-alpine`) no profile `standalone`, com `caddy/Caddyfile` (HTTPS) ou `caddy/Caddyfile.local` (HTTP). |
| Casos (Fluxo 1) | Telas **Entrada** (`#entrada`, a partir de `OPERADOR`), **Casos** (`#casos`) e **Caso** (`#casos/{id}`), com API `/api/cases`. Mensagens capturadas viram casos de aprovação de pagamento com campos versionados, evidências, decisão e revisão. **Perguntar no WhatsApp** manda a pergunta de autorização a um grupo autorizado, e a resposta que a cita entra no caso. Uma conversa exportada do WhatsApp pode ser importada em **Integrações** e cai na Entrada como as capturadas. O caso mostra sinais de duplicidade por arquivo igual e a **Execução financeira** (lançado, pago, baixado, conciliado). **Pendências** (`#pendencias`) lista os casos parados com o motivo; **Alçadas** (`#alcadas`, edição só `ADMIN`) guarda quem pode decidir o quê. Plano em [PLANO_FLUXO_PAGAMENTO.md](PLANO_FLUXO_PAGAMENTO.md). |
| Dados das planilhas | Apenas **quatro saldos históricos resumidos** entram no cadastro inicial. As linhas das planilhas não são importadas automaticamente. |

Ao abrir, o frontend consulta `GET /api/auth/me`; sem sessão, mostra a tela de login (e-mail → código). Depois do login, consulta três rotas ao abrir ou atualizar a página: `GET /api/farms`, `GET /api/purchases` e `GET /api/analytics/overview`. As chamadas ocorrem em paralelo; se alguma falhar, a interface mostra “Serviços indisponíveis”. Para `OPERADOR` e `ADMIN`, o painel cadastra e edita compras (o lápis na tabela abre todos os campos; o status muda só pelo seletor da tabela) e fazendas (**Nova fazenda** e **Editar** nos cartões). Na compra, a fazenda é escolhida entre as cadastradas; um nome antigo não cadastrado continua selecionável na edição. Os erros da API, como nome de fazenda repetido, aparecem dentro da janela. Qualquer `401` devolve o usuário à tela de login.

## 3. Arquitetura e arquivos principais

```text
Navegador
  └─ Caddy do host (systemd, /etc/caddy/sites/intergado.caddy; ou profile standalone do Compose)
  └─ Nginx (Docker, 127.0.0.1:WEB_PORT = 3000) ou Vite (dev, porta 5173)
       ├─ /api/auth, /api/integrations, /api/farms, /api/purchases → Spring Boot :8080 → SQLite
       │                                    └─ Evolution API :8090 (compose.evolution.yaml) → WhatsApp
       ├─ /api/analytics          → Quarkus :8081     → SQLite
       ├─ /swagger-ui, /v3/api-docs → Swagger Spring Boot
       └─ /q/swagger-ui, /q/openapi → Swagger Quarkus
```

| Caminho | Responsabilidade |
| --- | --- |
| [`web/src/main.jsx`](../web/src/main.jsx) | Estado e telas do dashboard, filtros, formulário de compra e chamadas HTTP. |
| [`web/src/style.css`](../web/src/style.css) | Estilos responsivos da interface. |
| [`web/vite.config.js`](../web/vite.config.js) | Endereço de escuta local e proxy das APIs/Swagger no desenvolvimento. |
| [`web/nginx.conf`](../web/nginx.conf) | Encaminhamento de rotas no contêiner web. |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/FarmController.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/FarmController.java) | CRUD parcial de fazendas: criar, listar, consultar e editar. |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/PurchaseController.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/PurchaseController.java) | Cadastro, consulta, edição e mudança de status de compras. |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/AuthController.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/AuthController.java) | Login: gera e valida códigos, cria e encerra sessões, registra o último acesso; `/api/auth/me` devolve o perfil. |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/AuthFilter.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/AuthFilter.java) | Exige sessão nas rotas `/api/*` do Spring Boot e o perfil mínimo de cada rota (`Role.required`); responde `401`/`403`. |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/Role.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/Role.java) | Perfis `LEITOR`/`OPERADOR`/`ADMIN` e a regra de perfil mínimo por método e rota. |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/UserService.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/UserService.java) | Migração da tabela `users`, administradores iniciais de `AUTH_ADMIN_EMAILS`, recuperação e regras de alteração. |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/UserController.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/UserController.java) | Rotas `/api/users` (listar, perfis, cadastrar, alterar). |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/ResendMailer.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/ResendMailer.java) | Envio do código pela API HTTP do Resend; sem chave, registra o código no log. |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/IntegrationSettings.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/IntegrationSettings.java) | Definição dos campos de cada integração, validação e leitura tela > `.env` > padrão. |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/IntegrationController.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/IntegrationController.java) | Rotas `/api/integrations` e ações do Evolution (estado, conectar, desconectar, teste). |
| [`services/purchases-api/src/main/java/br/com/intergado/purchases/EvolutionClient.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/EvolutionClient.java), [`WhatsAppNotifier.java`](../services/purchases-api/src/main/java/br/com/intergado/purchases/WhatsAppNotifier.java) | Chamadas HTTP ao Evolution (incluindo a lista de grupos) e envio aos números de teste e grupos (em segundo plano na mudança de status). |
| [`caddy/`](../caddy/README.md) | `host/intergado.caddy.template` (site do Caddy do host) e `Caddyfile`/`Caddyfile.local` (profile `standalone`). |
| [`scripts/deploy-compose.sh`](../scripts/deploy-compose.sh) | Deploy: valida o `.env`, constrói, sobe na ordem e confere health e HTTPS; `--check` só valida. |
| [`scripts/install-host-caddy.sh`](../scripts/install-host-caddy.sh) | Gera e instala `/etc/caddy/sites/intergado.caddy` do `.env`, valida e recarrega; `--print` só mostra. |
| [`compose.evolution.yaml`](../compose.evolution.yaml) | Evolution API, PostgreSQL e Redis próprios, apenas para testes. |
| [`services/analytics-api/src/main/java/br/com/intergado/analytics/AuthFilter.java`](../services/analytics-api/src/main/java/br/com/intergado/analytics/AuthFilter.java) | Valida no Quarkus o mesmo cookie de sessão, consultando o SQLite. |
| [`services/analytics-api/src/main/java/br/com/intergado/analytics/AnalyticsResource.java`](../services/analytics-api/src/main/java/br/com/intergado/analytics/AnalyticsResource.java) | Agregações de compras para o dashboard. |
| [`services/purchases-api/src/main/resources/schema.sql`](../services/purchases-api/src/main/resources/schema.sql) | Tabelas, restrições e índices SQLite. |
| [`services/purchases-api/src/main/resources/data.sql`](../services/purchases-api/src/main/resources/data.sql) | Quatro fazendas e sete compras de exemplo, inseridas com `INSERT OR IGNORE`. |
| [`compose.yaml`](../compose.yaml) | Três serviços e volume persistente `sqlite_data`. |
| [`dev-purchases.sh`](../dev-purchases.sh), [`dev-quarkus.sh`](../dev-quarkus.sh) | Inicialização local das APIs com variáveis da raiz. |

No Compose, o Spring Boot deve ficar saudável antes da inicialização do Quarkus, e ambos devem ficar saudáveis antes do serviço web. Somente o serviço web publica uma porta no host. As APIs e o Swagger são acessados por meio do proxy web.

## 4. Modelo de dados atual

### `farms`

Campos: `id`, `name` único, `balance_date`, `herd_balance`, `adepara_balance`, `sources` e `demo`. A API aceita `name`, `balanceDate`, `herdBalance`, `adeparaBalance` e `sources`. Os saldos não podem ser negativos. O nome não pode se repetir. Ao renomear uma fazenda pela API, os registros de compra cujo campo `farm` corresponde exatamente ao nome anterior são atualizados.

Os quatro registros iniciais são:

| Fazenda | Data do último lançamento datado | Saldo da planilha | Saldo Adepará |
| --- | --- | ---: | ---: |
| Santa Cruz | 25/02/2021 | 2.881 | 2.676 |
| Ilha Verde | 15/02/2021 | 3.985 | 3.337 |
| Novo Mundo | 10/03/2021 | 2.271 | 2.617 |
| Campo Verde | 17/03/2021 | 923 | 895 |

Esses valores são **históricos e têm datas diferentes**. Não representam o tamanho atual dos rebanhos. A relação entre saldo interno e saldo Adepará ainda precisa de interpretação e conciliação operacional. O campo `sources` é texto separado por vírgulas; não existe tabela de fontes ou proveniência por linha.

### `purchase_requests`

Campos: `id`, `title`, `farm`, `category`, `requester`, `supplier`, `amount`, `status`, `requested_at`, `updated_at` e `demo`. `farm` ainda é texto, sem chave estrangeira para `farms`; a API de compras não valida se a fazenda informada já foi cadastrada. A listagem retorna no máximo 100 solicitações recentes e permite filtrar por status. Os sete registros iniciais são **ilustrativos**, não foram importados das planilhas. Bases antigas podem conservar compras com a fazenda fictícia “Boa Vista”; a inicialização não altera esses dados.

Os status disponíveis são `RECEIVED`, `QUOTING`, `AWAITING_APPROVAL`, `APPROVED`, `ORDERED`, `DELIVERED` e `PAID`. A API analítica conta como “em andamento” todos os registros fora de `DELIVERED` e `PAID`. Ela calcula total, aguardando aprovação, concluídos, valor estimado, valor pago, grupos por status/categoria/fazenda e contagem diária dos últimos sete dias. Os indicadores são de **compras**, não de produtividade ou estoque do gado.

### Autenticação: `users`, `login_codes`, `sessions`

`users` guarda `email` (minúsculo), `name`, `role` (`LEITOR`, `OPERADOR`, `ADMIN`), `active`, `created_by`, `updated_at`, `updated_by` e `last_login_at`. Bases antigas recebem as colunas em `UserService.migrate()`, e seus usuários viram `ADMIN` com `created_by = '.env'`. Na inicialização, `UserService.bootstrap()` cria como `ADMIN` os e-mails de `AUTH_ADMIN_EMAILS` que ainda não existem (sem alterar os existentes); se não houver administrador ativo, reativa esses e-mails como `ADMIN`; e apaga sessões de usuários inativos. Regras da tela: ninguém altera o próprio perfil ou desativa o próprio acesso, e sempre resta um administrador ativo. Desativar apaga as sessões do usuário. `login_codes` guarda o hash SHA-256 de `email:código`, tentativas, validade e uso; `sessions` guarda o hash SHA-256 do token do cookie, o e-mail e a validade. Nem códigos nem tokens ficam em texto puro no banco.

Regras: código de 6 dígitos válido por `AUTH_CODE_MINUTES` (10), no máximo 5 tentativas, uso único; pedir novo código invalida os anteriores, e só um código é gerado a cada 60 segundos por e-mail. O pedido sempre responde `202` com a mesma mensagem, autorizado ou não. Sessões duram `AUTH_SESSION_DAYS` (7). Sessões vencidas e códigos com mais de um dia são apagados a cada login bem-sucedido.

### `integration_settings`

Chave `(integration, name)`, `value`, `updated_at` e `updated_by` (e-mail da sessão). Só guarda valores alterados na tela; ao salvar um campo vazio, a linha é apagada e volta a valer o `.env`. Os campos possíveis são definidos em `IntegrationSettings.DEFINITIONS`; para um novo integrador, acrescente uma definição ali.

### Entrada de mensagens: `authorized_chats`, `message_events`, `attachments`

Etapa 1 do [plano do Fluxo 1](PLANO_FLUXO_PAGAMENTO.md). `authorized_chats` (chave `connector`, `chat_id`) lista as conversas cuja captura foi autorizada; conversas são desativadas, não apagadas. `message_events` guarda um registro por evento recebido (`NEW`, `EDIT`, `DELETE`) e nunca o altera: conector, conta, conversa, ID externo, remetente, autor original, encaminhamento, mensagem citada, data da mensagem, da captura e do recebimento, texto e o JSON bruto (até 256 KB). `dedupe_key` define a reentrega: o `eventId` do conector quando houver; senão um `NEW` e um `DELETE` por ID externo e um `EDIT` por texto distinto. `attachments` guarda a referência do anexo no conector e começa `PENDING`. Desde a etapa 2, o `MediaDownloader` baixa os anexos do Evolution para `MEDIA_DIR` (`storage_path` relativo), grava `sha256` e tamanho calculados, conta `attempts` e agenda `next_attempt_at`; depois de 5 falhas, ou com `sha256` divergente ou arquivo acima de `MEDIA_MAX_BYTES`, fica `FAILED` com `error`. A transcrição ainda não existe.

### Casos: `cases`, `case_versions`, `case_messages`

Etapa 3 do plano. `cases` guarda tipo (`PAYMENT`, `HERD`, `PURCHASE`; só `PAYMENT` tem campos definidos, em `CaseService.CaseType`), responsável, versão atual e quem criou e alterou. O código mostrado (`AP-001`) vem do tipo e do `id`. `case_versions` guarda os campos em JSON com autor e motivo e nunca é alterada: uma correção cria a versão seguinte e exige o `baseVersion` atual (`409` se outra pessoa salvou antes). Campos iguais não criam versão, e trocar só o responsável também não. Valor é gravado como `1250.50` e datas em ISO.

`case_messages` liga o caso à mensagem. O vínculo vale para todos os eventos com o mesmo ID externo, então edições e exclusões aparecem no caso e a mensagem sai da Entrada. Uma mensagem pode servir a mais de um caso. Desvincular preenche `unlinked_at` e `unlinked_by` e mantém a linha.

A situação não é gravada. Ela é calculada nesta ordem: `AWAITING_DATA` quando falta descrição, valor, favorecido ou destino; `AWAITING_DECISION` sem decisão vigente; `REFUSED` quando a decisão vigente é de recusa; `AWAITING_REVIEW` quando falta revisar a versão atual; senão `VALIDATED`. A lista de pendências inclui também anexos com falha ou aguardando download e o aviso de alçada.

### Decisões e revisões: `decisions`, `reviews`, `approvers`

Etapa 4 do plano. `decisions` registra quem decidiu (`APPROVED`, `REFUSED` ou `CANCELLED`), sobre qual versão, por qual mensagem (`evidence_message_id`, que precisa estar vinculada ao caso) e quando. A data da decisão é a da mensagem; sem mensagem, a informada. O autor vem da regra de alçada escolhida, do nome digitado ou do remetente da mensagem. Nada é apagado: `CANCELLED` retira a decisão vigente e exige uma nova.

A decisão vale enquanto as versões seguintes mantêm descrição, valor, favorecido e destino (`FieldDef.relevant`). Se um desses campos mudar, a decisão deixa de valer, mesmo que o valor volte ao anterior depois. `reviews` guarda uma revisão por versão (`UNIQUE case_id, version`): qualquer correção, relevante ou não, pede revisão nova. Decidir ou revisar uma versão que não é a atual devolve `409`.

`approvers` é a matriz de alçadas: pessoa, telefone ou e-mail, tipo de caso, escopo (trecho do destino, sem acento nem caixa) e limite opcional. Regras são desativadas, não apagadas. Ao registrar a decisão, o `ApproverService` compara o autor (pela regra escolhida ou pelo telefone do remetente, com ou sem o nono dígito) e grava o resultado em `competence`: `MATCH`, `NO_MATCH` ou `NO_MATRIX`, com a explicação em `competence_note`. Como a equipe ainda não validou a matriz, fora dela a decisão vale e o caso ganha a pendência `DECISION_WARNING`.

### Perguntas pelo WhatsApp: `case_questions`

Etapa 5 do plano. `POST /api/cases/{id}/ask` monta o texto a partir da versão atual (código, descrição, favorecido, destino, valor e vencimento) e o envia pelo Evolution a uma conversa de `authorized_chats` ativa. Não usa a lista de números de teste: só conversa com captura autorizada, porque a resposta precisa voltar pelo webhook. `case_questions` guarda a versão, a conversa, o texto, quem enviou e o `external_id` devolvido pelo Evolution (`key.id`). Sem esse ID, o envio é tratado como falha (`502`) e nada é gravado; WhatsApp desconectado devolve `503`.

A cada mensagem gravada, `MessageStore.linkQuestionMessages` vincula ao caso a própria pergunta (ela volta pelo webhook como `fromMe`) e toda mensagem nova cujo `quoted_external_id` é o ID da pergunta, com `linked_by = 'whatsapp'`. O mesmo roda depois do envio, para a resposta que chegar antes de o Evolution responder. Uma mensagem já desvinculada daquele caso não volta.

A resposta não decide nada. Enquanto nenhuma decisão a usar como evidência, nem for registrada depois de ela chegar, o caso tem a pendência `ANSWER_RECEIVED` ("Resposta de X à pergunta: …; registre a decisão"). Pergunta da versão vigente sem resposta acrescenta "pergunta enviada no WhatsApp, sem resposta" ao motivo de `AWAITING_DECISION`; uma pergunta de valor ou escopo anterior não conta.

### Importação de conversa exportada (etapa 7)

`ChatExportParser` lê o .txt de "Exportar conversa": cabeçalho `02/12/2026 14:35 - Nome: texto` (Android) ou `[02/12/2026, 14:35:12] Nome: texto` (iPhone), com ou sem AM/PM, e linhas sem cabeçalho continuam a mensagem anterior. Avisos do WhatsApp (grupo criado, pessoa adicionada, criptografia) são contados e descartados. Anexos vêm de `ARQUIVO.pdf (arquivo anexado)` ou `<anexado: ARQUIVO>`; `<Mídia oculta>` e "imagem ocultada" viram anexo `FAILED` sem arquivo. A ordem da data é dia/mês, a não ser que algum dia passe de 12 na segunda posição; com as duas ordens no mesmo arquivo, a importação pede a escolha. O arquivo não traz fuso: a tela pergunta o do celular (Brasília, Cuiabá, Campo Grande etc.).

`ChatExportImporter` grava pelo `MessageStore.ingest`, com conector `whatsapp_export`, conta `exportacao` e conversa igual ao nome digitado, que a própria importação autoriza (uma conversa desativada não é reaberta: `409`). O ID externo é o `sha256` de conversa, data local, autor, texto, anexos e a ordem entre mensagens iguais; por isso reimportar dá `DUPLICATE`, e uma exportação mais nova acrescenta só as mensagens novas. Os arquivos do .zip vão para `MEDIA_DIR` como `AVAILABLE`, com `sha256` calculado, e entram no sinal de duplicidade. Arquivo citado e ausente no .zip fica `FAILED`; reimportar com ele o completa. A rota de nova tentativa recusa anexos de exportação, porque não há conector de onde baixar.

### Duplicidade e execução: `flag_reviews`, `execution_events`

Etapa 6 do plano. O sinal de duplicidade é calculado pelo `DuplicateService`, como a situação: dois casos com o mesmo arquivo (`sha256`) nas evidências, ou o mesmo arquivo em mensagens diferentes do mesmo caso. Uma mensagem usada por dois casos também conta. O `sha256` vem do WhatsApp na chegada e é recalculado no download. O sinal não muda a situação nem junta casos; vira a pendência `DUPLICATE_FILE` até alguém registrar o que conferiu (`POST /api/cases/{id}/flags/review`, com nota obrigatória). Entre dois casos, a conferência vale para os dois. Desvincular a mensagem faz o sinal sumir. Na Entrada, cada anexo mostra os casos que já têm o mesmo arquivo (`sameFileCases`).

`execution_events` registra lançado (`LAUNCHED`), pago (`PAID`), baixado (`WRITTEN_OFF`) e conciliado (`RECONCILED`) com data (não futura), quem fez, versão do caso e evidência: uma mensagem vinculada ou uma referência (nº do lançamento, comprovante ou extrato). Não há ordem obrigatória. Antes de o caso estar validado, a observação é obrigatória e o caso ganha a pendência `EXECUTION_WARNING` até ser validado. Registro errado é desfeito com motivo (`voided_*`) e continua no histórico. O resumo do caso traz `execution` com a etapa vigente de cada tipo.

## 5. APIs e Swagger

| Método | Rota | Serviço | Finalidade |
| --- | --- | --- | --- |
| `POST` | `/api/auth/request-code` | Spring Boot | Pedir código (público; sempre `202`). |
| `POST` | `/api/auth/verify` | Spring Boot | Validar código e criar cookie de sessão (público). |
| `GET` | `/api/auth/me` | Spring Boot | E-mail, nome e perfil da sessão atual. |
| `GET`, `POST` | `/api/users` | Spring Boot | Listar e cadastrar usuários (`ADMIN`). |
| `GET` | `/api/users/roles` | Spring Boot | Perfis e descrições (`ADMIN`). |
| `PUT` | `/api/users/{email}` | Spring Boot | Alterar nome, perfil ou situação (`ADMIN`). |
| `POST` | `/api/auth/logout` | Spring Boot | Encerrar sessão (público). |
| `GET` | `/api/integrations` | Spring Boot | Configuração das integrações. |
| `PUT` | `/api/integrations/{chave}` | Spring Boot | Salvar campos de uma integração. |
| `GET`, `POST` | `/api/integrations/evolution/{connection,connect,groups,logout,test}` | Spring Boot | Estado, pareamento, grupos, desconexão e teste do WhatsApp. |
| `POST` | `/api/ingest/messages` | Spring Boot | Entrada de mensagens dos conectores, com `Authorization: Bearer INGEST_TOKEN` (sem sessão). `201` gravada, `200` reentrega (mesmo `id`), `202` conversa não autorizada (nada gravado). |
| `GET` | `/api/messages` | Spring Boot | Mensagens gravadas, com anexos, nome da conversa e casos vinculados; filtros `chatId`, `unlinked=true` (só as sem caso) e `limit` (1 a 500) (`OPERADOR`). |
| `POST` | `/api/ingest/evolution/webhook` | Spring Boot | Webhook do Evolution (`messages.upsert`, `messages.edited`), com o mesmo token. Outros eventos: `200` e descarte. |
| `GET` | `/api/messages/attachments/{id}/file` | Spring Boot | Arquivo do anexo baixado, como download (`OPERADOR`). |
| `POST` | `/api/messages/attachments/{id}/retry` | Spring Boot | Devolve à fila um anexo `FAILED`; `409` nos demais (`OPERADOR`). |
| `GET`, `POST` | `/api/integrations/evolution/webhook` | Spring Boot | Consulta ou ativa o webhook do Evolution para `webhookUrl` com o `INGEST_TOKEN` (`ADMIN`). |
| `GET` | `/api/cases/types` | Spring Boot | Tipos de caso e seus campos (nome, rótulo, tipo, obrigatoriedade). |
| `GET` | `/api/cases` | Spring Boot | Casos com situação e pendências; filtros `type` e `status`. |
| `GET` | `/api/cases/{id}` | Spring Boot | Caso, versões (mais nova primeiro) e mensagens vinculadas com edições e anexos. |
| `POST` | `/api/cases` | Spring Boot | Cria `{ type, fields, assignee?, messageIds? }` na versão 1 (`OPERADOR`). |
| `PUT` | `/api/cases/{id}` | Spring Boot | Nova versão `{ baseVersion, fields, reason, assignee? }`; motivo obrigatório se algum campo mudar (`OPERADOR`). |
| `POST`, `DELETE` | `/api/cases/{id}/messages[/{messageId}]` | Spring Boot | Vincula `{ messageIds }` ou desvincula uma mensagem (`OPERADOR`). |
| `POST` | `/api/cases/{id}/decisions` | Spring Boot | Registra `{ version, result, approverId?, authorName?, evidenceMessageId?, decidedAt?, note? }`; `result` é `APPROVED`, `REFUSED` ou `CANCELLED` (`OPERADOR`). |
| `POST` | `/api/cases/{id}/reviews` | Spring Boot | Revisão da versão atual `{ version, note? }` pelo usuário logado; `409` se faltar dado ou a versão já tiver revisão (`OPERADOR`). |
| `GET`, `POST` | `/api/cases/{id}/ask` | Spring Boot | `GET`: texto da pergunta, conversas autorizadas e a sugerida. `POST { version, chatId }`: envia pelo WhatsApp; `409` sem dados completos ou com versão antiga, `503` com o WhatsApp desconectado (`OPERADOR`). |
| `POST` | `/api/cases/{id}/execution` | Spring Boot | Etapa da execução `{ version, kind, occurredOn, responsible, reference?, evidenceMessageId?, note? }` (`OPERADOR`). |
| `POST` | `/api/cases/{id}/execution/{eventId}/void` | Spring Boot | Desfaz um registro `{ reason }`; `409` se já desfeito (`OPERADOR`). |
| `POST` | `/api/cases/{id}/flags/review` | Spring Boot | Conferência de um sinal de duplicidade `{ sha256, otherCaseId?, note }` (`OPERADOR`). |
| `GET`, `POST`, `PUT` | `/api/approvers[/{id}]` | Spring Boot | Matriz de alçadas; leitura a partir de `OPERADOR`, escrita só `ADMIN`. |
| `POST` | `/api/integrations/whatsapp-export` | Spring Boot | Importa a exportação de conversa do WhatsApp (multipart: `file` .zip ou .txt, `chatName`, `zone`, `dateOrder` `AUTO`/`DMY`/`MDY`, `dryRun`); devolve o resumo (mensagens, período, anexos, novas e repetidas). Até 100 MB (`ADMIN`). |
| `GET`, `POST` | `/api/integrations/ingest-chats` | Spring Boot | Conversas autorizadas para captura; o `POST` cria ou altera `{ connector, chatId, name, active }` (`ADMIN`). |
| `GET` | `/api/farms` | Spring Boot | Listar fazendas. |
| `GET` | `/api/farms/{id}` | Spring Boot | Consultar fazenda. |
| `POST` | `/api/farms` | Spring Boot | Cadastrar fazenda e saldos. |
| `PUT` | `/api/farms/{id}` | Spring Boot | Editar todos os campos de entrada. |
| `GET` | `/api/purchases` | Spring Boot | Listar até 100 compras; filtro opcional `status`. |
| `GET` | `/api/purchases/{id}` | Spring Boot | Consultar compra. |
| `POST` | `/api/purchases` | Spring Boot | Criar compra com status `RECEIVED`. |
| `PUT` | `/api/purchases/{id}` | Spring Boot | Editar título, fazenda, categoria, solicitante, fornecedor e valor. |
| `PUT` | `/api/purchases/{id}/status` | Spring Boot | Alterar status. |
| `GET` | `/api/analytics/overview` | Quarkus | Consultar indicadores agregados. |

Todas as rotas `/api/*`, exceto as três públicas de login, respondem `401` sem sessão válida e `403` sem o perfil exigido: leituras para todos; `POST`/`PUT` em compras e fazendas a partir de `OPERADOR`; `/api/users` e `/api/integrations` (inclusive leitura) só `ADMIN`; `/api/messages` (inclusive leitura) a partir de `OPERADOR`, por conter dados pessoais; `/api/cases` com leitura para todos e escrita a partir de `OPERADOR`; `/api/approvers` com leitura a partir de `OPERADOR` e escrita só `ADMIN`; `/api/cases/{id}/ask` a partir de `OPERADOR`, inclusive o `GET`, porque lista as conversas autorizadas (o `LEITOR` vê o texto das mensagens dentro do caso, mas não baixa anexos); `/api/ingest/*` fica fora da sessão e exige o `INGEST_TOKEN`; outras escritas, `ADMIN` por padrão. O Quarkus só tem leitura e exige apenas sessão ativa. O Swagger, o OpenAPI e os health checks continuam públicos; as chamadas feitas pelo Swagger usam o cookie do navegador, então é preciso entrar no painel antes.

Com as portas padrão, o Swagger de cadastros e compras fica em `http://localhost:5173/swagger-ui/index.html` no desenvolvimento ou `http://localhost:3000/swagger-ui/index.html` no Docker. O Swagger de indicadores fica nos mesmos hosts em `/q/swagger-ui`. Os contratos OpenAPI estão em `/v3/api-docs` e `/q/openapi`, respectivamente. As APIs Java também expõem `/actuator/health` e `/q/health/ready` em suas portas internas.

## 6. Planilhas e decisões sobre os dados

Os quatro arquivos estão em [`docs/planilhas/`](planilhas/). A análise completa, com referências a abas e células, está em [AVALIACAO_PLANILHAS_DASHBOARDS.md](AVALIACAO_PLANILHAS_DASHBOARDS.md).

| Arquivo | Fazendas | Possível uso após tratamento |
| --- | --- | --- |
| `01_Controle_gado.xlsx` | Santa Cruz, Ilha Verde, Novo Mundo, Campo Verde | Histórico de movimentações e saldos por fazenda. |
| `01_Fichas_rotacionado_SC_M_JUL_2026.xlsx` | Santa Cruz | Manejo dos módulos e pastos, com separação entre ocorrido e planejado. |
| `01_Rendimento_bois_da_ração.xlsx` | Ilha Verde, Novo Mundo, Santa Cruz | Lotes e ganho de peso, após padronizar fórmulas e conciliar saídas. |
| `01_Aplicação_PT_SANTA_CRUZ_2024-25.xlsx` | Santa Cruz | Planejamento de área e quantidades de produtos, sem comprovação de aplicação realizada. |

Pontos de qualidade que precisam acompanhar qualquer importação futura:

- Há movimentações sem data e datas fora de ordem no controle de gado. Não atribuir datas automaticamente.
- A coluna `COMPRA` também contém registros descritos como nascimento ou desmama; a classificação exige leitura da descrição.
- As fichas de manejo misturam observações, fórmulas e projeções. Alguns caches de fórmulas estão desatualizados e há erros `#REF!` na aba `PARADO`.
- Um lote de ração pode ter mais de uma saída. As fórmulas de ganho diário não têm a mesma base em todas as abas.
- A planilha de aplicação fornece quantidades **planejadas**; faltam datas de execução, unidades confirmadas, preços e compras realizadas.

O modelo recomendado na avaliação inclui cadastro canônico de fazenda, pasto e módulo, movimentação de rebanho, ciclo de pastejo, lote e saída de ração, plano de tratamento e lote de importação com linha de origem. Nada disso além da tabela simples `farms` foi implementado ainda.

## 7. Execução e configuração

### Desenvolvimento local

Requisitos: Java 17, Maven para o Spring Boot, Node/npm para o React e acesso às dependências na primeira execução. O Quarkus usa o Maven Wrapper incluído em `services/analytics-api` (Maven 3.9.16). A partir da raiz, abra três terminais:

```bash
./dev-purchases.sh
./dev-quarkus.sh
cd web && npm install && npm run dev
```

Abra `http://localhost:5173` ou `http://IP_DA_MAQUINA:5173`. Os scripts Java leem [`.env.example`](../.env.example) depois que ele for copiado para `.env`; o Vite lê o `.env` da raiz diretamente. O SQLite local é `data/intergado.db`. O diretório `data/` e o arquivo `.env` são locais e não devem ser substituídos sem considerar os dados e ajustes do usuário.

| Variável | Valor padrão | Efeito |
| --- | --- | --- |
| `APP_LISTEN_HOST` | `0.0.0.0` | Endereço de escuta do Vite. |
| `APP_DEV_PORT` | `5173` | Porta do Vite. |
| `API_LISTEN_HOST` | `0.0.0.0` | Endereço de escuta das APIs Java no perfil de desenvolvimento. |
| `PURCHASES_API_PORT` | `8080` | Porta do Spring Boot em desenvolvimento e alvo do proxy Vite. |
| `ANALYTICS_API_PORT` | `8081` | Porta do Quarkus em desenvolvimento e alvo do proxy Vite. |
| `WEB_PORT` | `3000` | Porta publicada pelo Compose para o site. |
| `PURCHASES_API_URL` | derivada do host/porta | Alvo opcional do proxy Vite para Spring Boot. |
| `ANALYTICS_API_URL` | derivada do host/porta | Alvo opcional do proxy Vite para Quarkus. |
| `AUTH_ADMIN_EMAILS` | vazio | Administradores iniciais (criados se não existirem; reativados só se não houver administrador ativo). Nome antigo aceito: `AUTH_ALLOWED_EMAILS`. |
| `RESEND_API_KEY` | vazio | Chave do Resend. Vazio: o código só aparece no log do Spring Boot. |
| `AUTH_EMAIL_FROM` | `Intergado <onboarding@resend.dev>` | Remetente. O endereço de teste do Resend só entrega ao dono da conta. |
| `AUTH_COOKIE_SECURE` | `false` | `true` em HTTPS. |
| `AUTH_CODE_MINUTES`, `AUTH_SESSION_DAYS` | `10`, `7` | Validade do código e da sessão. |
| `CADDY_DOMAIN` | `intergado.localhost` no `.env.example` | Domínio do site, nos dois modos. No Caddy do host, nunca `localhost`. |
| `COMPOSE_PROFILES`, `CADDYFILE`, `CADDY_HTTP_PORT`, `CADDY_HTTPS_PORT` | vazio, `./caddy/Caddyfile`, `80`, `443` | Só no modo `standalone` (`COMPOSE_PROFILES=standalone`). |
| `COMPOSE_FILE` | `compose.yaml` | `compose.yaml:compose.evolution.yaml` inclui o Evolution em todos os comandos e no deploy. |
| `EVOLUTION_*`, `WHATSAPP_*` | ver [EVOLUTION_API.md](EVOLUTION_API.md#variáveis) | Evolution API e WhatsApp; parte delas também editável na tela Integrações. |
| `TELEGRAM_*` | ver [TELEGRAM.md](TELEGRAM.md#variáveis) | Bot do Telegram; `TELEGRAM_CHATS`, `TELEGRAM_ENABLED` e `TELEGRAM_NOTIFY_STATUSES` também editáveis na tela. |
| `INGEST_TOKEN` | vazio | Token dos conectores em `/api/ingest/*`. Vazio ou com menos de 24 caracteres: entrada desativada (`503`). |
| `EVOLUTION_WEBHOOK_URL` | `http://purchases-api:8080/api/ingest/evolution/webhook` | Endereço que o Evolution chama; também editável na tela Integrações. |
| `MEDIA_DIR` | `../../data/media` (dev), `/data/media` (Compose) | Pasta dos anexos baixados. |
| `MEDIA_MAX_BYTES` | `52428800` | Limite por anexo; acima dele o anexo fica `FAILED` sem download. |

### Docker Compose

```bash
cp .env.example .env
docker compose up --build -d
docker compose ps
```

Abra `http://localhost:3000`, salvo ajuste em `WEB_PORT`. O volume `sqlite_data` guarda o arquivo SQLite. `docker compose down` preserva o volume; `docker compose down -v` o remove e **apaga os dados da demonstração**. Os serviços Java no Compose mantêm portas internas 8080/8081; as variáveis `API_LISTEN_HOST` e `*_API_PORT` documentadas acima controlam o fluxo de desenvolvimento local.

## 8. Diagnóstico conhecido

| Sintoma | Causa já observada / verificação |
| --- | --- |
| `Detected Maven Version (3.8.7) is not supported` no Quarkus | Usar `./dev-quarkus.sh` ou `services/analytics-api/./mvnw quarkus:dev`, que usam Maven 3.9.16. |
| `No plugin found for prefix 'quarckus'` | Erro de digitação: o prefixo correto é `quarkus`. |
| `BindException: Endereço já em uso` na porta 8080 | Já há outro processo escutando na porta. Conferir com `ss -ltnp` e encerrar a instância duplicada ou mudar `PURCHASES_API_PORT` em `.env`. O mesmo princípio vale para 8081 e 5173. |
| Dashboard mostra “Serviços indisponíveis” | O React precisa das três respostas. Verificar Spring Boot, Quarkus, proxy e `GET /api/farms`, `/api/purchases`, `/api/analytics/overview`. |
| Painel volta para o login ou APIs respondem `401` | Sessão ausente, vencida ou usuário desativado na tela **Usuários**. Entrar de novo. |
| API responde `403` | O perfil do usuário não permite a operação; um administrador altera o perfil na tela **Usuários**. |
| Nenhum administrador consegue entrar | Coloque um e-mail em `AUTH_ADMIN_EMAILS` e reinicie o `purchases-api`: sem administrador ativo, ele volta como `ADMIN`. |
| Código não chega | Procurar `Falha ao enviar` no log do Spring Boot; conferir `RESEND_API_KEY` e domínio verificado do remetente. Sem chave, o código está no log (`Código de acesso para`). Novo código só após 60 s. |
| WhatsApp: “não conectado” ou “Evolution API não respondeu” | Parear em Integrações → Conectar; conferir se `compose.evolution.yaml` está ativo e se `EVOLUTION_API_KEY` é a mesma nos dois lados. Ver [EVOLUTION_API.md](EVOLUTION_API.md#comportamento-e-diagnóstico). |
| Caddy `standalone` não sobe: `port is already allocated` | As portas 80/443 estão em uso (Caddy do host ou, nesta máquina, `jev-caddy-1`). Tire `standalone` de `COMPOSE_PROFILES` ou ajuste `CADDY_HTTP_PORT`/`CADDY_HTTPS_PORT`. Let's Encrypt exige 80/443 livres. |
| Caddy do host responde `502` | O Nginx não está em `127.0.0.1:WEB_PORT`: `docker compose ps`, `curl http://127.0.0.1:3000/health`; se mudou `WEB_PORT`, rode `./scripts/install-host-caddy.sh`. |
| Aviso de certificado no navegador | Certificado interno do Caddy (`*.localhost` ou `localhost`). Confiar na CA: DEPLOY.md, seção 1.1, passo 5. |
| Contagens diferentes de 7 compras e 4 fazendas | O banco persiste entre reinicializações. As inserções iniciais usam `INSERT OR IGNORE`; registros já existentes são preservados. |

As verificações feitas durante a implementação incluíram build das duas APIs e do frontend, respostas `200` para OpenAPI/Swagger via proxy, cadastro e edição de fazenda e compra em **SQLite temporário**, retorno `409` para nome duplicado e atualização do nome da fazenda nas compras associadas. Isso não substitui uma execução de ponta a ponta no ambiente atual; não há indicação de que os serviços estejam ativos neste momento.

O login foi verificado em 30/10/2026 com os JARs compilados e um SQLite temporário: `401` sem sessão nas duas APIs, `202` idêntico para e-mail autorizado e não autorizado, `400` para e-mail inválido, intervalo de 60 s, código errado/reutilizado e bloqueio após 5 tentativas com `401`, login aceitando e-mail em maiúsculas, cookie `HttpOnly; SameSite=Lax`, acesso às duas APIs com sessão, `401` com token falso e após logout, desativação de e-mail removido da lista e falha do Resend (chave inválida) registrada no log sem deixar código pendente. O envio real por uma conta Resend não foi testado.

**Controle de versão:** a aplicação foi registrada no commit `fe1f439`. O `.env` e o banco `data/intergado.db` são dados locais e não devem ser incluídos por engano.

## 9. Limitações e próximos passos

1. **Importação auditável das planilhas:** criar entidades por linha, preservar arquivo/aba/célula, registrar erros, tratar datas Excel, distinguir planejado de realizado e impedir duplicação na reimportação.
2. **Modelo canônico:** relacionar compras à fazenda por identificador, cadastrar pastos/produtos/unidades e definir regras de mudança de nome. O vínculo atual usa texto.
3. **Dashboards rurais reais:** histórico de movimentos, manejo, ração e insumos só devem ser publicados após as regras de negócio e qualidade de dados acima.
4. **Interface de administração:** compras e fazendas são cadastradas e editadas no painel. Não há exclusão (nem pela API) nem histórico de alterações; a compra continua ligada à fazenda pelo nome.
5. **Operação para múltiplos usuários:** login por e-mail, HTTPS (Caddy), cadastro de usuários e perfis existem. Faltam limite de pedidos por IP, histórico completo de alterações de usuários (só o último `updated_by` fica gravado), perfis por fazenda, backup, migrações de schema e testes de integração; avaliar PostgreSQL quando a demonstração evoluir para uso compartilhado.
6. **Integrações propostas:** o WhatsApp tem o envio de teste via Evolution API e, desde 02/12/2026, a rota genérica de entrada de mensagens (`/api/ingest/messages`) e o adaptador do webhook do Evolution com download de anexos, os casos de pagamento com as telas Entrada, Casos e Caso (etapa 3) decisões, revisões, alçadas e Pendências (etapa 4) a pergunta pelo WhatsApp com vínculo da resposta (etapa 5) o sinal de duplicidade com a execução financeira (etapa 6) e a importação de conversas exportadas (etapa 7, 03/12/2026); falta o teste com WhatsApp pareado; o restante está em [PLANO_FLUXO_PAGAMENTO.md](PLANO_FLUXO_PAGAMENTO.md). IA, OpenSearch, fornecedores e Realtec constam da documentação de oportunidades, mas não estão implementados.
7. **Tela Integrações:** restrita a `ADMIN`; falta histórico de alterações (só o último `updated_by` fica gravado).

As dúvidas de negócio que bloqueiam indicadores mais fortes estão listadas no fim de [AVALIACAO_PLANILHAS_DASHBOARDS.md](AVALIACAO_PLANILHAS_DASHBOARDS.md): confirmação de eventos realizados, definição do rendimento da ração, significado das diferenças de saldos, unidades dos produtos e identificadores oficiais de pastos/módulos.

## 10. Histórico resumido de decisões

1. Criar uma demonstração web com React, Spring Boot e Quarkus, organizada em três serviços.
2. Trocar o banco de demonstração para SQLite para dispensar instalação de PostgreSQL.
3. Permitir que frontend e APIs escutem em `0.0.0.0` no desenvolvimento e configurar host/portas via `.env`.
4. Adicionar Maven Wrapper ao Quarkus após incompatibilidade do Maven global 3.8.7.
5. Avaliar as quatro planilhas, identificar as quatro fazendas e exibir seus saldos históricos de forma separada.
6. Mover o resumo de fazendas para a API/SQLite, permitir escrita por API e adicionar Swagger aos dois serviços.
7. Registrar arquitetura e sequência em Mermaid e SVG.
8. Adicionar login sem senha: código de 6 dígitos enviado via Resend, lista de e-mails autorizados por variável de ambiente e todas as rotas `/api/*` protegidas nas duas APIs (sem Spring Security; filtro próprio e sessão no SQLite).
9. Fase 1 do WhatsApp: Evolution API 2.3.7 em Compose separado, tela **Integrações** para cadastrar dados dos integradores (valor da tela > `.env` > padrão, segredos só no `.env`), mensagens apenas para números de teste e, depois, grupos escolhidos na tela (`WHATSAPP_GROUPS`).
10. Adicionar Caddy na frente do Nginx para HTTPS, com endereço, modo de certificado e portas no `.env`; o Nginx e as rotas não mudaram.
11. Adotar o padrão de borda do projeto `jev` (02/11/2026): Caddy geral do host com um arquivo por projeto em `/etc/caddy/sites/`, gerado do `.env` por `scripts/install-host-caddy.sh`; Nginx só em `127.0.0.1:WEB_PORT` (com `GET /health`); Caddy do projeto no profile `standalone` com `caddy/Caddyfile` e `caddy/Caddyfile.local`; `scripts/deploy-compose.sh` no lugar do `docker compose up` manual. As variáveis `CADDY_SITE_ADDRESS`, `CADDY_TLS` e `CADDY_LISTEN_HOST` saíram; os serviços ganharam `restart: unless-stopped`.
12. Cadastro de usuários e perfis (02/11/2026): tela **Usuários** e `/api/users`, perfis `LEITOR`/`OPERADOR`/`ADMIN` verificados por rota no `AuthFilter`. `AUTH_ADMIN_EMAILS` (antes `AUTH_ALLOWED_EMAILS`, ainda aceito) deixa de sincronizar a lista: só cria os administradores iniciais e os recupera se não houver administrador ativo. Usuários são desativados, não apagados.
13. Cadastro e edição de fazendas e edição completa de compras no painel (03/11/2026), para `OPERADOR` e `ADMIN`, com as rotas já existentes. A fazenda da compra passa a ser escolhida da lista cadastrada. O `FarmController` devolve `{ error }` nos `ResponseStatusException` (409 de nome repetido, 404) para a tela mostrar o motivo.
14. Entrada de mensagens independente do conector (02/12/2026), etapa 1 do [plano do Fluxo 1](PLANO_FLUXO_PAGAMENTO.md): a especificação cita o WACLI e o app usa o Evolution, então cada conector terá um adaptador para `POST /api/ingest/messages`. A rota usa token próprio (`INGEST_TOKEN`), grava só conversas autorizadas, guarda o evento antes de qualquer interpretação e trata a reentrega pelo `dedupe_key`.
15. Adaptador do Evolution e download de mídia (02/12/2026), etapa 2 do plano: o webhook entra por `/api/ingest/evolution/webhook` com o mesmo `INGEST_TOKEN`, enviado pelo Evolution como header. No Evolution 2.3.7, edição e exclusão só chegam em `messages.edited`. O download manda ao Evolution a mensagem completa guardada no JSON bruto, para não depender do banco dele; falha vira nova tentativa agendada e, no fim, `FAILED` recuperável pelo operador.
16. Casos com versões e evidências (02/12/2026), etapa 3 do plano: só o pagamento tem campos (os da especificação de 05/11/2026). A situação é calculada a partir da versão e das evidências, para não divergir dos dados; o vínculo vale para a mensagem inteira (com edições e exclusões); desvincular deixa registro; correção exige motivo e a versão de base.
17. Decisão, revisão e alçadas (02/12/2026), etapa 4 do plano: a decisão é de quem respondeu no grupo e é registrada pelo operador, com a mensagem como prova; a revisão é de quem está logado. Validado exige aprovação vigente e revisão da versão atual. Mudar valor ou escopo derruba a decisão; qualquer correção derruba a revisão. A matriz de alçadas só gera aviso até a equipe validá-la; o resultado da conferência fica gravado na decisão, para não mudar se a matriz mudar depois.
18. Pergunta pelo WhatsApp (02/12/2026), etapa 5 do plano: vai só para conversas com captura autorizada, não para os números de teste dos avisos, porque a resposta tem de voltar ao app. A resposta é reconhecida por citar a pergunta (`quoted_external_id`), não pelo texto; ela entra no caso como evidência e vira pendência, mas a decisão continua sendo registrada por uma pessoa.
19. Duplicidade e execução financeira (02/12/2026), etapa 6 do plano: o sinal é calculado a partir dos vínculos, não gravado, para não ficar desatualizado quando alguém desvincula uma mensagem; só a conferência é gravada. Hash igual não prova despesa igual, então nada é bloqueado nem juntado. A execução segue a especificação: sem sequência rígida, com responsável e evidência, e pagamento antes da validação é aceito com explicação e fica visível como pendência.
20. Importação de conversa exportada (03/12/2026), etapa 7 do plano: passa pelo mesmo `MessageStore.ingest` dos conectores, para valer a mesma regra de escopo e de repetição, mas por uma rota com sessão de `ADMIN`, porque quem envia é uma pessoa, não um conector. A exportação não tem ID de mensagem nem fuso: o ID é derivado do conteúdo (reimportar não duplica) e o fuso é escolhido na tela. Conferir antes de importar é obrigatório na tela. Caddy e Nginx aceitam até 100 MB só nessa rota; as demais continuam com o limite de antes.

Este arquivo é um retrato do projeto, não uma fonte alternativa de dados operacionais. Ao alterar APIs, modelo, configuração ou importação, atualize também esta memória, o [README](../README.md), o [roteiro](ROTEIRO_AVALIACAO_APP.md) e os diagramas afetados.
