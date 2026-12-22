import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { makeApp } from '../src/server.mjs';

const cfg = { SUPABASE_URL: 'https://sb.test', SUPABASE_ANON_KEY: 'anon', SUPABASE_SERVICE_KEY: 'service', ANTHROPIC_API_KEY: 'sk-test' };

/** Attrappe für Supabase und Anthropic; merkt sich jeden Aufruf. */
function world({ credits = 5, claude = { status: 200, body: { content: [{ type: 'text', text: 'ok' }] } } } = {}) {
  const calls = []; const state = { credits };
  const json = (status, obj) => new Response(JSON.stringify(obj), { status, headers: { 'content-type': 'application/json' } });
  const f = async (url, init = {}) => {
    const u = String(url); calls.push({ u, init });
    if (u.endsWith('/auth/v1/user')) return init.headers.authorization === 'Bearer good' ? json(200, { id: 'user-1' }) : json(401, {});
    if (u.endsWith('/auth/v1/otp')) return json(200, {});
    if (u.endsWith('/auth/v1/verify')) return JSON.parse(init.body).token === '123456' ? json(200, { access_token: 'good', refresh_token: 'r1', expires_in: 3600, user: { email: 'a@b.co' } }) : json(403, {});
    if (u.endsWith('/auth/v1/signup')) return json(200, { id: 'user-1' });
    if (u.includes('grant_type=password')) return JSON.parse(init.body).password === 'richtig123' ? json(200, { access_token: 'good', refresh_token: 'r1', expires_in: 3600 }) : json(400, {});
    if (u.includes('grant_type=pkce')) return JSON.parse(init.body).auth_code === 'c1' ? json(200, { access_token: 'good', refresh_token: 'r1', expires_in: 3600 }) : json(400, {});
    if (u.includes('/auth/v1/token')) return JSON.parse(init.body).refresh_token === 'r1' ? json(200, { access_token: 'good', refresh_token: 'r2', expires_in: 3600, user: { email: 'a@b.co' } }) : json(400, {});
    if (u.endsWith('/rpc/skytac_spend')) {
      const a = JSON.parse(init.body);
      if (state.credits < a.p_cost) return json(400, { message: 'insufficient_credits' });
      state.credits -= a.p_cost; return json(200, state.credits);
    }
    if (u.endsWith('/rpc/skytac_refund')) { state.credits += JSON.parse(init.body).p_cost; return json(200, state.credits); }
    if (u.endsWith('/rpc/skytac_account')) return json(200, { credits: state.credits, plan: 'free' });
    if (u.includes('/storage/v1/object/')) return json(state.storageFails ? 500 : 200, { Key: 'k' });
    if (u === 'https://api.anthropic.com/v1/messages') { if (claude.throw) throw new Error('netz'); return json(claude.status, claude.body); }
    throw new Error('unerwartet ' + u);
  };
  return { f, calls, state };
}

async function call(app, path, { method = 'GET', headers = {}, body } = {}) {
  const srv = http.createServer(app); await new Promise(r => srv.listen(0, r));
  try {
    const r = await fetch(`http://127.0.0.1:${srv.address().port}${path}`, { method, headers, body });
    return { status: r.status, headers: r.headers, json: await r.json() };
  } finally { srv.close(); }
}
const ask = (app, token = 'good', kind = 'ask', body = { messages: [{ role: 'user', content: [{ type: 'text', text: 'hi' }] }] }) =>
  call(app, '/v1/messages', { method: 'POST', headers: { authorization: `Bearer ${token}`, 'x-skytac-kind': kind, 'content-type': 'application/json' }, body: JSON.stringify(body) });

test('ohne Anmeldung nichts', async () => {
  const w = world();
  assert.equal((await call(makeApp(cfg, w.f), '/v1/messages', { method: 'POST', body: '{}' })).status, 401);
  assert.equal((await ask(makeApp(cfg, w.f), 'bad')).status, 401);
  assert.ok(!w.calls.some(c => c.u.includes('anthropic')));
});

test('Anfrage geht mit dem Server-Schlüssel durch und kostet Credits', async () => {
  const w = world({ credits: 5 });
  const r = await ask(makeApp(cfg, w.f));
  assert.equal(r.status, 200);
  assert.equal(r.headers.get('x-skytac-credits'), '4');
  assert.equal(w.state.credits, 4);
  const up = w.calls.find(c => c.u.includes('anthropic'));
  assert.equal(up.init.headers['x-api-key'], 'sk-test');
  assert.equal(JSON.parse(up.init.body).model, 'claude-opus-5-5');
});

