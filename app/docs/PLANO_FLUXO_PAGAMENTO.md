# Plano · entrada de mensagens e Fluxo 1 (aprovação de pagamento)

Plano de 02/12/2026 para implementar no app a especificação "Nexo - especificação textual dos fluxos" (revisão de 05/11/2026, cópia em [FLUXO_PROCESSO.md](FLUXO_PROCESSO.md)). Começa pela entrada comum de mensagens, da qual o Fluxo 1 depende. Tudo fica no `purchases-api` e no SQLite atual, sem serviço novo.

## Conector

A especificação diz que o **WACLI** foi escolhido como conector, com a conta Android preparada, e cita Cloudflare com Pi Durable como direção provável. O app usa o **Evolution API**, que hoje só envia mensagens.

O app não fica preso a nenhum dos dois: recebe mensagens por uma rota própria (`POST /api/ingest/messages`) e cada conector tem um adaptador pequeno. O do Evolution vem primeiro, porque já está instalado e serve para testar. O do WACLI entra quando a equipe confirmar a escolha. Conector, base operacional e memória do agente ficam separados, como pede a especificação.

## Fora deste plano

- **Extração automática dos campos por IA.** O agente (Pi) é externo e vai ler e escrever pela mesma API do painel. No início, o operador preenche o rascunho no painel.
- **Integração com Realtec e AgroHUB.** Lançamentos continuam manuais; o app registra o que alguém confirmar, com o comprovante.
- **Telas dos fluxos 2 (rebanho) e 3 (compras/cotações).** As tabelas já aceitam o tipo do caso, então o modelo não muda depois.

## Modelo de dados

| Tabela | Conteúdo |
| --- | --- |
| `authorized_chats` | Grupos e conversas cuja captura foi autorizada. Mensagem de fora desse escopo é descartada antes de ser gravada. |
| `message_events` | Conector, conta, conversa, ID externo, tipo (nova, edição, exclusão), remetente, autor original e indicação de encaminhamento, data da mensagem e da captura, texto e o conteúdo bruto recebido. Uma reentrega técnica devolve o mesmo registro; edições entram como evento novo. |
| `attachments` | Arquivo ligado à mensagem: referência no conector, caminho no volume, tipo, `sha256` e situação (pendente, disponível, com falha), mais a transcrição de áudio. |
| `cases` | Tipo (`PAYMENT`, `HERD`, `PURCHASE`), situação do registro, responsável e versão atual. |
| `case_versions` | Campos do caso em JSON, com autor e motivo. Nunca é sobrescrita: cada correção cria uma versão nova. |
| `case_messages` | Liga o caso às mensagens e anexos que servem de evidência. |
| `decisions` | Decisão de negócio: autor, ação, valor ou escopo, resultado (aprovada, recusada, cancelada), mensagem de evidência e versão do caso a que se refere. |
| `reviews` | Revisão do registro: quem conferiu, quando e qual versão. |
| `case_flags` | Sinais de duplicidade possível, divergência e falha de mídia. Separados das situações do caso, sem substituí-las. |
| `execution_events` | Lançado, pago, baixado e conciliado, cada um com evidência e responsável. Sem ordem obrigatória, para comportar o pagamento direto antes do lançamento. |
| `approvers` | Quem pode decidir o quê: pessoa (telefone e e-mail), tipo de caso e escopo. Enquanto a equipe não validar, o sistema só avisa e não bloqueia. |

**Regra central.** Um caso só fica *validado* quando a mesma versão tem uma decisão aprovada por quem tem competência para a etapa e uma revisão humana. Se o valor ou o escopo mudar, o app cria uma versão nova e o caso volta para revisão e decisão. Silêncio ou falta de decisão aparece como pendência, nunca como recusa.

## Rotas

- `POST /api/ingest/messages`: autenticada por um token do conector no `.env`, não pelo cookie de sessão. Idempotente.
- `POST /api/ingest/evolution/webhook`: converte o evento `messages.upsert` do Evolution para o formato acima.
- `GET /api/messages?unlinked=true`: caixa de entrada com as mensagens ainda sem caso.
- `GET/POST /api/cases`, `PUT /api/cases/{id}` (versão nova), `POST /api/cases/{id}/decisions`, `/reviews` e `/execution`.
- `GET /api/cases/{id}`: versões, evidências, decisões, revisões, sinais e motivo da pendência. Agente e painel leem a mesma resposta.
- `POST /api/cases/{id}/ask`: manda no WhatsApp a pergunta ("Conta AP-012, fornecedor X, R$ Y: posso registrar o pagamento como autorizado?") e guarda o ID da mensagem enviada. A resposta que citar essa mensagem fica vinculada ao caso como candidata a decisão; alguém ainda precisa confirmar.

Permissões em `Role.required`: `LEITOR` consulta casos, `OPERADOR` lê mensagens, cria casos e revisa, e o registro de decisões passa a depender também de `approvers`.

## Telas

1. **Pendências**: fila filtrada por tipo e motivo (falta dado, falta decisão, aguardando revisão, sinal ativo).
2. **Caso**: campos da versão atual, linha do tempo das mensagens e anexos, decisões, revisões e histórico de versões.
3. **Entrada**: mensagens sem caso, com "criar caso" e "vincular a caso".
4. **Integrações**: lista de conversas autorizadas e estado do webhook.

