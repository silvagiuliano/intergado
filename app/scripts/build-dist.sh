#!/usr/bin/env bash
set -Eeuo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

usage() {
  cat <<'EOF'
Uso: ./scripts/build-dist.sh [--out DIR] [--with-base-images] [--allow-dirty]

Gera o pacote de produção em ./dist: imagens Docker já construídas (purchases-api,
analytics-api, web), o compose.yaml apontando para elas, os scripts de deploy, os
arquivos do Caddy, o .env.example e a documentação. O servidor não precisa do
código-fonte, de Maven nem de Node: copie o diretório e rode ./scripts/deploy-compose.sh.

  --out DIR            Diretório de saída (padrão: ./dist). É recriado a cada execução.
  --with-base-images   Inclui também as imagens de terceiros (Caddy, Evolution, Postgres,
                       Redis), para servidores sem acesso ao Docker Hub.
  --allow-dirty        Gera mesmo com alterações não commitadas (a versão leva "-dirty").
EOF
}

out_dir=dist
with_base=false
allow_dirty=false
while (( $# )); do
  case "$1" in
    --out) [[ $# -ge 2 ]] || { usage >&2; exit 2; }; out_dir="$2"; shift ;;
    --with-base-images) with_base=true ;;
    --allow-dirty) allow_dirty=true ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
  esac
  shift
done

log() { printf '[dist] %s\n' "$*"; }
fail() { printf '[dist] ERRO: %s\n' "$*" >&2; exit 1; }

for command_name in docker git gzip sha256sum; do
  command -v "$command_name" >/dev/null 2>&1 || fail "$command_name não encontrado no PATH"
done
docker info >/dev/null 2>&1 || fail "daemon Docker indisponível ou sem permissão"

# Versão: data do commit + hash curto. Alterações locais não entram em silêncio.
commit="$(git rev-parse --short HEAD)"
version="$(git log -1 --format=%cd --date=format:%Y%m%d)-${commit}"
if [[ -n "$(git status --porcelain -- .)" ]]; then
  "$allow_dirty" || fail "há alterações não commitadas em app/; faça o commit ou use --allow-dirty"
  version="${version}-dirty"
fi

# Só apaga um diretório que é um pacote anterior (tem VERSION) ou está vazio.
if [[ -e "$out_dir" ]]; then
  [[ -d "$out_dir" ]] || fail "$out_dir existe e não é diretório"
  if [[ -n "$(ls -A "$out_dir")" && ! -f "$out_dir/VERSION" ]]; then
    fail "$out_dir não parece um pacote gerado por este script; escolha outro --out"
  fi
  rm -rf "$out_dir"
fi

services=(purchases-api analytics-api web)
declare -A context=([purchases-api]=services/purchases-api [analytics-api]=services/analytics-api [web]=web)
images=()
for service in "${services[@]}"; do
  image="intergado/${service}:${version}"
  log "Construindo $image"
  docker build --pull -q -t "$image" "${context[$service]}" >/dev/null
  images+=("$image")
done

log "Montando $out_dir"
mkdir -p "$out_dir"/{scripts,caddy/host,docs,images}
cp .env.example compose.evolution.yaml "$out_dir/"
cp scripts/deploy-compose.sh scripts/install-host-caddy.sh "$out_dir/scripts/"
cp caddy/Caddyfile caddy/Caddyfile.local caddy/README.md "$out_dir/caddy/"
cp caddy/host/intergado.caddy.template "$out_dir/caddy/host/"
cp docs/DEPLOY.md docs/EVOLUTION_API.md "$out_dir/docs/"

# compose.yaml com image: no lugar de build:, sem resolver variáveis (o .env fica no servidor).
{
  printf '# Gerado por scripts/build-dist.sh (versão %s). Não edite: gere um pacote novo.\n' "$version"
  sed -E "s#^([[:space:]]+)build: \./(services/)?([a-z-]+)[[:space:]]*\$#\1image: intergado/\3:${version}#" compose.yaml
} > "$out_dir/compose.yaml"
! grep -qE '^[[:space:]]+build:' "$out_dir/compose.yaml" \
  || fail "compose.yaml ainda tem build: depois da troca; ajuste o sed de build-dist.sh"
for image in "${images[@]}"; do
  grep -q "image: ${image}\$" "$out_dir/compose.yaml" || fail "compose.yaml gerado não referencia $image"
done
docker compose -f "$out_dir/compose.yaml" --env-file .env.example config --quiet \
  || fail "compose.yaml gerado é inválido"

log "Exportando as imagens da aplicação"
docker save "${images[@]}" | gzip > "$out_dir/images/intergado-${version}.tar.gz"

if "$with_base"; then
  mapfile -t base < <( { docker compose -f "$out_dir/compose.yaml" --profile standalone --env-file .env.example config --images
                         EVOLUTION_API_KEY=x docker compose -f "$out_dir/compose.evolution.yaml" --env-file .env.example config --images
                       } | grep -v '^intergado/' | sort -u)
  for image in "${base[@]}"; do log "Baixando $image"; docker pull -q "$image" >/dev/null; done
  log "Exportando as imagens de terceiros: ${base[*]}"
  docker save "${base[@]}" | gzip > "$out_dir/images/base.tar.gz"
fi

printf '%s\n' "$version" > "$out_dir/VERSION"
cat > "$out_dir/LEIA-ME.md" <<EOF
# Intergado ${version}

Pacote de produção gerado por \`scripts/build-dist.sh\` no commit \`${commit}\`.
As imagens já vêm construídas em \`images/\`; o servidor só precisa de Docker com Compose.

## Primeira instalação

\`\`\`bash
rsync -a --info=progress2 dist/ usuario@servidor:intergado/   # na máquina de build
cd intergado                                                   # no servidor
cp .env.example .env && chmod 600 .env                         # e ajuste (docs/DEPLOY.md, seção 3)
./scripts/deploy-compose.sh
./scripts/install-host-caddy.sh
\`\`\`

## Atualização

Faça antes o backup do banco (docs/DEPLOY.md). Copie o pacote novo sem apagar o \`.env\` e os backups:

\`\`\`bash
rsync -a --delete --exclude .env --exclude backups --info=progress2 dist/ usuario@servidor:intergado/
ssh usuario@servidor 'cd intergado && ./scripts/deploy-compose.sh'
\`\`\`

O deploy confere as imagens com o \`SHA256SUMS\`, carrega com \`docker load\` e sobe na ordem certa.
Para voltar de versão, copie o pacote anterior da mesma forma e rode o deploy de novo.
Detalhes em [docs/DEPLOY.md](docs/DEPLOY.md), seção "Deploy por pacote".
EOF

( cd "$out_dir" && find . -type f ! -name SHA256SUMS -printf '%P\n' | sort | xargs -d '\n' sha256sum > SHA256SUMS )

log "Pacote pronto: $out_dir (versão $version)"
ls -sh "$out_dir"/images/ | sed -n '2,$s/^/[dist]   /p'
du -sh "$out_dir" | sed 's/^/[dist]   total /'
log "Próximo passo: rsync -a --delete --exclude .env --exclude backups $out_dir/ usuario@servidor:intergado/"