test('zu wenig Guthaben: 402, Claude wird nicht gefragt', async () => {
  const w = world({ credits: 5 });
  const r = await ask(makeApp(cfg, w.f), 'good', 'plan');
  assert.equal(r.status, 402);
  assert.ok(!w.calls.some(c => c.u.includes('anthropic')));
  assert.equal(w.state.credits, 5);
});

test('Fehler bei Claude: zurückgebucht, Schlüssel nie in der Antwort', async () => {
  for (const claude of [{ status: 500, body: { error: { message: 'kaputt' } } }, { throw: true }]) {
    const w = world({ credits: 5, claude });
    const r = await ask(makeApp(cfg, w.f));
    assert.ok(r.status >= 500);
    assert.equal(w.state.credits, 5);
    assert.ok(!JSON.stringify(r.json).includes('sk-test'));
  }
});

test('Konto und Gesundheit', async () => {
  const w = world({ credits: 40 });
  assert.deepEqual((await call(makeApp(cfg, w.f), '/v1/me', { headers: { authorization: 'Bearer good' } })).json, { credits: 40, plan: 'free' });
  assert.equal((await call(makeApp(cfg, w.f), '/health')).status, 200);
  assert.equal((await call(makeApp(cfg, w.f), '/nix')).status, 404);
});

const post = (app, path, obj) => call(app, path, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(obj) });

test('Anmeldung: Code anfordern, einlösen, erneuern', async () => {
  const w = world(); const app = makeApp(cfg, w.f);
  assert.equal((await post(app, '/v1/auth/start', { email: 'kein-mail' })).status, 400);
  assert.equal((await post(app, '/v1/auth/start', { email: ' A@b.co ' })).status, 200);
  assert.equal(JSON.parse(w.calls.at(-1).init.body).email, 'a@b.co');
  assert.equal(w.calls.at(-1).init.headers.apikey, 'anon');
  assert.equal((await post(app, '/v1/auth/verify', { email: 'a@b.co', code: '000000' })).status, 401);
  const ok = await post(app, '/v1/auth/verify', { email: 'a@b.co', code: '123 456' });
  assert.equal(ok.status, 200); assert.equal(ok.json.refresh_token, 'r1');
  assert.equal((await post(app, '/v1/auth/refresh', { refresh_token: 'r1' })).json.refresh_token, 'r2');
});

test('Anmeldung: der echte Grund steht im Protokoll, ohne Adresse und Code; Grenzen werden richtig benannt', async () => {
  let antwort; const log = [];
  const f = async () => new Response(JSON.stringify(antwort[1]), { status: antwort[0], headers: { 'content-type': 'application/json' } });
  const app = makeApp(cfg, f, m => log.push(m));
  antwort = [403, { code: 403, error_code: 'otp_expired', msg: 'Token has expired or is invalid for a@b.co' }];
  const v = await post(app, '/v1/auth/verify', { email: 'a@b.co', code: '987654' });
  assert.equal(v.status, 401); assert.match(v.json.error.message, /newest e-mail/);
  assert.match(log[0], /auth verify: 403 otp_expired/); assert.ok(!log[0].includes('987654') && !log[0].includes('a@b.co'));
  antwort = [500, {}]; assert.equal((await post(app, '/v1/auth/verify', { email: 'a@b.co', code: '987654' })).status, 502);
  antwort = [429, { error_code: 'over_email_send_rate_limit', msg: 'For security purposes, you can only request this after 42 seconds.' }];
  assert.match((await post(app, '/v1/auth/start', { email: 'a@b.co' })).json.error.message, /Wait a minute/);
  antwort = [429, { error_code: 'over_email_send_rate_limit', msg: 'email rate limit exceeded' }];
  assert.match((await post(app, '/v1/auth/start', { email: 'a@b.co' })).json.error.message, /No more codes this hour/);
});

test('Anmeldung: zu viele Versuche werden gebremst', async () => {
  const w = world(); const app = makeApp({ ...cfg, AUTH_PER_MIN: 2 }, w.f);
  await post(app, '/v1/auth/refresh', { refresh_token: 'x' }); await post(app, '/v1/auth/refresh', { refresh_token: 'x' });
  assert.equal((await post(app, '/v1/auth/refresh', { refresh_token: 'r1' })).status, 429);
});