## Etapas (um commit cada, com testes)

1. Schema, rota de ingestão e idempotência. Testes: reentrega não cria registro novo, edição cria evento novo, conversa fora do escopo é descartada.
2. Adaptador do webhook do Evolution e download de mídia para o volume. Falha de download fica registrada como pendência recuperável.
3. Casos, versões, vínculos com mensagens e as telas Entrada e Caso.
4. Decisões, revisões, regra de validação, `approvers` (só avisando) e a tela Pendências.
5. Pergunta pelo WhatsApp e vínculo da resposta que cita a pergunta.
6. Sinal de duplicidade por `sha256` (marca, não junta casos) e registro da execução financeira.
7. Importação de uma exportação de conversa do WhatsApp (`.txt` com anexos) pela mesma rota de ingestão, para testar com uma amostra histórica pequena antes da captura contínua.

Ao fim da etapa 7, os seis critérios de aceite do piloto podem ser testados: os itens 1, 2, 3 e 5 por testes automáticos, e os itens 4 e 6 com a amostra histórica.

## Pendências que dependem da equipe

Nenhuma trava as etapas 1 a 3:

- WACLI ou Evolution para a captura de verdade.
- Matriz de alçadas: quem aprova o quê.
- Lista de grupos autorizados.
- Política de edição e exclusão de mensagens.
- Retenção e acesso a mídia com dados pessoais (LGPD).
- Onde o agente Pi vai rodar e como vai se autenticar.

## Andamento

| Etapa | Situação |
| --- | --- |
| 1 | Concluída em 02/12/2026: tabelas `authorized_chats`, `message_events` e `attachments`; `POST /api/ingest/messages` (token `INGEST_TOKEN`), `GET /api/messages` e `/api/integrations/ingest-chats`. Testes em `MessageStoreTest` e `RoleTest`. |
| 2 | Concluída em 02/12/2026: `POST /api/ingest/evolution/webhook` (`EvolutionWebhook`), ativação do webhook por `POST /api/integrations/evolution/webhook`, download de anexos para `MEDIA_DIR` com novas tentativas (`MediaDownloader`), arquivo e nova tentativa em `/api/messages/attachments/{id}`. Testes em `EvolutionWebhookTest` e `MediaDownloaderTest`. Falta o teste com WhatsApp pareado. |
| 3 | Concluída em 02/12/2026: tabelas `cases`, `case_versions` e `case_messages`; rotas `/api/cases` (criação, nova versão com motivo e `baseVersion`, vínculo e desvínculo de mensagens, tipos e campos) e `GET /api/messages?unlinked=true`; telas **Entrada** (`#entrada`), **Casos** (`#casos`) e **Caso** (`#casos/{id}`). Só o tipo `PAYMENT` tem campos. A situação é calculada: aguardando dados ou aguardando decisão. Testes em `CaseServiceTest`. |
| 4 | Concluída em 02/12/2026: tabelas `decisions`, `reviews` e `approvers`; rotas `POST /api/cases/{id}/decisions`, `POST /api/cases/{id}/reviews` e `/api/approvers`; telas **Pendências** (`#pendencias`) e **Alçadas** (`#alcadas`), e o painel **Decisão e revisão** no caso. Validado exige decisão de aprovação vigente e revisão da versão atual; a alçada só gera aviso. Testes em `CaseDecisionTest` e `RoleTest`. |
| 5 | Concluída em 02/12/2026: tabela `case_questions`; `GET`/`POST /api/cases/{id}/ask` (texto, conversas e envio pelo Evolution, que devolve o ID da mensagem); a mensagem enviada e as respostas que a citam entram no caso sozinhas, e a resposta fica como pendência "Resposta recebida" até alguém registrar a decisão. Botão **Perguntar no WhatsApp** e lista de perguntas no caso. Testes em `QuestionServiceTest` e `RoleTest`. Falta o teste com WhatsApp pareado. |
| 6 | Concluída em 02/12/2026: sinal de duplicidade calculado pelo `sha256` dos anexos vinculados (mesmo arquivo em dois casos ou em duas mensagens do mesmo caso), com conferência em `flag_reviews` e aviso na Entrada; execução financeira em `execution_events` (lançado, pago, baixado, conciliado), sem ordem obrigatória, com responsável, evidência e desfazer com motivo. Diferença do plano: `case_flags` não foi criada, porque o sinal é calculado; só a conferência é gravada. Testes em `CaseSignalsTest`. |
| 7 | Concluída em 03/12/2026: `POST /api/integrations/whatsapp-export` (`ADMIN`, multipart) lê a exportação do WhatsApp (.zip com o .txt e os arquivos, ou só o .txt; Android e iPhone; português, inglês e espanhol) e grava cada mensagem por `MessageStore.ingest`, a mesma entrada dos conectores, com o conector `whatsapp_export`. Conferência antes de importar (`dryRun`), fuso escolhido na tela e ordem da data descoberta pelo arquivo. Reimportar não duplica; uma exportação mais nova acrescenta só o que falta e completa arquivos que faltaram antes. Painel **Importar conversa exportada do WhatsApp** em Integrações. Diferença do plano: não é a rota `/api/ingest/messages` (que usa o token do conector), e sim uma rota com sessão de `ADMIN` que chama o mesmo serviço. Testes em `ChatExportParserTest` e `ChatExportImporterTest`. |
