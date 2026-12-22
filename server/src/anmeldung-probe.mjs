// Prüft die Anmeldung per Code am echten Server, ohne eine Mail zu verschicken und ohne Felix' Konto anzufassen.
// Auf der Fly-Maschine (dort liegen die Schlüssel): fly ssh console -a skytac-api -C "node src/anmeldung-probe.mjs"
// Legt ein Testkonto an, holt dessen Code über die Admin-Schnittstelle, löst ihn über den Skytac-Server ein, löscht das Testkonto.
// Gibt nur Status und Fehlertexte aus, nie Codes, Token oder Schlüssel.
const { SUPABASE_URL, SUPABASE_SERVICE_KEY, PROBE_SERVER = 'https://skytac-api.fly.dev' } = process.env;
if (!SUPABASE_URL || !SUPABASE_SERVICE_KEY) { console.error('SUPABASE_URL und SUPABASE_SERVICE_KEY fehlen'); process.exit(2); }
const mail = `skytac-probe-${Date.now()}@example.com`;
const h = { apikey: SUPABASE_SERVICE_KEY, authorization: `Bearer ${SUPABASE_SERVICE_KEY}`, 'content-type': 'application/json' };
const base = SUPABASE_URL.replace(/\/$/, '') + '/auth/v1';
const ruf = async (was, url, init) => {
  const r = await fetch(url, init); const j = await r.json().catch(() => ({}));
  console.log(`${r.ok ? 'OK  ' : 'FEHL'} ${was}: ${r.status}${r.ok ? '' : ' ' + (j.error_code || '') + ' ' + (j.msg || j.error?.message || '')}`);
  return { ok: r.ok, j };
};
let gut = true, id;
try {
  // Zwei Fälle wie im Leben: neues Konto (Code aus „Confirm signup“) und bekanntes Konto (Code aus „Magic Link“).
  for (const [fall, body] of [['neues Konto', { type: 'signup', email: mail, password: crypto.randomUUID() }], ['bekanntes Konto', { type: 'magiclink', email: mail }]]) {
    const l = await ruf(`Code erzeugen, ${fall}`, `${base}/admin/generate_link`, { method: 'POST', headers: h, body: JSON.stringify(body) });
    id ||= l.j.id || l.j.user?.id;
    const code = l.j.email_otp || l.j.properties?.email_otp || '';
    console.log(`     Codelänge ${code.length}`);
    const v = await ruf(`Code einlösen, ${fall}`, `${PROBE_SERVER}/v1/auth/verify`, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ email: mail, code }) });
    gut &&= l.ok && v.ok && !!v.j.access_token;
  }
} finally { if (id) await ruf('Testkonto löschen', `${base}/admin/users/${id}`, { method: 'DELETE', headers: h }); }
console.log(gut ? 'ERGEBNIS: Codes lassen sich einlösen.' : 'ERGEBNIS: Einlösen scheitert.');
process.exit(gut ? 0 : 1);
