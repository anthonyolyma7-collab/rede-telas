#!/usr/bin/env bash
# Cria (só na primeira vez) o banco D1 e o espaço KV na sua conta Cloudflare e publica a central.
set -euo pipefail
cd "$(dirname "$0")"
W="npx wrangler"

DB_ID=$($W d1 list --json 2>/dev/null | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>{try{const a=JSON.parse(s);const x=a.find(d=>d.name==="central-telas");console.log(x?x.uuid:"")}catch{console.log("")}})')
if [ -z "$DB_ID" ]; then
  $W d1 create central-telas | tee /tmp/d1.txt
  DB_ID=$(grep -oE '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}' /tmp/d1.txt | head -1)
fi
KV_ID=$($W kv namespace list 2>/dev/null | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>{try{const a=JSON.parse(s);const x=a.find(d=>/central-telas-midia$/.test(d.title)||d.title==="central-telas-midia");console.log(x?x.id:"")}catch{console.log("")}})')
if [ -z "$KV_ID" ]; then
  $W kv namespace create central-telas-midia | tee /tmp/kv.txt
  KV_ID=$(grep -oE '[0-9a-f]{32}' /tmp/kv.txt | head -1)
fi
echo "D1=$DB_ID KV=$KV_ID"
sed -i "s/^database_id = .*/database_id = \"$DB_ID\"/; s/^id = .*/id = \"$KV_ID\"/" wrangler.toml
$W deploy | tee /tmp/deploy.txt
URL=$(grep -oE 'https://[a-zA-Z0-9.-]+\.workers\.dev' /tmp/deploy.txt | head -1)
echo "URL=$URL"
[ -n "${GITHUB_OUTPUT:-}" ] && echo "url=$URL" >> "$GITHUB_OUTPUT"
true
