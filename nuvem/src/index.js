// Central da rede de telas — Cloudflare Worker (plano grátis): D1 (dados) + KV (fotos e vídeos)
import PAINEL from '../public/painel.html';
import TV from '../public/tv.html';
import MENUNATV from '../public/menunatv.apk';
import { SCHEMA, SCHEMA_V } from './schema.js';

const FUSO = -3; // horário de Brasília
const ONLINE_MS = 3 * 60 * 1000;
const MAX_MIDIA = 25 * 1024 * 1024; // limite do KV grátis por arquivo

export default {
  async fetch(req, env) {
    try { return await rota(req, env); }
    catch (e) { return json({ erro: String(e && e.message || e) }, 500); }
  }
};

/* ---------- utilidades ---------- */
function json(o, st = 200, h = {}) {
  return new Response(JSON.stringify(o), { status: st, headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store', ...h } });
}
function html(s, st = 200, h = {}) {
  return new Response(s, { status: st, headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store', ...h } });
}
function id(n = 10) {
  const a = 'abcdefghijkmnpqrstuvwxyz23456789', b = crypto.getRandomValues(new Uint8Array(n));
  return [...b].map(x => a[x % a.length]).join('');
}
function hoje(ms = Date.now()) { return new Date(ms + FUSO * 3600e3).toISOString().slice(0, 10); }
function mesAtual() { return hoje().slice(0, 7); }
function esc(s) { return String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c])); }
function parse(s, d) { try { return s ? JSON.parse(s) : d; } catch { return d; } }

async function cfg(env, k, d = null) { const r = await env.DB.prepare('SELECT v FROM config WHERE k=?').bind(k).first(); return r ? r.v : d; }
async function setCfg(env, k, v) { await env.DB.prepare('INSERT INTO config(k,v) VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v').bind(k, String(v)).run(); }
async function mudou(env) { await setCfg(env, 'versao', Date.now()); }

let pronto = false;
async function preparar(env) {
  if (pronto) return;
  let v = null;
  try { v = await cfg(env, 'schema'); } catch { }
  if (v !== SCHEMA_V) {
    const sts = SCHEMA.split('\n').filter(l => !l.trim().startsWith('--')).join('\n').split(';').map(s => s.trim()).filter(Boolean);
    await env.DB.batch(sts.map(s => env.DB.prepare(s)));
    await setCfg(env, 'schema', SCHEMA_V);
  }
  pronto = true;
}

async function hash(senha, sal) {
  const k = await crypto.subtle.importKey('raw', new TextEncoder().encode(senha), 'PBKDF2', false, ['deriveBits']);
  const b = await crypto.subtle.deriveBits({ name: 'PBKDF2', hash: 'SHA-256', salt: new TextEncoder().encode(sal), iterations: 10000 }, k, 256);
  return [...new Uint8Array(b)].map(x => x.toString(16).padStart(2, '0')).join('');
}
function cookie(req, nome) {
  const m = (req.headers.get('cookie') || '').match(new RegExp('(?:^|;\\s*)' + nome + '=([^;]+)'));
  return m ? m[1] : null;
}
async function logado(req, env) {
  const t = cookie(req, 'rt');
  if (!t) return false;
  const r = await env.DB.prepare('SELECT criado FROM sessoes WHERE token=?').bind(t).first();
  return !!r && Date.now() - r.criado < 90 * 864e5;
}

/* ---------- rotas ---------- */
async function rota(req, env) {
  const url = new URL(req.url), p = url.pathname, m = req.method;
  await preparar(env);

  if (p === '/' ) return Response.redirect(url.origin + '/painel', 302);
  if (p === '/painel') return html(PAINEL);
  if (p === '/tv') return html(TV);
  // app Menu na TV para instalar em TV Box / TV Android / projetor (link curto para digitar na TV)
  if (p === '/m' || p === '/menunatv.apk') return new Response(MENUNATV, { headers: { 'content-type': 'application/vnd.android.package-archive', 'content-disposition': 'attachment; filename="MenuNaTV.apk"', 'cache-control': 'no-store' } });
  if (p === '/icone.svg') return new Response(ICONE, { headers: { 'content-type': 'image/svg+xml', 'cache-control': 'max-age=86400' } });
  if (p === '/manifest.json') return json({ name: await cfg(env, 'nome_rede', 'Rede de Telas'), short_name: 'Telas', start_url: '/painel', display: 'standalone', background_color: '#0e1220', theme_color: '#0e1220', icons: [{ src: '/icone.svg', sizes: 'any', type: 'image/svg+xml' }] });
  if (p.startsWith('/r/')) return relatorioPublico(env, p.slice(3), url.searchParams.get('mes'));

  /* ---- telas (TV Box ou navegador da TV) ---- */
  if (p === '/api/parear' && m === 'POST') {
    const b = await req.json(), c = String(b.codigo || '').replace(/\D/g, '').slice(0, 6);
    if (c.length !== 6) return json({ erro: 'código' }, 400);
    await env.DB.prepare('INSERT INTO pareamentos(codigo,aparelho,criado) VALUES(?,?,?) ON CONFLICT(codigo) DO UPDATE SET aparelho=excluded.aparelho, criado=excluded.criado')
      .bind(c, String(b.aparelho || '').slice(0, 80), Date.now()).run();
    return json({ ok: true });
  }
  if (p === '/api/parear' && m === 'GET') {
    const c = url.searchParams.get('codigo') || '';
    const r = await env.DB.prepare('SELECT t.token FROM pareamentos p JOIN telas t ON t.id=p.tela_id WHERE p.codigo=?').bind(c).first();
    if (r) { await env.DB.prepare('DELETE FROM pareamentos WHERE codigo=?').bind(c).run(); return json({ token: r.token }); }
    return json({ esperando: true });
  }
  const k = url.searchParams.get('k');
  if (p === '/api/version' || p === '/api/state' || p === '/api/exibicoes' || p.startsWith('/media/')) {
    const tela = k ? await env.DB.prepare('SELECT * FROM telas WHERE token=?').bind(k).first() : null;
    if (!tela) return json({ erro: 'tela não encontrada' }, 404);
    if (p.startsWith('/media/')) return midia(req, env, decodeURIComponent(p.slice(7)));
    await visto(env, tela, req, url);
    if (p === '/api/version') return json({ v: await cfg(env, 'versao', '0'), app: 'nuvem-1' });
    if (p === '/api/state') return json(await estadoDaTela(env, tela));
    if (p === '/api/exibicoes' && m === 'POST') return json(await registrarExibicoes(env, tela, await req.json()));
  }

  /* ---- login do painel ---- */
  if (p === '/api/login' && m === 'POST') return login(req, env);
  if (p === '/api/sair' && m === 'POST') {
    const t = cookie(req, 'rt'); if (t) await env.DB.prepare('DELETE FROM sessoes WHERE token=?').bind(t).run();
    return json({ ok: true }, 200, { 'set-cookie': 'rt=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Lax' });
  }
  if (p.startsWith('/api/')) {
    if (!(await logado(req, env))) return json({ erro: 'login', primeiro: !(await cfg(env, 'senha')) }, 401);
    return admin(req, env, url, p, m);
  }
  return new Response('Não encontrado', { status: 404 });
}

async function visto(env, tela, req, url) {
  const agora = Date.now();
  if (agora - (tela.visto || 0) < 50e3) return;
  const ap = url.searchParams.get('ap'), va = url.searchParams.get('va');
  await env.DB.prepare('UPDATE telas SET visto=?, aparelho=COALESCE(?,aparelho), versao_app=COALESCE(?,versao_app) WHERE id=?')
    .bind(agora, ap, va, tela.id).run();
}

/* a programação que esta tela deve passar agora (o horário e os dias a própria tela confere) */
async function estadoDaTela(env, tela) {
  const d = hoje();
  const { results } = await env.DB.prepare(
    `SELECT p.* FROM pecas p LEFT JOIN clientes c ON c.id=p.cliente_id
     WHERE p.ativo=1 AND (p.cliente_id IS NULL OR p.cliente_id='' OR c.ativo=1)
       AND (p.inicio IS NULL OR p.inicio='' OR p.inicio<=?) AND (p.fim IS NULL OR p.fim='' OR p.fim>=?)
     ORDER BY p.ordem, p.criado`).bind(d, d).all();
  const items = [];
  for (const r of results) {
    const ts = parse(r.telas, 'todas');
    if (ts !== 'todas' && !(Array.isArray(ts) && ts.includes(tela.id))) continue;
    items.push({ ...parse(r.item, {}), id: r.id });
  }
  const c = parse(tela.config, {});
  return { telas: { [tela.id]: { name: tela.nome, items, settings: { dur: 10, trans: 'fade', transMs: 700, orient: 0, clock: false, ...c } } } };
}

async function registrarExibicoes(env, tela, b) {
  // b = { "AAAA-MM-DD": { pecaId: [qtd, segundos] } }
  const sts = [];
  for (const [dia, pecas] of Object.entries(b || {})) {
    if (!/^\d{4}-\d{2}-\d{2}$/.test(dia)) continue;
    for (const [pid, v] of Object.entries(pecas || {})) {
      const q = Math.max(0, Math.min(100000, +(Array.isArray(v) ? v[0] : v) || 0)), s = Math.max(0, Math.min(8640000, +(Array.isArray(v) ? v[1] : 0) || 0));
      if (!q) continue;
      sts.push(env.DB.prepare('INSERT INTO exibicoes(dia,tela_id,peca_id,qtd,segundos) VALUES(?,?,?,?,?) ON CONFLICT(dia,tela_id,peca_id) DO UPDATE SET qtd=qtd+excluded.qtd, segundos=segundos+excluded.segundos')
        .bind(dia, tela.id, String(pid).slice(0, 40), q, s));
    }
  }
  if (sts.length) await env.DB.batch(sts.slice(0, 500));
  return { ok: true, gravados: sts.length };
}

async function midia(req, env, mid) {
  const r = await env.MIDIA.getWithMetadata(mid, 'arrayBuffer');
  if (!r.value) return new Response('não encontrado', { status: 404 });
  const buf = r.value, tipo = (r.metadata && r.metadata.tipo) || 'application/octet-stream', n = buf.byteLength;
  const h = { 'content-type': tipo, 'accept-ranges': 'bytes', 'cache-control': 'public, max-age=31536000, immutable' };
  const rg = /bytes=(\d*)-(\d*)/.exec(req.headers.get('range') || '');
  if (rg) {
    let a = rg[1] === '' ? n - (+rg[2]) : +rg[1], z = rg[1] === '' || rg[2] === '' ? n - 1 : Math.min(+rg[2], n - 1);
    if (a < 0) a = 0;
    if (a > z) return new Response(null, { status: 416, headers: { 'content-range': `bytes */${n}` } });
    return new Response(buf.slice(a, z + 1), { status: 206, headers: { ...h, 'content-range': `bytes ${a}-${z}/${n}`, 'content-length': String(z - a + 1) } });
  }
  return new Response(buf, { headers: { ...h, 'content-length': String(n) } });
}

async function login(req, env) {
  const ip = req.headers.get('cf-connecting-ip') || 'x', agora = Date.now();
  const f = await env.DB.prepare('SELECT COUNT(*) n FROM falhas WHERE ip=? AND quando>?').bind(ip, agora - 10 * 60e3).first();
  if (f.n >= 8) return json({ erro: 'Muitas tentativas. Espere 10 minutos.' }, 429);
  const b = await req.json(), senha = String(b.senha || '');
  let salvo = await cfg(env, 'senha');
  if (!salvo) {
    // primeiro acesso: quem abrir primeiro cria a senha
    if (senha.length < 6) return json({ erro: 'A senha precisa ter pelo menos 6 caracteres.' }, 400);
    const sal = id(16); salvo = sal + ':' + await hash(senha, sal);
    await setCfg(env, 'senha', salvo);
    if (b.nome) await setCfg(env, 'nome_rede', String(b.nome).slice(0, 60));
  } else {
    const [sal, h] = salvo.split(':');
    if (await hash(senha, sal) !== h) {
      await env.DB.prepare('INSERT INTO falhas(ip,quando) VALUES(?,?)').bind(ip, agora).run();
      await env.DB.prepare('DELETE FROM falhas WHERE quando<?').bind(agora - 864e5).run();
      return json({ erro: 'Senha errada.' }, 403);
    }
  }
  const t = id(32);
  await env.DB.prepare('INSERT INTO sessoes(token,criado) VALUES(?,?)').bind(t, agora).run();
  return json({ ok: true }, 200, { 'set-cookie': `rt=${t}; Path=/; Max-Age=${90 * 86400}; Secure; HttpOnly; SameSite=Lax` });
}

/* ---------- painel ---------- */
async function admin(req, env, url, p, m) {
  const DB = env.DB;
  if (p === '/api/tudo') {
    const [telas, pend, clientes, pecas, midias, pags, nome] = await Promise.all([
      DB.prepare('SELECT * FROM telas ORDER BY criado').all(),
      DB.prepare('SELECT * FROM pareamentos WHERE tela_id IS NULL AND criado>? ORDER BY criado DESC').bind(Date.now() - 864e5).all(),
      DB.prepare('SELECT * FROM clientes ORDER BY nome').all(),
      DB.prepare('SELECT * FROM pecas ORDER BY ordem, criado').all(),
      DB.prepare('SELECT * FROM midias').all(),
      DB.prepare('SELECT * FROM pagamentos WHERE mes>=?').bind(mesAnterior(mesAnterior(mesAtual()))).all(),
      cfg(env, 'nome_rede', 'Rede de Telas')
    ]);
    const agora = Date.now();
    return json({
      agora, hoje: hoje(), mes: mesAtual(), nome,
      telas: telas.results.map(t => ({ ...t, config: parse(t.config, {}), online: agora - (t.visto || 0) < ONLINE_MS })),
      pendentes: pend.results, clientes: clientes.results,
      pecas: pecas.results.map(x => ({ ...x, item: parse(x.item, {}), telas: parse(x.telas, 'todas') })),
      midias: midias.results, pagamentos: pags.results
    });
  }
  if (p === '/api/midia' && m === 'POST') {
    const n = +(req.headers.get('content-length') || 0);
    if (n > MAX_MIDIA) return json({ erro: 'Arquivo maior que 25 MB. Diminua o vídeo e tente de novo.' }, 413);
    const buf = await req.arrayBuffer();
    if (buf.byteLength > MAX_MIDIA) return json({ erro: 'Arquivo maior que 25 MB.' }, 413);
    const mid = 'm' + id(12), tipo = req.headers.get('content-type') || 'application/octet-stream';
    await env.MIDIA.put(mid, buf, { metadata: { tipo } });
    await DB.prepare('INSERT INTO midias(id,nome,tipo,tamanho,criado) VALUES(?,?,?,?,?)')
      .bind(mid, decodeURIComponent(req.headers.get('x-nome') || ''), tipo, buf.byteLength, Date.now()).run();
    return json({ id: mid });
  }
  if (p.startsWith('/api/midia/') && m === 'GET') return midia(req, env, p.slice(11));
  if (p === '/api/salvar' && m === 'POST') {
    const { tipo, obj } = await req.json(); const o = obj || {}; const agora = Date.now();
    if (tipo === 'tela') {
      if (!o.id) {
        o.id = 't' + id(8); const token = id(24);
        await DB.prepare('INSERT INTO telas(id,token,nome,local,config,criado) VALUES(?,?,?,?,?,?)')
          .bind(o.id, token, o.nome || 'Tela', o.local || '', JSON.stringify(o.config || {}), agora).run();
        if (o.codigo) {
          const r = await DB.prepare('UPDATE pareamentos SET tela_id=? WHERE codigo=? AND tela_id IS NULL').bind(o.id, String(o.codigo).replace(/\D/g, '')).run();
          if (!r.meta.changes) { await DB.prepare('DELETE FROM telas WHERE id=?').bind(o.id).run(); return json({ erro: 'Código não encontrado. Confira o número que aparece na TV.' }, 404); }
        }
      } else await DB.prepare('UPDATE telas SET nome=?, local=?, config=? WHERE id=?').bind(o.nome || 'Tela', o.local || '', JSON.stringify(o.config || {}), o.id).run();
    } else if (tipo === 'cliente') {
      if (!o.id) { o.id = 'c' + id(8); await DB.prepare('INSERT INTO clientes(id,rel_token,criado) VALUES(?,?,?)').bind(o.id, id(20), agora).run(); }
      await DB.prepare('UPDATE clientes SET nome=?, contato=?, valor=?, dia_venc=?, ativo=?, obs=? WHERE id=?')
        .bind(o.nome || 'Cliente', o.contato || '', +o.valor || 0, Math.min(31, Math.max(1, +o.dia_venc || 10)), o.ativo === false || o.ativo === 0 ? 0 : 1, o.obs || '', o.id).run();
    } else if (tipo === 'peca') {
      if (!o.id) {
        o.id = 'p' + id(8);
        const mx = await DB.prepare('SELECT MAX(ordem) mx FROM pecas').first();
        await DB.prepare('INSERT INTO pecas(id,ordem,criado) VALUES(?,?,?)').bind(o.id, (mx.mx || 0) + 1, agora).run();
      }
      await DB.prepare('UPDATE pecas SET cliente_id=?, titulo=?, item=?, telas=?, inicio=?, fim=?, ativo=? WHERE id=?')
        .bind(o.cliente_id || null, o.titulo || '', JSON.stringify(o.item || {}), JSON.stringify(o.telas || 'todas'), o.inicio || '', o.fim || '', o.ativo === false || o.ativo === 0 ? 0 : 1, o.id).run();
    } else if (tipo === 'ordem') {
      await DB.batch((o.ids || []).map((x, i) => DB.prepare('UPDATE pecas SET ordem=? WHERE id=?').bind(i + 1, x)));
    } else if (tipo === 'nome') {
      await setCfg(env, 'nome_rede', String(o.nome || '').slice(0, 60) || 'Rede de Telas');
    } else return json({ erro: 'tipo' }, 400);
    await mudou(env);
    return json({ ok: true, id: o.id });
  }
  if (p === '/api/apagar' && m === 'POST') {
    const { tipo, id: x } = await req.json();
    if (tipo === 'tela') await DB.prepare('DELETE FROM telas WHERE id=?').bind(x).run();
    else if (tipo === 'cliente') {
      await DB.batch([DB.prepare('DELETE FROM clientes WHERE id=?').bind(x), DB.prepare('UPDATE pecas SET cliente_id=NULL, ativo=0 WHERE cliente_id=?').bind(x)]);
    } else if (tipo === 'peca') await DB.prepare('DELETE FROM pecas WHERE id=?').bind(x).run();
    else if (tipo === 'pareamento') await DB.prepare('DELETE FROM pareamentos WHERE codigo=?').bind(x).run();
    else return json({ erro: 'tipo' }, 400);
    await limparMidias(env);
    await mudou(env);
    return json({ ok: true });
  }
  if (p === '/api/pagamento' && m === 'POST') {
    const b = await req.json();
    if (b.pago) await DB.prepare('INSERT INTO pagamentos(cliente_id,mes,valor,pago_em) VALUES(?,?,?,?) ON CONFLICT(cliente_id,mes) DO UPDATE SET valor=excluded.valor, pago_em=excluded.pago_em')
      .bind(b.cliente_id, b.mes, +b.valor || 0, Date.now()).run();
    else await DB.prepare('DELETE FROM pagamentos WHERE cliente_id=? AND mes=?').bind(b.cliente_id, b.mes).run();
    return json({ ok: true });
  }
  if (p === '/api/relatorio') {
    const de = url.searchParams.get('de') || mesAtual() + '-01', ate = url.searchParams.get('ate') || hoje();
    const { results } = await DB.prepare(
      `SELECT e.tela_id, e.peca_id, SUM(e.qtd) qtd, SUM(e.segundos) seg FROM exibicoes e WHERE e.dia>=? AND e.dia<=? GROUP BY e.tela_id, e.peca_id`).bind(de, ate).all();
    return json({ de, ate, linhas: results });
  }
  return json({ erro: 'não encontrado' }, 404);
}

function mesAnterior(m) { let [a, b] = m.split('-').map(Number); b--; if (!b) { b = 12; a--; } return a + '-' + String(b).padStart(2, '0'); }

async function limparMidias(env) {
  const { results: ms } = await env.DB.prepare('SELECT id FROM midias').all();
  const { results: ps } = await env.DB.prepare('SELECT item FROM pecas').all();
  const usados = new Set(ps.map(x => parse(x.item, {}).asset).filter(Boolean));
  for (const x of ms) if (!usados.has(x.id)) {
    await env.MIDIA.delete(x.id);
    await env.DB.prepare('DELETE FROM midias WHERE id=?').bind(x.id).run();
  }
}

/* ---------- relatório que o cliente abre pelo link ---------- */
async function relatorioPublico(env, token, mes) {
  const c = await env.DB.prepare('SELECT * FROM clientes WHERE rel_token=?').bind(token).first();
  if (!c) return html('<p style="font-family:sans-serif;padding:2em">Relatório não encontrado.</p>', 404);
  mes = /^\d{4}-\d{2}$/.test(mes || '') ? mes : mesAtual();
  const rede = await cfg(env, 'nome_rede', 'Rede de Telas');
  const { results } = await env.DB.prepare(
    `SELECT t.nome tnome, t.local tlocal, p.titulo, SUM(e.qtd) qtd, SUM(e.segundos) seg
     FROM exibicoes e JOIN pecas p ON p.id=e.peca_id LEFT JOIN telas t ON t.id=e.tela_id
     WHERE p.cliente_id=? AND substr(e.dia,1,7)=? GROUP BY e.tela_id, e.peca_id ORDER BY qtd DESC`).bind(c.id, mes).all();
  const dias = await env.DB.prepare(
    `SELECT e.dia, SUM(e.qtd) qtd FROM exibicoes e JOIN pecas p ON p.id=e.peca_id WHERE p.cliente_id=? AND substr(e.dia,1,7)=? GROUP BY e.dia ORDER BY e.dia`).bind(c.id, mes).all();
  const total = results.reduce((a, r) => a + r.qtd, 0), seg = results.reduce((a, r) => a + (r.seg || 0), 0);
  const telas = new Set(results.map(r => r.tnome)).size;
  const max = Math.max(1, ...dias.results.map(d => d.qtd));
  const nomeMes = new Date(mes + '-15T12:00:00Z').toLocaleDateString('pt-BR', { month: 'long', year: 'numeric', timeZone: 'UTC' });
  const ant = mesAnterior(mes), prox = proxMes(mes);
  const fmt = n => Number(n).toLocaleString('pt-BR');
  const tempo = seg >= 3600 ? (seg / 3600).toFixed(1).replace('.', ',') + ' h' : Math.round(seg / 60) + ' min';
  return html(`<!DOCTYPE html><html lang="pt-BR"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Relatório — ${esc(c.nome)}</title><style>
body{margin:0;font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;background:#f3f4f8;color:#1b1e2b}
.w{max-width:640px;margin:0 auto;padding:20px}
h1{font-size:22px;margin:4px 0}.sub{color:#666b80;font-size:14px}
.nav{display:flex;justify-content:space-between;margin:14px 0}.nav a{color:#3346d3;text-decoration:none;font-size:14px}
.big{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;margin:16px 0}
.big div{background:#fff;border-radius:14px;padding:14px;text-align:center;box-shadow:0 1px 3px #0001}
.big b{display:block;font-size:24px}.big span{font-size:12px;color:#666b80}
.card{background:#fff;border-radius:14px;padding:14px;margin:12px 0;box-shadow:0 1px 3px #0001}
table{width:100%;border-collapse:collapse;font-size:14px}td{padding:8px 4px;border-top:1px solid #eee}td:last-child{text-align:right;font-weight:600}
.bars{display:flex;align-items:flex-end;gap:2px;height:90px}.bars i{flex:1;background:#3346d3;border-radius:3px 3px 0 0;min-height:2px}
.foot{font-size:12px;color:#888;text-align:center;margin-top:20px}
</style></head><body><div class="w">
<div class="sub">${esc(rede)}</div><h1>${esc(c.nome)}</h1><div class="sub">Relatório de exibições · ${esc(nomeMes)}</div>
<div class="nav"><a href="?mes=${ant}">← mês anterior</a>${mes < mesAtual() ? `<a href="?mes=${prox}">próximo mês →</a>` : ''}</div>
<div class="big"><div><b>${fmt(total)}</b><span>vezes na tela</span></div><div><b>${telas}</b><span>telas</span></div><div><b>${tempo}</b><span>no ar</span></div></div>
${dias.results.length ? `<div class="card"><div class="sub" style="margin-bottom:8px">Exibições por dia</div><div class="bars">${dias.results.map(d => `<i title="${d.dia}: ${d.qtd}" style="height:${Math.round(d.qtd / max * 100)}%"></i>`).join('')}</div></div>` : ''}
<div class="card"><div class="sub">Onde passou</div><table>${results.map(r => `<tr><td>${esc(r.tnome || 'Tela removida')}${r.tlocal ? ` <span class="sub">· ${esc(r.tlocal)}</span>` : ''}<br><span class="sub">${esc(r.titulo || '')}</span></td><td>${fmt(r.qtd)}×</td></tr>`).join('') || '<tr><td>Ainda sem exibições neste mês.</td><td></td></tr>'}</table></div>
<div class="foot">Atualizado em ${agoraBR()}</div>
</div></body></html>`);
}
function agoraBR() { const d = new Date(Date.now() + FUSO * 3600e3).toISOString(); return d.slice(8, 10) + '/' + d.slice(5, 7) + '/' + d.slice(0, 4) + ' às ' + d.slice(11, 16); }
function proxMes(m) { let [a, b] = m.split('-').map(Number); b++; if (b > 12) { b = 1; a++; } return a + '-' + String(b).padStart(2, '0'); }

const ICONE = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512"><rect width="512" height="512" rx="110" fill="#0e1220"/><rect x="86" y="130" width="340" height="220" rx="26" fill="none" stroke="#4f6bff" stroke-width="30"/><path d="M196 400h120" stroke="#4f6bff" stroke-width="30" stroke-linecap="round"/><circle cx="256" cy="240" r="46" fill="#ffb627"/></svg>`;
