// Skytac API: hält den Claude-Schlüssel, kennt den Nutzer, zählt Credits. Mehr nicht.
// Die App schickt dieselbe Anfrage wie bisher an /v1/messages, nur mit ihrem Anmelde-Token statt eines Claude-Schlüssels.
// Fliegen, Wächter und Sticks bleiben auf dem Handy; dieser Server sieht nie einen Flugbefehl.
import http from 'node:http';
import { prepare, makeLimiter, Refusal, KINDS } from './policy.mjs';

const env = process.env;
const need = k => { if (!env[k]) throw new Error(`Umgebungsvariable fehlt: ${k}`); return env[k]; };

export function makeApp(cfg, fetchImpl = fetch, log = m => console.error(m)) {
  const allow = makeLimiter(Number(cfg.RATE_PER_MIN || 20));
  const tokens = new Map(); // Token → { user, until }

  const sb = (path, init = {}) => fetchImpl(`${cfg.SUPABASE_URL}${path}`, {
    ...init,
    headers: { apikey: cfg.SUPABASE_SERVICE_KEY, authorization: `Bearer ${cfg.SUPABASE_SERVICE_KEY}`, 'content-type': 'application/json', ...(init.headers || {}) },
  });
  const rpc = async (fn, args) => {
    const r = await sb(`/rest/v1/rpc/${fn}`, { method: 'POST', body: JSON.stringify(args) });
    const text = await r.text();
    let json = null; try { json = text ? JSON.parse(text) : null; } catch { /* kein JSON */ }
    return { ok: r.ok, status: r.status, json };
  };

  async function userOf(req) {
    const m = /^Bearer (.+)$/.exec(req.headers.authorization || '');
    if (!m) throw new Refusal(401, 'auth', 'Sign in first.');
    const token = m[1];
    const hit = tokens.get(token);
    if (hit && hit.until > Date.now()) return hit.user;
    const r = await fetchImpl(`${cfg.SUPABASE_URL}/auth/v1/user`, { headers: { apikey: cfg.SUPABASE_ANON_KEY, authorization: `Bearer ${token}` } });
    if (!r.ok) throw new Refusal(401, 'auth', 'Sign-in expired. Sign in again.');
    const user = (await r.json())?.id;
    if (!user) throw new Refusal(401, 'auth', 'Sign-in expired. Sign in again.');
    if (tokens.size > 5000) tokens.clear();
    tokens.set(token, { user, until: Date.now() + 5 * 60_000 });
    return user;
  }

  async function readBody(req, max) {
    const chunks = []; let n = 0;
    for await (const c of req) { n += c.length; if (n > max) throw new Refusal(413, 'too_large', 'Request too large.'); chunks.push(c); }
    return Buffer.concat(chunks);
  }

  const send = (res, status, obj, headers = {}) => {
    const body = JSON.stringify(obj);
    res.writeHead(status, { 'content-type': 'application/json', 'content-length': Buffer.byteLength(body), ...headers });
    res.end(body);
  };

  async function messages(req, res) {
    const user = await userOf(req);
    if (!allow(user)) throw new Refusal(429, 'rate', 'Too many requests. Try again in a moment.');
    const kindName = String(req.headers['x-skytac-kind'] || '');
    const maxBytes = Object.hasOwn(KINDS, kindName) ? KINDS[kindName].maxBodyBytes : 200_000;
    const raw = await readBody(req, maxBytes);
    let parsed; try { parsed = JSON.parse(raw.toString('utf8')); } catch { throw new Refusal(400, 'json', 'Body is not JSON.'); }
    const { cost, body } = prepare(kindName, parsed, raw.length, cfg);

    // Erst abbuchen, dann fragen: so kann niemand mit vielen gleichzeitigen Anfragen über sein Guthaben kommen.
    const spent = await rpc('skytac_spend', { p_user: user, p_cost: cost, p_kind: kindName, p_daily_cap: Number(cfg.DAILY_CREDIT_CAP || 20000) });
    if (!spent.ok) {
      const msg = spent.json?.message || '';
      if (msg.includes('insufficient_credits')) throw new Refusal(402, 'credits', 'Not enough credits for this request.');
      if (msg.includes('daily_cap')) throw new Refusal(503, 'cap', 'Skytac is at its limit for today. Try again tomorrow.');
      throw new Refusal(502, 'ledger', 'Credits could not be checked. Nothing was charged.');
    }
    const refund = () => rpc('skytac_refund', { p_user: user, p_cost: cost, p_kind: kindName }).catch(() => {});

    let up;
    try {
      up = await fetchImpl('https://api.anthropic.com/v1/messages', {
        method: 'POST',
        headers: { 'content-type': 'application/json', 'x-api-key': cfg.ANTHROPIC_API_KEY, 'anthropic-version': cfg.ANTHROPIC_VERSION || '2026-10-21',
          ...(body.fallbacks ? { 'anthropic-beta': 'server-side-fallback-2026-07-01' } : {}) },
        body: JSON.stringify(body),
        signal: AbortSignal.timeout(120_000),
      });
    } catch {
      await refund();
      throw new Refusal(504, 'upstream', 'No answer from Claude. Nothing was charged.');
    }
    const text = await up.text();
    if (!up.ok) {
      await refund();
      // Fehlertexte von Anthropic nennen keine Schlüssel; trotzdem nur Status und Meldung durchreichen.
      let message = 'Claude error.'; try { message = JSON.parse(text)?.error?.message || message; } catch { /* egal */ }
      return send(res, up.status === 429 ? 429 : 502, { error: { type: 'upstream', message, upstream_status: up.status } });
    }
    const left = typeof spent.json === 'number' ? spent.json : spent.json?.credits;
    res.writeHead(200, { 'content-type': 'application/json', 'x-skytac-credits': String(left ?? ''), 'x-skytac-cost': String(cost) });
    res.end(text);
  }

  // Anmeldung per E-Mail-Code. Die App kennt nur diesen Server; der öffentliche Supabase-Schlüssel bleibt hier.
  const allowAuth = makeLimiter(Number(cfg.AUTH_PER_MIN || 6));
  const MAIL = /^[^\s@]{1,64}@[^\s@]{1,190}\.[^\s@]{2,}$/;
  async function auth(req, res, step) {
    const ip = String(req.headers['fly-client-ip'] || req.socket.remoteAddress || '');
    if (!allowAuth('ip:' + ip)) throw new Refusal(429, 'rate', 'Too many sign-in attempts. Try again in a minute.');
    let b; try { b = JSON.parse((await readBody(req, 4000)).toString('utf8')); } catch (e) { if (e instanceof Refusal) throw e; throw new Refusal(400, 'json', 'Body is not JSON.'); }
    const str = k => (typeof b?.[k] === 'string' ? b[k].trim() : '');
    const anon = (path, body) => fetchImpl(`${cfg.SUPABASE_URL}${path}`, { method: 'POST',
      headers: { apikey: cfg.SUPABASE_ANON_KEY, 'content-type': 'application/json' }, body: JSON.stringify(body), signal: AbortSignal.timeout(20_000) });
    const session = async r => {
      const j = await r.json().catch(() => null);
      if (!r.ok || !j?.access_token) return null;
      return { access_token: j.access_token, refresh_token: j.refresh_token, expires_in: j.expires_in, email: j.user?.email };
    };
    // Warum Supabase abgelehnt hat, ins Protokoll: nur Status, Fehlercode und Meldung, nie Adresse, Code oder Token (Felix 22.12.2026: „Wrong or expired code“ ohne Spur).
    const grund = async (r, was) => {
      const j = await r.clone().json().catch(() => null);
      const text = String(j?.msg || j?.error_description || j?.message || '').replace(/\S+@\S+/g, '<mail>').slice(0, 160);
      log(`auth ${was}: ${r.status} ${j?.error_code || j?.code || '-'} ${text}`);
      return text;
    };
    if (step === 'start') {
      const email = str('email').toLowerCase();
      if (!MAIL.test(email)) throw new Refusal(400, 'email', 'That is not an e-mail address.');
      const r = await anon('/auth/v1/otp', { email, create_user: true });
      const why = r.ok ? '' : await grund(r, 'start');
      // Zwei Grenzen, beide 429: 60 Sekunden je Adresse („… after 42 seconds“) und wenige Mails je Stunde für das ganze Projekt.
      if (r.status === 429) throw new Refusal(429, 'rate', /after \d+ seconds/i.test(why) ? 'A code was just sent. Wait a minute before asking again.'
        : 'No more codes this hour. Use the newest code you have (valid for one hour), or try again later.');
      if (!r.ok) throw new Refusal(502, 'auth', 'The code could not be sent. Try again.');
      return send(res, 200, { sent: true });
    }
    if (step === 'verify') {
      const email = str('email').toLowerCase(), code = str('code').replace(/\s/g, '');
      if (!MAIL.test(email) || !/^\d{6,8}$/.test(code)) throw new Refusal(400, 'code', 'Enter the code from the e-mail.');
      const r = await anon('/auth/v1/verify', { type: 'email', email, token: code });
      if (!r.ok) {
        await grund(r, 'verify');
        if (r.status === 429) throw new Refusal(429, 'rate', 'Too many attempts. Wait a minute.');
        if (r.status >= 500) throw new Refusal(502, 'auth', 'The sign-in service did not answer. Try the same code again.');
      }
      const s = await session(r);
      if (!s) throw new Refusal(401, 'code', 'Wrong or expired code. Only the code from the newest e-mail works.');
      return send(res, 200, s);
    }
    if (step === 'signup' || step === 'password') {
      const email = str('email').toLowerCase(), password = typeof b?.password === 'string' ? b.password : '';
      if (!MAIL.test(email)) throw new Refusal(400, 'email', 'That is not an e-mail address.');
      if (password.length < 8 || password.length > 200) throw new Refusal(400, 'password', 'The password needs at least 8 characters.');
      if (step === 'signup') {
        const r = await anon('/auth/v1/signup', { email, password });
        if (r.status === 429) throw new Refusal(429, 'rate', 'Too many attempts. Wait a minute.');
        if (!r.ok) throw new Refusal(400, 'signup', 'This account could not be created. If you already have one, sign in.');
        const j = await r.clone().json().catch(() => null);
        // Mit E-Mail-Bestätigung kommt keine Sitzung zurück: dann folgt der Code aus der Mail.
        return send(res, 200, j?.access_token ? await session(r) : { sent: true });
      }
      const s = await session(await anon('/auth/v1/token?grant_type=password', { email, password }));
      if (!s) throw new Refusal(401, 'password', 'E-mail or password is wrong, or the address is not confirmed yet.');
      return send(res, 200, s);
    }
    if (step === 'exchange') {
      const code = str('code'), verifier = str('verifier');
      if (!code || !/^[A-Za-z0-9._~-]{43,128}$/.test(verifier)) throw new Refusal(400, 'auth', 'Sign-in could not be completed.');
      const s = await session(await anon('/auth/v1/token?grant_type=pkce', { auth_code: code, code_verifier: verifier }));
      if (!s) throw new Refusal(401, 'auth', 'Sign-in could not be completed. Try again.');
      return send(res, 200, s);
    }
    const refresh_token = str('refresh_token');
    if (!refresh_token) throw new Refusal(400, 'auth', 'Sign in first.');
    const s = await session(await anon('/auth/v1/token?grant_type=refresh_token', { refresh_token }));
    if (!s) throw new Refusal(401, 'auth', 'Sign-in expired. Sign in again.');
    send(res, 200, s);
  }

  // Flugdateien (Protokolle, verkleinerte Fotos, Standbilder) vom Handy annehmen: ohne GitHub-Token, nur mit dem Skytac-Konto.
  // Ablage im privaten Supabase-Speicher unter <Nutzer>/<Pfad>; niemand außer dem Server liest dort.
  const allowFiles = makeLimiter(Number(cfg.FILES_PER_MIN || 240));
  const SEG = /^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/;
  const TYPES = { jpg: 'image/jpeg', jpeg: 'image/jpeg', txt: 'text/plain; charset=utf-8', json: 'application/json', zip: 'application/zip' };
  async function files(req, res, pfad) {
    const user = await userOf(req);
    if (!allowFiles(user)) throw new Refusal(429, 'rate', 'Too many uploads. Try again in a moment.');
    let segs; try { segs = pfad.split('/').map(decodeURIComponent); } catch { throw new Refusal(400, 'path', 'File path is not valid.'); }
    const ext = (/\.([A-Za-z0-9]+)$/.exec(segs.at(-1) || '')?.[1] || '').toLowerCase();
    if (segs.length < 2 || segs.length > 5 || segs[0] !== 'fluege' || !segs.every(x => SEG.test(x) && !x.includes('..')) || !Object.hasOwn(TYPES, ext))
      throw new Refusal(400, 'path', 'File path is not valid.');
    const body = await readBody(req, Number(cfg.FILE_MAX_BYTES || 6_000_000));
    if (!body.length) throw new Refusal(400, 'empty', 'File is empty.');
    const bucket = cfg.FILES_BUCKET || 'skytac-fluege';
    let r;
    try {
      r = await fetchImpl(`${cfg.SUPABASE_URL}/storage/v1/object/${bucket}/${user}/${segs.join('/')}`, { method: 'POST',
        headers: { apikey: cfg.SUPABASE_SERVICE_KEY, authorization: `Bearer ${cfg.SUPABASE_SERVICE_KEY}`, 'content-type': TYPES[ext], 'x-upsert': 'true' },
        body, signal: AbortSignal.timeout(60_000) });
    } catch { throw new Refusal(504, 'storage', 'File could not be stored. Try again.'); }
    if (!r.ok) throw new Refusal(502, 'storage', 'File could not be stored. Try again.');
    send(res, 200, { stored: true, bytes: body.length });
  }

  async function me(req, res) {
    const user = await userOf(req);
    const r = await rpc('skytac_account', { p_user: user, p_start: Number(cfg.START_CREDITS || 40) });
    if (!r.ok) throw new Refusal(502, 'ledger', 'Account could not be read.');
    send(res, 200, r.json);
  }

  return async (req, res) => {
    try {
      const url = new URL(req.url, 'http://x');
      if (req.method === 'GET' && url.pathname === '/health') return send(res, 200, { ok: true });
      if (req.method === 'GET' && url.pathname === '/v1/me') return await me(req, res);
      // Anmeldung mit Google: Umleitung zu Supabase, zurück in die App über skytac://auth (PKCE, der Code allein nützt niemandem).
      if (req.method === 'GET' && url.pathname === '/v1/auth/oauth/google') {
        const ch = url.searchParams.get('challenge') || '';
        if (!/^[A-Za-z0-9_-]{43}$/.test(ch)) return send(res, 400, { error: { type: 'auth', message: 'Sign-in could not be started.' } });
        const to = `${cfg.SUPABASE_URL}/auth/v1/authorize?provider=google&redirect_to=${encodeURIComponent('skytac://auth')}&code_challenge=${ch}&code_challenge_method=s256`;
        res.writeHead(302, { location: to, 'cache-control': 'no-store' }); return res.end();
      }
      const a = /^\/v1\/auth\/(start|verify|refresh|signup|password|exchange)$/.exec(url.pathname);
      if (req.method === 'POST' && a) return await auth(req, res, a[1]);
      if (req.method === 'PUT' && url.pathname.startsWith('/v1/files/')) return await files(req, res, url.pathname.slice('/v1/files/'.length));
      if (req.method === 'POST' && url.pathname === '/v1/messages') return await messages(req, res);
      send(res, 404, { error: { type: 'not_found', message: 'Not found.' } });
    } catch (e) {
      if (e instanceof Refusal) return send(res, e.status, { error: { type: e.code, message: e.message } });
      console.error('Fehler', e?.message);
      send(res, 500, { error: { type: 'server', message: 'Server error. Nothing was charged.' } });
    }
  };
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const cfg = { ...env, SUPABASE_URL: need('SUPABASE_URL').replace(/\/$/, ''), SUPABASE_ANON_KEY: need('SUPABASE_ANON_KEY'), SUPABASE_SERVICE_KEY: need('SUPABASE_SERVICE_KEY'), ANTHROPIC_API_KEY: need('ANTHROPIC_API_KEY') };
  const port = Number(env.PORT || 8080);
  http.createServer(makeApp(cfg)).listen(port, '0.0.0.0', () => console.log(`skytac-api hört auf ${port}`));
}