test('Anmeldung: Passwort und Google', async () => {
  const w = world(); const app = makeApp(cfg, w.f);
  assert.equal((await post(app, '/v1/auth/signup', { email: 'a@b.co', password: 'kurz' })).status, 400);
  assert.deepEqual((await post(app, '/v1/auth/signup', { email: 'a@b.co', password: 'richtig123' })).json, { sent: true });
  assert.equal((await post(app, '/v1/auth/password', { email: 'a@b.co', password: 'falsch1234' })).status, 401);
  assert.equal((await post(app, '/v1/auth/password', { email: 'a@b.co', password: 'richtig123' })).json.access_token, 'good');
  const v = 'v'.repeat(43);
  assert.equal((await post(app, '/v1/auth/exchange', { code: 'c0', verifier: v })).status, 401);
  assert.equal((await post(app, '/v1/auth/exchange', { code: 'c1', verifier: v })).status, 200);
  const srv = http.createServer(app); await new Promise(r => srv.listen(0, r));
  try {
    const r = await fetch(`http://127.0.0.1:${srv.address().port}/v1/auth/oauth/google?challenge=${'A'.repeat(43)}`, { redirect: 'manual' });
    assert.equal(r.status, 302);
    assert.match(r.headers.get('location'), /^https:\/\/sb\.test\/auth\/v1\/authorize\?provider=google&redirect_to=skytac%3A%2F%2Fauth&code_challenge=A{43}&code_challenge_method=s256$/);
    assert.equal((await fetch(`http://127.0.0.1:${srv.address().port}/v1/auth/oauth/google?challenge=x`, { redirect: 'manual' })).status, 400);
  } finally { srv.close(); }
});

test('Flugdatei: angemeldet wird sie unter dem Nutzer abgelegt', async () => {
  const w = world();
  const r = await call(makeApp(cfg, w.f), '/v1/files/fluege/2026-12-03_12-00_muehle-film-v3/DJI_0001.JPG', { method: 'PUT', headers: { authorization: 'Bearer good' }, body: Buffer.from('bild') });
  assert.equal(r.status, 200); assert.equal(r.json.bytes, 4);
  const c = w.calls.find(x => x.u.includes('/storage/'));
  assert.equal(c.u, 'https://sb.test/storage/v1/object/skytac-fluege/user-1/fluege/2026-12-03_12-00_muehle-film-v3/DJI_0001.JPG');
  assert.equal(c.init.headers['content-type'], 'image/jpeg'); assert.equal(c.init.headers['x-upsert'], 'true');
});
test('Flugdatei: ohne Anmeldung, mit fremdem Pfad oder falscher Endung abgelehnt, nichts gespeichert', async () => {
  for (const [path, headers, status] of [
    ['/v1/files/fluege/a/b.jpg', {}, 401],
    ['/v1/files/fluege/..%2F..%2Fx/b.jpg', { authorization: 'Bearer good' }, 400],
    ['/v1/files/anders/a/b.jpg', { authorization: 'Bearer good' }, 400],
    ['/v1/files/fluege/a/b.apk', { authorization: 'Bearer good' }, 400],
    ['/v1/files/fluege/b.jpg%00', { authorization: 'Bearer good' }, 400],
  ]) {
    const w = world();
    const r = await call(makeApp(cfg, w.f), path, { method: 'PUT', headers, body: Buffer.from('x') });
    assert.equal(r.status, status, path); assert.ok(!w.calls.some(x => x.u.includes('/storage/')), path);
  }
});
test('Flugdatei: zu groß wird abgelehnt, Speicherfehler wird gemeldet', async () => {
  const w = world();
  const big = await call(makeApp({ ...cfg, FILE_MAX_BYTES: 10 }, w.f), '/v1/files/fluege/a/b.txt', { method: 'PUT', headers: { authorization: 'Bearer good' }, body: Buffer.alloc(11) });
  assert.equal(big.status, 413);
  w.state.storageFails = true;
  const r = await call(makeApp(cfg, w.f), '/v1/files/fluege/a/b.txt', { method: 'PUT', headers: { authorization: 'Bearer good' }, body: Buffer.from('x') });
  assert.equal(r.status, 502);
});
