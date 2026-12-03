# Deploy

Como publicar o Intergado em um servidor Linux com Docker Compose e HTTPS pelo Caddy geral do host, no mesmo padrão do projeto `jev`: um `caddy.service` atende todos os projetos, cada um com o seu arquivo em `/etc/caddy/sites/`. Para uma máquina sem Caddy no host, veja [Caddy do projeto (standalone)](#caddy-do-projeto-standalone). Detalhes da borda em [caddy/README.md](../caddy/README.md).

O repositório tem duas pastas: `app/`, com a aplicação, e `agent-nexo/`, com a documentação do Agente Nexo. **Todos os comandos deste guia rodam de dentro de `app/`**, onde ficam o `.env`, os arquivos do Compose e os scripts. Servidores instalados antes dessa organização (17/11/2026) precisam de uma migração única: veja [Servidor instalado antes da pasta `app/`](#servidor-instalado-antes-da-pasta-app).

Esta é uma aplicação de **demonstração**. O deploy descrito aqui serve para homologação e avaliação. Para produção ainda faltam backup automático, histórico de alterações e monitoramento (ver [Limitações](#limitações)).

## Visão geral

```text
Internet ──► Caddy do host :443 ──► 127.0.0.1:WEB_PORT web (Nginx) ──► purchases-api (Spring Boot)
             (/etc/caddy/sites/intergado.caddy)                   └─► analytics-api (Quarkus)
                                                                          │
                                                            SQLite no volume sqlite_data
Opcional: compose.evolution.yaml ──► Evolution API + PostgreSQL + Redis (WhatsApp de teste)
```

| Serviço | Imagem / build | Porta publicada |
| --- | --- | --- |
| `web` | `web/Dockerfile` (Node 24 → Nginx) | `127.0.0.1:WEB_PORT` (3000), alvo do Caddy do host |
| `purchases-api` | `services/purchases-api/Dockerfile` (Java 17) | nenhuma |
| `analytics-api` | `services/analytics-api/Dockerfile` (Java 17) | nenhuma |
| `evolution-api` (opcional) | `evoapicloud/evolution-api:v2.3.7` | `EVOLUTION_LISTEN_HOST:EVOLUTION_PORT` (127.0.0.1:8090) |
| `caddy` (só profile `standalone`) | `caddy:2-alpine` | `CADDY_HTTP_PORT` (80) e `CADDY_HTTPS_PORT` (443) |

Volumes: `sqlite_data` (banco), `caddy_data`/`caddy_config` (só standalone) e, com o Evolution, `evolution_instances`, `evolution_postgres` e `evolution_redis`.

| Script | Uso |
| --- | --- |
| `./scripts/deploy-compose.sh [--check] [--skip-build]` | Valida o `.env`, constrói, sobe na ordem certa e confere os health checks e o HTTPS do domínio |
| `./scripts/build-dist.sh [--out DIR] [--with-base-images]` | Na máquina de build: gera em `./dist` o pacote de produção com as imagens prontas ([Deploy por pacote](#deploy-por-pacote-dist)) |
| `./scripts/install-host-caddy.sh [--print]` | Gera `/etc/caddy/sites/intergado.caddy` do `.env`, valida e recarrega o Caddy do host |

## Requisitos do servidor

- Ubuntu 24.04 (ou outro Linux com systemd) com Docker Engine e o plugin Docker Compose (`docker compose version`).
- Caddy do host instalado pelo repositório oficial (seção 1.1).
- 2 vCPU e 2 GB de RAM, no mínimo; o build das imagens Java usa mais memória que a execução. Com o Evolution, prefira 4 GB.
- Acesso ao repositório Git e à internet (imagens Docker, dependências Maven e npm, Let's Encrypt, Resend).
- Para HTTPS com certificado público: um domínio com registro DNS `A` (e `AAAA`, se houver IPv6) apontando para o servidor, e TCP 80/443 e UDP 443 abertos.

## 1. Preparar o servidor

```bash
sudo apt-get update && sudo apt-get install -y git curl
# Docker: https://docs.docker.com/engine/install/
sudo usermod -aG docker "$USER"   # entre de novo na sessão depois
sudo systemctl enable docker
```

### 1.1 Caddy do host (padrão)

Mesmo procedimento do `jev`. Se o Caddy do host já estiver instalado e com `import /etc/caddy/sites/*.caddy` no Caddyfile principal (por exemplo, pelo deploy do `jev`), pule para a [seção 2](#2-obter-o-código).

Use o repositório oficial do Caddy: o pacote `caddy` do `universe` é a série 2.6, antiga.

1. Libere 80, 443 e 2019 (API de administração, só loopback):

   ```bash
   sudo ss -ltnp '( sport = :80 or sport = :443 or sport = :2019 )'
   # apache2/nginx: sudo systemctl disable --now apache2 nginx
   # Caddy de um projeto em Compose: docker compose stop caddy
   ```

2. Instale:

   ```bash
   sudo apt update && sudo apt install -y curl gnupg
   sudo install -d -m 0755 /etc/apt/keyrings
   curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' \
     | sudo gpg --dearmor -o /etc/apt/keyrings/caddy-stable.gpg
   echo "deb [signed-by=/etc/apt/keyrings/caddy-stable.gpg] https://dl.cloudsmith.io/public/caddy/stable/deb/debian any-version main" \
     | sudo tee /etc/apt/sources.list.d/caddy-stable.list
   sudo chmod o+r /etc/apt/keyrings/caddy-stable.gpg /etc/apt/sources.list.d/caddy-stable.list
   sudo apt update && sudo apt install -y caddy
   caddy version && systemctl status caddy
   ```

3. Caddyfile principal com um arquivo por projeto:

   ```bash
   sudo cp /etc/caddy/Caddyfile /etc/caddy/Caddyfile.orig
   sudo install -d -m 0755 /etc/caddy/sites
   printf '{\n\temail administrador@example.com\n}\n\nimport /etc/caddy/sites/*.caddy\n' \
     | sudo tee /etc/caddy/Caddyfile
   ```

4. Firewall, para domínio real. Com `ufw` (instalado, normalmente inativo no 24.04):

   ```bash
   sudo ufw allow OpenSSH
   sudo ufw allow 80/tcp && sudo ufw allow 443/tcp && sudo ufw allow 443/udp
   sudo ufw enable
   ```

   O Docker publica portas por fora do `ufw`; o que protege os serviços é publicá-los só em `127.0.0.1`, como faz este Compose.

5. Nomes locais (`*.localhost`): a CA interna do Caddy aparece no primeiro acesso. Para o navegador confiar:

   ```bash
   CA=/var/lib/caddy/.local/share/caddy/pki/authorities/local/root.crt
   sudo cp "$CA" /usr/local/share/ca-certificates/caddy-local.crt && sudo update-ca-certificates
   sudo cat "$CA" > /tmp/caddy-root.crt
   sudo apt install -y libnss3-tools
   certutil -d sql:$HOME/.pki/nssdb -A -t "C,," -n "Caddy Local CA" -i /tmp/caddy-root.crt   # Chrome
   ```

   No Firefox (snap), importe `/tmp/caddy-root.crt` em Configurações → Certificados → Autoridades. O `sudo caddy trust` grava no NSS do root e não alcança o navegador do usuário.

Certificados e estado ACME ficam em `/var/lib/caddy`; logs do site em `/var/log/caddy/intergado.log` e do serviço em `journalctl -u caddy`. Atualize com `sudo apt upgrade caddy`; `sudo systemctl reload caddy` aplica configuração sem derrubar conexões.

## 2. Obter o código

```bash
git clone <url-do-repositório> intergado
cd intergado/app
```

O nome do projeto no Compose define o prefixo dos contêineres e volumes (ex.: `intergado_sqlite_data`). Ele vem de `COMPOSE_PROJECT_NAME=intergado` no `.env` (seção 3). Sem essa variável, o Compose usaria o nome da pasta, `app`, e criaria volumes novos e vazios. Não mude o valor depois da primeira subida.

## 3. Configurar o `.env`

```bash
cp .env.example .env
chmod 600 .env
```

O `.env` fica fora do Git e guarda chaves; nunca faça commit dele. Ajuste ao menos, sem `standalone` em `COMPOSE_PROFILES`:

| Variável | Valor no servidor |
| --- | --- |
| `COMPOSE_PROJECT_NAME` | `intergado`, já no `.env.example`. Mantenha o mesmo valor em todas as atualizações |
| `CADDY_DOMAIN` | O domínio, ex.: `intergado.seudominio.com.br`, ou `intergado.localhost` para uso local. Cada projeto do host precisa de um nome próprio; `localhost` puro é recusado |
| `WEB_PORT` | `3000`, ou outra porta livre no loopback do servidor (diferente das usadas por outros projetos, ex.: `APP_PORT` do `jev`) |
| `AUTH_ADMIN_EMAILS` | Administradores iniciais, separados por vírgula. Os demais usuários são cadastrados na tela **Usuários** |
| `AUTH_COOKIE_SECURE` | `true`: o cookie de sessão só trafega em HTTPS |
| `RESEND_API_KEY` | Chave do Resend (`re_...`). Sem ela, ninguém recebe o código (ele vai só para o log) |
| `AUTH_EMAIL_FROM` | Remetente de um domínio verificado no Resend, **entre aspas**: `"Intergado <login@seudominio.com.br>"` |

Com `AUTH_COOKIE_SECURE=true`, o login pelo HTTP direto (`http://127.0.0.1:WEB_PORT`) deixa de funcionar; é o esperado em servidor. Em nomes `*.localhost` o navegador já resolve para 127.0.0.1, sem editar o `/etc/hosts`.

Para o WhatsApp de teste, veja a [seção do Evolution](#evolution-api-opcional).

## 4. Subir a aplicação e instalar o site

```bash
./scripts/deploy-compose.sh --check   # só valida
./scripts/deploy-compose.sh
./scripts/install-host-caddy.sh
curl -I https://intergado.seudominio.com.br/health
```

O primeiro build baixa dependências e leva alguns minutos. O `deploy-compose.sh` sobe as APIs, espera ficarem saudáveis, recria o Nginx, confere `http://127.0.0.1:WEB_PORT/health` e o HTTPS do domínio. No modo do host ele avisa quando o `caddy.service` está parado ou quando `/etc/caddy/sites/intergado.caddy` falta ou diverge do `.env`.

O `install-host-caddy.sh` gera `/etc/caddy/sites/intergado.caddy` a partir de `caddy/host/intergado.caddy.template`, valida como usuário `caddy`, restaura o arquivo anterior se a validação falhar e só então recarrega. Rode de novo sempre que mudar `CADDY_DOMAIN` ou `WEB_PORT`. Não edite a cópia em `/etc/caddy/sites`. Mudanças de site afetam todos os projetos; o script nunca recarrega sem validar.

## 5. Verificar

```bash
DOMINIO=intergado.seudominio.com.br
curl -sI http://$DOMINIO | head -3                                         # 308 para https://
curl -s  https://$DOMINIO/caddy-health                                     # {"status":"ok","service":"caddy","site":"intergado"}
curl -s  -o /dev/null -w '%{http_code}\n' https://$DOMINIO/api/purchases   # 401 sem sessão
docker compose exec purchases-api curl -fsS http://localhost:8080/actuator/health
docker compose exec analytics-api curl -fsS http://localhost:8081/q/health/ready
```

Depois, no navegador:

1. Abra `https://<domínio>`; o cadeado deve aparecer sem aviso.
2. Entre com um e-mail de `AUTH_ADMIN_EMAILS` e o código recebido.
3. Confira o painel, as telas **Usuários** e **Integrações** e o Swagger (`/swagger-ui/index.html` e `/q/swagger-ui`).

Se o e-mail não chegar, procure `Resend` em `docker compose logs purchases-api`.

## Deploy por pacote (`dist`)

Alternativa ao clone do Git: as imagens são construídas na sua máquina e o servidor recebe só o necessário para rodar. O servidor não precisa do código-fonte, de Maven, de Node nem de memória para o build; precisa de Docker com Compose e, para o HTTPS, do Caddy do host (seção 1.1).

Na máquina de build, dentro de `app/` e com tudo commitado:

```bash
./scripts/build-dist.sh                       # gera ./dist
./scripts/build-dist.sh --with-base-images    # inclui Caddy, Evolution, Postgres e Redis, para servidor sem Docker Hub
```

O pacote leva o nome da versão (`<data do commit>-<hash>`, no arquivo `VERSION`) e contém:

| Item | Conteúdo |
| --- | --- |
| `images/intergado-<versão>.tar.gz` | Imagens `intergado/purchases-api`, `intergado/analytics-api` e `intergado/web`, com a tag da versão |
| `images/base.tar.gz` | Só com `--with-base-images`: imagens de terceiros |
| `compose.yaml` | O mesmo do projeto, com `image:` no lugar de `build:` |
| `compose.evolution.yaml`, `.env.example`, `caddy/` | Iguais aos do projeto |
| `scripts/deploy-compose.sh`, `scripts/install-host-caddy.sh` | Os mesmos scripts; o deploy reconhece o pacote pelo `VERSION` e carrega as imagens em vez de construir |
| `docs/`, `LEIA-ME.md` | Este guia e o resumo da instalação |
| `SHA256SUMS` | Somas de verificação; o deploy confere as imagens antes de carregar |

Primeira instalação:

```bash
rsync -a --info=progress2 dist/ usuario@servidor:intergado/
ssh usuario@servidor
cd intergado
cp .env.example .env && chmod 600 .env   # ajuste como na seção 3
./scripts/deploy-compose.sh
./scripts/install-host-caddy.sh
```

Atualização (faça antes o backup do banco):

```bash
rsync -a --delete --exclude .env --exclude backups --info=progress2 dist/ usuario@servidor:intergado/
ssh usuario@servidor 'cd intergado && ./scripts/deploy-compose.sh'
```

O `--delete` tira do servidor as imagens do pacote anterior; o `.env` e os backups ficam. As imagens já carregadas continuam no Docker com a tag antiga: para voltar de versão, copie o pacote anterior do mesmo jeito e rode o deploy. Para liberar espaço, `docker image ls 'intergado/*'` e `docker image rm` nas versões que não quer mais.

Um servidor que hoje usa o clone do Git passa para o pacote sem perder dados, desde que o `.env` copiado mantenha o mesmo `COMPOSE_PROJECT_NAME`: os volumes são achados pelo nome, não pela pasta. Use uma pasta nova, copie o `app/.env` do clone para ela e rode o deploy de lá.

## Atualizar a versão

```bash
cd intergado/app
# antes: faça o backup do banco (seção abaixo)
git pull
./scripts/deploy-compose.sh
docker image prune -f
```

Se o servidor ainda tem o `.env` na raiz (`intergado/.env`), faça antes a migração da seção seguinte.

As tabelas são criadas com `CREATE TABLE IF NOT EXISTS` na inicialização do Spring Boot; os dados existentes ficam no volume. Se o `caddy/host/intergado.caddy.template` mudou, o deploy avisa que o site instalado diverge: rode `./scripts/install-host-caddy.sh`.

### Servidor instalado antes da pasta `app/`

Até 17/11/2026 a aplicação ficava na raiz do repositório e os comandos rodavam de `intergado/`. Depois do `git pull`, o código passa para `intergado/app/`, mas o `.env` não vai junto, porque fica fora do Git. Faça uma vez:

```bash
cd intergado
# antes: backup do banco, ainda no formato antigo (seção "Backup e restauração")
docker volume ls -q | grep sqlite_data   # ex.: intergado_sqlite_data → prefixo "intergado"
git pull
mv .env app/.env
grep -q '^COMPOSE_PROJECT_NAME=' app/.env || echo 'COMPOSE_PROJECT_NAME=intergado' >> app/.env
[ -d backups ] && mv backups app/
cd app
./scripts/deploy-compose.sh
```

`COMPOSE_PROJECT_NAME` tem de ser o prefixo dos volumes que já existem. Se o clone foi feito em outra pasta, o prefixo é o nome dela: ajuste o valor no `app/.env` antes do deploy. Depois do deploy, confira no painel se os dados e usuários continuam lá e se o WhatsApp segue pareado em **Integrações**.

Se algo der errado e o app subir vazio, os dados não foram apagados: estão no volume antigo. Pare (`docker compose down`, sem `-v`), corrija `COMPOSE_PROJECT_NAME` e rode o deploy de novo. Depois apague o volume vazio criado por engano (`docker volume rm app_sqlite_data`).

O site do Caddy do host não muda: o `install-host-caddy.sh` segue gerando o mesmo `/etc/caddy/sites/intergado.caddy`.

### Voltar para a versão anterior

```bash
git log --oneline -5
git checkout <commit-anterior>
./scripts/deploy-compose.sh
```

Se a versão nova alterou dados de forma incompatível, restaure também o backup do banco (abaixo). Depois de corrigir, volte com `git checkout main`.

Voltar para um commit anterior a `27b3c23` (de antes da pasta `app/`) tira os scripts de `app/`: o `.env` teria de voltar para a raiz e os comandos, para `intergado/`. Prefira um commit posterior.

## Backup e restauração do banco

O SQLite usa modo WAL. Copiar só o arquivo `.db` com os serviços em uso pode gerar uma cópia incompleta; use o comando `.backup` do SQLite, que faz uma cópia consistente com a aplicação no ar:

```bash
mkdir -p backups
VOLUME=intergado_sqlite_data   # <COMPOSE_PROJECT_NAME>_sqlite_data
docker run --rm -v "$VOLUME":/data:ro -v "$PWD/backups":/backup alpine:3.22 \
  sh -c 'apk add -q sqlite && sqlite3 /data/intergado.db ".backup /backup/intergado-$(date +%F-%H%M).db"'
```

As cópias ficam em `app/backups/` (fora do Git). Guarde-as também fora do servidor. Um agendamento diário pelo `cron` do host com o mesmo comando já cobre a demonstração.

Para restaurar:

```bash
docker compose stop purchases-api analytics-api
VOLUME=intergado_sqlite_data
docker run --rm -v "$VOLUME":/data -v "$PWD/backups":/backup alpine:3.22 \
  sh -c 'rm -f /data/intergado.db-wal /data/intergado.db-shm && cp /backup/intergado-AAAA-MM-DD-HHMM.db /data/intergado.db'
docker compose up -d
```

Os certificados ficam com o Caddy do host (`/var/lib/caddy`) e são reemitidos sozinhos se perdidos. Com o Evolution, o volume `evolution_instances` guarda o pareamento do WhatsApp: perdê-lo exige parear de novo.

## Evolution API (opcional)

Apenas para testes de WhatsApp; detalhes em [EVOLUTION_API.md](EVOLUTION_API.md).

1. No `.env`, gere a chave e a senha antes da primeira subida:

   ```bash
   echo "EVOLUTION_API_KEY=$(openssl rand -hex 24)"
   echo "EVOLUTION_POSTGRES_PASSWORD=$(openssl rand -hex 12)"
   ```

2. No `.env`, inclua o arquivo do Evolution no Compose; assim `deploy-compose.sh`, `up`, `down`, `ps` e `logs` já usam os dois:

   ```env
   COMPOSE_FILE=compose.yaml:compose.evolution.yaml
   ```

   Depois rode `./scripts/deploy-compose.sh`.

3. Mantenha `EVOLUTION_LISTEN_HOST=127.0.0.1`. O Spring Boot alcança o Evolution pela rede interna (`http://evolution-api:8080`); o painel `/manager` fica só no servidor. Para abri-lo do seu computador, use um túnel SSH: `ssh -L 8090:127.0.0.1:8090 usuario@servidor` e acesse `http://localhost:8090/manager`.
4. Pareie o WhatsApp pela tela **Integrações** do painel.

## Operação do dia a dia

| Tarefa | Comando |
| --- | --- |
| Estado dos serviços | `docker compose ps` |
| Logs | `docker compose logs -f --tail=100 purchases-api` (ou `web`, `analytics-api`); Caddy: `sudo journalctl -u caddy -f` |
| Reiniciar um serviço | `docker compose restart purchases-api` |
| Parar mantendo os dados | `docker compose down` |
| Parar e **apagar** banco e sessões | `docker compose down -v` |
| Conferir configuração e site do Caddy | `./scripts/deploy-compose.sh --check` |
| Liberar um e-mail ou mudar o perfil | Tela **Usuários** (administrador); vale na hora, sem reiniciar |
| Remover um acesso | Tela **Usuários** → **Desativar**; as sessões dele são encerradas |
| Recuperar o acesso de administrador | Coloque o e-mail em `AUTH_ADMIN_EMAILS` e rode `docker compose up -d purchases-api`; só tem efeito se não houver administrador ativo |

Todos os contêineres sobem sozinhos após reiniciar o servidor (`restart: unless-stopped`, com o serviço Docker habilitado). O Caddy do host sobe pelo systemd.

## Problemas comuns

| Sintoma | Causa provável e solução |
| --- | --- |
| `502 Bad Gateway` no domínio | O Nginx não responde em `127.0.0.1:WEB_PORT`: `docker compose ps`, `curl http://127.0.0.1:3000/health`; se mudou `WEB_PORT`, rode `./scripts/install-host-caddy.sh` |
| Domínio não responde / outro site aparece | Site não instalado ou divergente: `./scripts/deploy-compose.sh --check` e `./scripts/install-host-caddy.sh`. Confira `import /etc/caddy/sites/*.caddy` no `/etc/caddy/Caddyfile` |
| `CADDY_DOMAIN=localhost ... capturaria todos os projetos` | Use um nome próprio (`intergado.localhost`) ou o domínio real |
| `port is already allocated` no `caddy` do Compose | `standalone` ativo junto com o Caddy do host (ou outro projeto nas mesmas portas). Tire `standalone` de `COMPOSE_PROFILES` e rode `docker compose rm -sf caddy`, ou use outras portas com `Caddyfile.local` ([testes em HTTP](#testes-em-http-com-80443-ocupadas)) |
| App sobe vazio (sem compras, usuários ou WhatsApp pareado) depois de atualizar | O Compose criou volumes novos: falta `.env` em `app/` ou `COMPOSE_PROJECT_NAME` diferente do prefixo dos volumes antigos. Veja [Servidor instalado antes da pasta `app/`](#servidor-instalado-antes-da-pasta-app) |
| `docker compose` ou script não acha o `.env` / `compose.yaml` | Comando rodado da raiz do repositório; entre em `app/` |
| `docker compose ps` não mostra o Evolution | Falta `COMPOSE_FILE=compose.yaml:compose.evolution.yaml` no `.env` |
| Caddy não obtém certificado | DNS não aponta para o servidor, porta 80/443 fechada no firewall ou na nuvem, ou limite de emissões do Let's Encrypt. Veja `journalctl -u caddy` |
| Navegador avisa de certificado inválido | Nome `*.localhost` com a CA interna: confie na CA (seção 1.1, passo 5) |
| Login volta para a tela de e-mail | `AUTH_COOKIE_SECURE=true` acessando por HTTP, ou usuário não cadastrado/desativado na tela **Usuários** |
| Código não chega | `RESEND_API_KEY` vazia ou inválida, ou remetente fora de domínio verificado. Veja `docker compose logs purchases-api` |
| Painel mostra “Serviços indisponíveis” | `docker compose ps`: o Spring ou o Quarkus não ficou saudável. Veja os logs do serviço |
| `EVOLUTION_API_KEY` exigida ao subir | Faltou a chave no `.env` ao usar `compose.evolution.yaml` |
| Build sem memória (`Killed`) | Aumente a RAM ou crie swap; o build Maven é a etapa mais pesada |

## Checklist do deploy

- [ ] DNS do domínio aponta para o servidor
- [ ] Caddy do host ativo nas portas 80 e 443, com `import /etc/caddy/sites/*.caddy`; `WEB_PORT` e `8090` só em `127.0.0.1`
- [ ] `app/.env` criado com `chmod 600`, `COMPOSE_PROJECT_NAME=intergado`, `CADDY_DOMAIN`, `AUTH_ADMIN_EMAILS`, `AUTH_COOKIE_SECURE=true`, `RESEND_API_KEY` e `AUTH_EMAIL_FROM`, sem `standalone`
- [ ] `./scripts/deploy-compose.sh` sem erros nem avisos de Caddy
- [ ] `./scripts/install-host-caddy.sh` instalou `/etc/caddy/sites/intergado.caddy`
- [ ] HTTP redireciona para HTTPS e o certificado é válido
- [ ] Login por e-mail funciona
- [ ] Backup do banco testado (cópia e restauração)
- [ ] Opcional: Evolution no ar e WhatsApp pareado

## Caddy do projeto (standalone)

Para rodar o Intergado sozinho, sem Caddy no host (demonstração, máquina de desenvolvimento ou de testes). O serviço `caddy` do Compose só sobe com `COMPOSE_PROFILES=standalone`. Não use junto com o Caddy do host: os dois disputam as portas 80/443. Arquivos e detalhes em [caddy/README.md](../caddy/README.md).

| Arquivo (`CADDYFILE`) | Atende | Quando usar |
| --- | --- | --- |
| `./caddy/Caddyfile` (padrão) | HTTPS em `CADDY_DOMAIN`, HTTP redireciona | Servidor com domínio e portas 80/443 livres |
| `./caddy/Caddyfile.local` | Só HTTP, qualquer host, porta `CADDY_HTTP_PORT` | Testes na rede local, sem certificado |

### HTTPS com domínio

```env
COMPOSE_PROFILES=standalone
CADDY_DOMAIN=intergado.seudominio.com.br   # ou localhost (certificado interno)
CADDYFILE=./caddy/Caddyfile
CADDY_HTTP_PORT=80
CADDY_HTTPS_PORT=443
AUTH_COOKIE_SECURE=true
```

O Let's Encrypt valida pela porta 80: em outras portas, só funciona `CADDY_DOMAIN=localhost`, com o certificado interno (o navegador alerta; `curl -k`).

### Testes em HTTP com 80/443 ocupadas

É a configuração da máquina de desenvolvimento, onde 80/443 já estão com o Caddy de outro projeto (`jev-caddy-1`) e não há Caddy no host:

```env
COMPOSE_PROFILES=standalone
CADDY_DOMAIN=intergado.seudominio.com.br   # não muda o que é servido com Caddyfile.local
WEB_PORT=3000
CADDYFILE=./caddy/Caddyfile.local
CADDY_HTTP_PORT=8088
CADDY_HTTPS_PORT=8443                      # publicada, mas sem uso com Caddyfile.local
AUTH_COOKIE_SECURE=false                   # obrigatório em HTTP: com true o login não grava a sessão
# Evolution junto em todos os comandos docker compose e no deploy:
COMPOSE_FILE=compose.yaml:compose.evolution.yaml
```

| Endereço | Quem acessa |
| --- | --- |
| `http://<ip-da-máquina>:8088` | Qualquer computador da rede, pelo Caddy do projeto |
| `http://localhost:3000` | Só a própria máquina, direto no Nginx |
| `http://localhost:8090/manager` | Só a própria máquina, painel do Evolution |

### Subir e conferir

```bash
./scripts/deploy-compose.sh --check   # valida o .env sem mexer nos contêineres
./scripts/deploy-compose.sh           # ou --skip-build para reaproveitar as imagens
curl -s http://127.0.0.1:8088/caddy-health   # {"status":"ok","service":"caddy"}
curl -s http://127.0.0.1:8088/health         # {"status":"ok","service":"web"}
docker compose logs -f caddy
```

O deploy recria o Caddy depois do Nginx e confere `/caddy-health` e `/health` pela porta publicada. Com `Caddyfile`, também testa o HTTPS do domínio (falha vira aviso, porque depende de DNS e portas externas). Certificados ficam nos volumes `caddy_data` e `caddy_config`.

Para migrar uma máquina do modo standalone para o Caddy do host: tire `standalone` de `COMPOSE_PROFILES`, rode `docker compose rm -sf caddy`, defina um `CADDY_DOMAIN` próprio e siga as seções [1.1](#11-caddy-do-host-padrão) e [4](#4-subir-a-aplicação-e-instalar-o-site).

## Limitações

- Banco SQLite em um único servidor: sem réplica nem escala horizontal.
- Backup manual ou por `cron`; sem rotina automática no projeto.
- Perfis globais (`LEITOR`, `OPERADOR`, `ADMIN`), sem restrição por fazenda e sem histórico completo das alterações de usuários.
- O Evolution API é uma integração não oficial do WhatsApp, só para testes, e envia apenas aos números de teste.
- Sem monitoramento nem alertas além dos healthchecks do Compose.
