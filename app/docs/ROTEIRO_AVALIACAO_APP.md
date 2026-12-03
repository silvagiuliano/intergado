# Roteiro para iniciar e avaliar o Intergado

O painel mostra **fazendas e solicitações de compra**. Os quatro saldos iniciais das fazendas foram cadastrados a partir do resumo de `01_Controle_gado.xlsx`; as linhas completas das planilhas de gado, manejo, ração e aplicação ainda não foram importadas. Veja a avaliação em [AVALIACAO_PLANILHAS_DASHBOARDS.md](AVALIACAO_PLANILHAS_DASHBOARDS.md).

## 1. Iniciar

No terminal, a partir da raiz do projeto:

```bash
cd /opt/devel/app/projeto_augusto
cp -n .env.example .env   # preencha AUTH_ADMIN_EMAILS e RESEND_API_KEY
docker compose up --build -d
docker compose ps
```

O resultado esperado de `docker compose ps` é `purchases-api` e `analytics-api` como **healthy**, e `web` como **Up**. A primeira execução pode demorar porque baixa imagens e dependências. O SQLite é um arquivo compartilhado pelos serviços; não há contêiner nem porta de banco de dados.

Abra **https://\<CADDY_DOMAIN\>** (Caddy do host, ex.: `https://intergado.localhost`) ou **http://localhost:3000** (Nginx direto) no navegador da máquina que executa o Docker. Com nomes `*.localhost` ou `localhost`, o certificado é interno e o navegador mostra um aviso até a CA local ser confiável; veja [HTTPS com Caddy](../README.md#https-com-caddy). Se o projeto roda em um servidor remoto, encaminhe a porta 3000 por SSH ou acesse o endereço desse servidor conforme sua rede permitir.

Para executar os três serviços diretamente em **modo de desenvolvimento**, siga os comandos do [README](../README.md#desenvolvimento-local). Os endereços de escuta e portas ficam no `.env` da raiz; com os valores padrão, a interface fica em `http://IP_DA_MAQUINA:5173`.

## 2. Entrar

A primeira tela pede um e-mail. Informe um endereço listado em `AUTH_ADMIN_EMAILS` (ou cadastrado na tela **Usuários**), clique em **Enviar código** e digite o código de 6 dígitos recebido. Sem `RESEND_API_KEY`, o código aparece no log: `docker compose logs purchases-api | grep "Código de acesso"`. O e-mail logado, o perfil e o botão **Sair** ficam no topo do painel.

Como administrador, abra **Usuários** no menu lateral e cadastre um segundo e-mail como **Leitor**. Ao entrar com ele, os botões **Nova solicitação**, **Nova fazenda** e **Editar**, a troca de status e os menus **Integrações** e **Usuários** não aparecem. Volte ao administrador e mude o perfil para **Operador**: na próxima ação, a escrita em compras passa a valer.

## 3. Conferir a tela inicial

Depois do login, o painel deve abrir com o título **Visão das fazendas** e quatro cartões: Santa Cruz, Ilha Verde, Novo Mundo e Campo Verde. Cada cartão mostra a data e o saldo histórico da própria fazenda. Abaixo aparecem quatro indicadores de compras, gráfico de atividade, categorias e uma tabela de solicitações recentes. As compras iniciais são identificadas como **Exemplo**.

No banco de demonstração recém-criado, os valores esperados são:

| Indicador | Valor inicial |
| --- | ---: |
| Solicitações | 7 |
| Em andamento | 5 |
| Aguardando aprovação | 1 |
| Valor estimado | R$ 54.650,00 |

Se você já criou solicitações, os valores serão diferentes. O botão de atualização no topo recarrega os dados.

## 4. Avaliar o fluxo principal

1. Na tabela, busque por **pivô**. A solicitação “Peças para pivô central” deve aparecer. Limpe a busca e experimente o filtro **Aguardando aprovação**.
2. Clique em **Nova solicitação**. Cadastre um item de teste, por exemplo: título `Mangueira de irrigação`, fazenda `Santa Cruz`, categoria `Manutenção`, solicitante `Teste de avaliação`, valor `250,00`. O campo fornecedor pode ficar vazio.
3. Confirme que a nova linha aparece com status **Recebido** e que o total de solicitações aumenta em 1.
4. Na coluna **Atualizar**, mude o status dessa linha para **Em cotação**. Confirme que o selo muda. Experimente o filtro **Em cotação**.
5. Atualize a página do navegador. O registro e o status devem continuar lá, pois ficam salvos no arquivo SQLite.
6. Volte ao topo e confira se os cartões e a distribuição por categoria refletem o item criado.
7. Clique no lápis ao lado do status da linha criada. Mude o valor para `300,00` e o fornecedor para `Teste`, salve e confira a linha e o valor estimado. O status não muda nessa janela.
8. No bloco **Fazendas**, clique em **Nova fazenda** e cadastre `Fazenda Teste` com saldo `10`. Tente cadastrar de novo o nome `Santa Cruz`: a janela mostra “Já existe uma fazenda com este nome”.
9. Em **Editar** no cartão de `Fazenda Teste`, troque o nome para `Fazenda Teste 2`. Solicitações ligadas ao nome antigo passam para o novo nome. Na **Nova solicitação**, a fazenda é escolhida entre as cadastradas.

O cadastro de teste permanece no banco. Esta versão não exclui solicitações nem fazendas, nem pela interface nem pela API; use um título que deixe claro que se trata de teste.

## 5. Conferir as APIs e o Swagger

As rotas `/api/*` exigem sessão. Pelo terminal, peça o código, confirme-o guardando o cookie e use-o nas chamadas:

```bash
curl --noproxy '*' -fsS -X POST -H 'Content-Type: application/json' -d '{"email":"seu@email.com"}' http://localhost:3000/api/auth/request-code
curl --noproxy '*' -fsS -c /tmp/intergado.cookies -X POST -H 'Content-Type: application/json' -d '{"email":"seu@email.com","code":"123456"}' http://localhost:3000/api/auth/verify
curl --noproxy '*' -fsS -b /tmp/intergado.cookies http://localhost:3000/api/purchases
curl --noproxy '*' -fsS -b /tmp/intergado.cookies http://localhost:3000/api/farms
curl --noproxy '*' -fsS -b /tmp/intergado.cookies http://localhost:3000/api/analytics/overview
```

No navegador, faça login no painel antes de usar o Swagger: ele aproveita o mesmo cookie. Abra `http://localhost:3000/swagger-ui/index.html` para cadastrar ou editar fazendas e compras. Abra `http://localhost:3000/q/swagger-ui` para consultar a documentação da API de indicadores. As APIs Java ficam atrás do Nginx, por isso essas URLs usam a mesma porta 3000 do site. Para testar uma edição sem criar dados extras, consulte primeiro o ID da fazenda e envie todos os campos no `PUT /api/farms/{id}`.

## 6. Integrações e WhatsApp (opcional)

Abra **Integrações** no menu lateral. Confira a origem de cada valor (salvo na tela, do `.env` ou padrão), altere um campo e salve. Para testar o envio pelo WhatsApp, suba também o Evolution API e siga o passo a passo em [EVOLUTION_API.md](EVOLUTION_API.md#como-testar).

## 7. Diagnosticar problemas

```bash
docker compose ps
docker compose logs --tail=100 purchases-api analytics-api web
```

- **Tela não abre:** verifique se `web` está `Up` e se a porta 3000 está livre.
- **Código não chega:** procure `Falha ao enviar` em `docker compose logs purchases-api`. Confira `RESEND_API_KEY` e se o remetente usa um domínio verificado; `onboarding@resend.dev` só entrega para o dono da conta Resend. Novo código só é gerado 60 segundos após o anterior.
- **E-mail correto, mas nada acontece:** ele precisa estar cadastrado e ativo na tela **Usuários** (ou em `AUTH_ADMIN_EMAILS`, criado na inicialização).
- **Mensagem “Seu perfil não permite esta operação”:** o perfil do usuário não inclui a ação; um administrador altera na tela **Usuários**.
- **Tela abre sem dados:** confira os logs de `purchases-api` e `analytics-api`.
- **Dados iniciais não batem:** o volume SQLite persiste entre reinicializações. Verifique se já houve cadastros anteriores.

## 8. Parar e reiniciar

```bash
docker compose down
docker compose up -d
```

Esses comandos mantêm os dados. **Não use `docker compose down -v` se quiser preservá-los**, pois `-v` remove o volume que contém o arquivo SQLite.

## 6.1 Entrada e casos de pagamento (opcional)

Precisa de mensagens capturadas: `INGEST_TOKEN` no `.env`, uma conversa autorizada e o webhook ativo ([EVOLUTION_API.md](EVOLUTION_API.md#recebimento-de-mensagens)).

1. Abra **Entrada**. Marque as mensagens de um mesmo pedido e clique em **Criar caso**. Preencha só a descrição e o valor e salve.
2. O caso abre com a situação **Aguardando dados** e a lista do que falta. As mensagens marcadas aparecem em **Evidências** e saíram da Entrada.
3. Em **Corrigir campos**, preencha favorecido e destino. Sem motivo, o salvamento é recusado. Com motivo, a situação passa a **Aguardando decisão** e o **Histórico de versões** mostra a versão 2 com os campos alterados.
4. Edite uma das mensagens no WhatsApp. A edição aparece no caso, abaixo da original, e não volta para a Entrada.
5. Em **Desvincular**, confirme: a mensagem volta para a Entrada.
6. Como `ADMIN`, abra **Alçadas** e crie uma regra para quem aprova pagamentos, com o telefone usado no grupo e um limite acima do valor do caso.
7. No caso, peça a aprovação no grupo e vincule a resposta. Em **Registrar decisão**, escolha **Aprovado** e a mensagem da resposta. A decisão aparece como dentro da alçada e a situação passa a **Aguardando revisão**.
8. Em **Registrar revisão**, confirme que conferiu campos e evidências. O caso fica **Validado**.
9. Corrija o valor (com motivo). A decisão deixa de valer e o caso volta para **Aguardando decisão**. Registre outra aprovação por alguém fora da matriz: a decisão vale, mas o caso aparece em **Pendências** com **Aviso de alçada**.
10. Com o WhatsApp conectado, abra um caso com os dados completos e clique em **Perguntar no WhatsApp**. Escolha o grupo e envie. A pergunta chega no grupo e aparece em **Evidências** como "Esta conta (app)".
11. No celular, responda à pergunta citando a mensagem (segurar e tocar em **Responder**). A resposta entra no caso, não aparece na Entrada e gera **Resposta recebida** em Pendências. Uma resposta sem citar a pergunta vai para a Entrada.
12. Em **Perguntas no WhatsApp**, use **Registrar decisão com esta resposta**. A resposta fica como "já considerada" e sai das pendências.
13. Mande o mesmo PDF duas vezes no grupo. Na Entrada, a segunda cópia mostra "mesmo arquivo em AP-…" depois que a primeira estiver num caso. Crie um caso com a segunda: os dois casos mostram o sinal de duplicidade. Em **Marcar como conferido**, escreva o que conferiu; o sinal some das pendências dos dois.
14. Num caso validado, use **Registrar execução**: registre **Pago** com a referência do PIX e depois **Lançado** com o número do Realtec, nessa ordem. Sem mensagem nem referência, o registro é recusado. Em **Desfazer**, informe o motivo: o registro fica riscado no histórico.
15. Num caso ainda não validado, registre **Pago**: a observação passa a ser obrigatória e o caso ganha **Execução sem validação** em Pendências.

### Sem WhatsApp conectado: conversa exportada

Não precisa de `INGEST_TOKEN` nem de Evolution.

16. No celular, abra um grupo de pagamentos, toque em **Mais → Exportar conversa → Anexar mídia** e salve o .zip.
17. Como `ADMIN`, abra **Integrações** e desça até **Importar conversa exportada do WhatsApp**. Escolha o .zip, confira o nome da conversa e o fuso do celular e clique em **Conferir arquivo**. Confira o período e a quantidade de mensagens e anexos; com datas trocadas, mude **Ordem da data** e confira de novo.
18. Clique em **Importar**. Em **Entrada**, as mensagens aparecem com a marca **Importada**, com os PDFs e fotos abríveis. Siga os passos 1 a 3 e 13 com elas.
19. Importe o mesmo arquivo de novo: o resultado mostra 0 nova(s). Uma exportação feita dias depois acrescenta só as mensagens novas.

## O que avaliar nesta versão

Observe clareza dos indicadores, nomes das categorias e status, facilidade de localizar uma compra, dados necessários no cadastro e fluxo real de aprovação da fazenda. Registre também quais campos precisam identificar fazenda, pasto, produto e responsável para integrar futuramente as planilhas.

IA, OpenSearch, Realtec, perfis por fazenda e a importação completa das planilhas não fazem parte desta versão. O WhatsApp envia mensagens de teste e recebe mensagens das conversas autorizadas, que viram casos de pagamento com decisão, revisão e aviso de alçada; do caso, o app pergunta no grupo e reconhece a resposta que cita a pergunta. Arquivos iguais geram sinal de duplicidade, e a execução financeira é registrada no caso. Uma conversa exportada do WhatsApp pode ser importada para testar com o histórico.
