import crypto from 'node:crypto';
import express from 'express';
import helmet from 'helmet';
import pg from 'pg';
import { rateLimit } from 'express-rate-limit';
import { fileURLToPath } from 'node:url';
import { existsSync } from 'node:fs';

const localEnv = fileURLToPath(new URL('./.env', import.meta.url));
if (existsSync(localEnv)) process.loadEnvFile(localEnv);

const { Pool } = pg;
const port = Number(process.env.PORT || 8080);
const databaseUrl = process.env.DATABASE_URL;
const sessionPepper = process.env.SESSION_PEPPER;
const pairingSecret = process.env.PAIRING_HMAC_SECRET;
const creatorPassword = process.env.CREATOR_ADMIN_PASSWORD || '';
const creatorId = '00000000-0000-4000-8000-000000000001';
const creatorEmail = 'creator-admin@studyguard.invalid';
if (creatorPassword && (creatorPassword.length < 12 || creatorPassword.length > 200)) {
  throw new Error('CREATOR_ADMIN_PASSWORD must contain 12–200 characters.');
}
if (!databaseUrl || !sessionPepper || sessionPepper.length < 32 || !pairingSecret || pairingSecret.length < 32) {
  throw new Error('Set DATABASE_URL, SESSION_PEPPER (32+ chars), and PAIRING_HMAC_SECRET (32+ chars).');
}

const pool = new Pool({ connectionString: databaseUrl, ssl: process.env.PGSSL === 'disable' ? false : { rejectUnauthorized: process.env.PGSSL_STRICT !== 'false' } });
const app = express();
app.disable('x-powered-by');
app.set('trust proxy', 1);
app.use(helmet({ contentSecurityPolicy: { directives: { defaultSrc: ["'self'"], scriptSrc: ["'self'"], styleSrc: ["'self'"], connectSrc: ["'self'"], imgSrc: ["'self'", 'data:'], objectSrc: ["'none'"], baseUri: ["'self'"], frameAncestors: ["'none'"] } } }));
app.use(express.json({ limit: '64kb', strict: true }));
app.use((req, res, next) => {
  if (req.path.startsWith('/api/')) res.set('Cache-Control', 'no-store');
  if (process.env.NODE_ENV === 'production' && (req.get('x-forwarded-proto') || '').split(',')[0].trim() !== 'https') return res.status(400).json({ error: 'HTTPS is required.' });
  next();
});
app.use('/parent', express.static(fileURLToPath(new URL('./public', import.meta.url)), { index: 'index.html', maxAge: '1h' }));
app.get('/', (_req, res) => res.redirect('/parent/'));
app.get('/healthz', (_req, res) => res.json({ ok: true }));

const schema = `
CREATE TABLE IF NOT EXISTS parent_users (
  id UUID PRIMARY KEY, email TEXT NOT NULL UNIQUE, password_salt TEXT NOT NULL, password_hash TEXT NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS students (
  id UUID PRIMARY KEY, device_label TEXT NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now(), last_seen TIMESTAMPTZ, focus_active BOOLEAN NOT NULL DEFAULT false, focus_started_at TIMESTAMPTZ, focus_ends_at TIMESTAMPTZ, unlinked_at TIMESTAMPTZ
);
CREATE TABLE IF NOT EXISTS parent_student_links (
  parent_id UUID NOT NULL REFERENCES parent_users(id), student_id UUID NOT NULL REFERENCES students(id), linked_at TIMESTAMPTZ NOT NULL DEFAULT now(), revoked_at TIMESTAMPTZ, PRIMARY KEY(parent_id, student_id)
);
CREATE TABLE IF NOT EXISTS pairing_codes (
  id UUID PRIMARY KEY, parent_id UUID NOT NULL REFERENCES parent_users(id), code_hash TEXT NOT NULL UNIQUE, expires_at TIMESTAMPTZ NOT NULL, used_at TIMESTAMPTZ
);
CREATE TABLE IF NOT EXISTS auth_sessions (
  token_hash TEXT PRIMARY KEY, actor_type TEXT NOT NULL CHECK(actor_type IN ('parent','student')), actor_id UUID NOT NULL, expires_at TIMESTAMPTZ NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS focus_commands (
  id UUID PRIMARY KEY, parent_id UUID NOT NULL REFERENCES parent_users(id), student_id UUID NOT NULL REFERENCES students(id), command TEXT NOT NULL CHECK(command = 'start_focus'), minutes INTEGER NOT NULL CHECK(minutes BETWEEN 5 AND 180), task_label TEXT NOT NULL DEFAULT 'Parent-requested study session', status TEXT NOT NULL DEFAULT 'queued' CHECK(status IN ('queued','accepted','rejected','expired')), created_at TIMESTAMPTZ NOT NULL DEFAULT now(), expires_at TIMESTAMPTZ NOT NULL, acknowledged_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS focus_commands_pending_idx ON focus_commands(student_id, status, created_at);
CREATE INDEX IF NOT EXISTS pairing_codes_expiry_idx ON pairing_codes(expires_at);
ALTER TABLE students ADD COLUMN IF NOT EXISTS current_app TEXT;
ALTER TABLE students ADD COLUMN IF NOT EXISTS current_app_updated_at TIMESTAMPTZ;
ALTER TABLE focus_commands ADD COLUMN IF NOT EXISTS strict_mode BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE focus_commands ADD COLUMN IF NOT EXISTS ended_at TIMESTAMPTZ;
ALTER TABLE focus_commands ADD COLUMN IF NOT EXISTS end_reason TEXT;
CREATE TABLE IF NOT EXISTS video_calls (
  id UUID PRIMARY KEY, parent_id UUID NOT NULL REFERENCES parent_users(id), student_id UUID NOT NULL REFERENCES students(id),
  parent_token_hash TEXT NOT NULL, student_token_hash TEXT, status TEXT NOT NULL DEFAULT 'requested' CHECK(status IN ('requested','joined','declined','ended')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(), expires_at TIMESTAMPTZ NOT NULL, ended_at TIMESTAMPTZ
);
CREATE TABLE IF NOT EXISTS video_signals (
  id BIGSERIAL PRIMARY KEY, call_id UUID NOT NULL REFERENCES video_calls(id) ON DELETE CASCADE,
  recipient TEXT NOT NULL CHECK(recipient IN ('parent','student')), payload JSONB NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS video_signals_call_idx ON video_signals(call_id, recipient, id);
`;
await pool.query(schema);
const pruneCalls = () => pool.query("DELETE FROM video_calls WHERE expires_at < now() - interval '1 hour'").catch(error => console.error('Call cleanup failed:', error.message));
await pruneCalls();
setInterval(pruneCalls, 60 * 60_000).unref();

const apiLimit = rateLimit({ windowMs: 60_000, limit: 120, standardHeaders: 'draft-7', legacyHeaders: false });
const authLimit = rateLimit({ windowMs: 15 * 60_000, limit: 12, standardHeaders: 'draft-7', legacyHeaders: false, message: { error: 'Too many attempts. Wait a few minutes and try again.' } });
const pollLimit = rateLimit({ windowMs: 60_000, limit: 20, standardHeaders: 'draft-7', legacyHeaders: false });
app.use('/api', apiLimit);
app.use('/api/parent/register', authLimit);
app.use('/api/parent/login', authLimit);
app.use('/api/creator/login', authLimit);
app.use('/api/student/pair', authLimit);
app.use('/api/student/commands', pollLimit);

const uuid = () => crypto.randomUUID();
const tokenHash = (token) => crypto.createHmac('sha256', sessionPepper).update(token).digest('hex');
const pairingHash = (code) => crypto.createHmac('sha256', pairingSecret).update(code).digest('hex');
const issueSession = async (actorType, actorId, res, cookie = false) => {
  const token = crypto.randomBytes(32).toString('base64url');
  const expiresAt = new Date(Date.now() + 30 * 24 * 60 * 60_000);
  await pool.query('INSERT INTO auth_sessions(token_hash, actor_type, actor_id, expires_at) VALUES($1,$2,$3,$4)', [tokenHash(token), actorType, actorId, expiresAt]);
  if (cookie) res.cookie('sg_parent_session', token, { httpOnly: true, secure: process.env.NODE_ENV === 'production', sameSite: 'strict', path: '/', maxAge: 30 * 24 * 60 * 60_000 });
  return token;
};
const parseCookies = (header = '') => Object.fromEntries(header.split(';').map(part => part.trim().split(/=(.*)/s).slice(0, 2)).filter(pair => pair.length === 2));
const auth = (type) => async (req, res, next) => {
  try {
    const bearer = /^Bearer ([A-Za-z0-9_-]{40,})$/.exec(req.get('authorization') || '')?.[1];
    const cookie = type === 'parent' ? parseCookies(req.get('cookie'))['sg_parent_session'] : null;
    const token = bearer || cookie;
    if (!token) return res.status(401).json({ error: 'Sign in or pair this phone first.' });
    if (cookie && !bearer && req.method !== 'GET') {
      const proto = (req.get('x-forwarded-proto') || req.protocol).split(',')[0].trim();
      const expectedOrigin = `${proto}://${req.get('host')}`;
      if (req.get('origin') !== expectedOrigin) return res.status(403).json({ error: 'Request origin check failed.' });
    }
    const result = await pool.query('SELECT actor_id FROM auth_sessions WHERE token_hash=$1 AND actor_type=$2 AND expires_at>now()', [tokenHash(token), type]);
    if (!result.rowCount) return res.status(401).json({ error: 'Session expired. Sign in or pair again.' });
    req.actorId = result.rows[0].actor_id;
    req.actorType = type;
    req.sessionTokenHash = tokenHash(token);
    next();
  } catch (error) { next(error); }
};
const passwordHash = async (password, salt) => new Promise((resolve, reject) => crypto.scrypt(password, salt, 64, { N: 1 << 15, r: 8, p: 1, maxmem: 64 * 1024 * 1024 }, (error, key) => error ? reject(error) : resolve(key.toString('hex'))));
const validEmail = (email) => typeof email === 'string' && email.length <= 254 && /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email);
const safeEqual = (a, b) => { const aa = Buffer.from(a, 'hex'); const bb = Buffer.from(b, 'hex'); return aa.length === bb.length && crypto.timingSafeEqual(aa, bb); };

// The creator uses the same pairing and consent boundaries as a parent account.
// Its ordinary parent password is random and unusable. The configured secret
// is never stored in the database or sent to the browser.
if (creatorPassword) {
  const salt = crypto.randomBytes(16).toString('hex');
  const hash = await passwordHash(crypto.randomBytes(48).toString('hex'), salt);
  await pool.query('INSERT INTO parent_users(id,email,password_salt,password_hash) VALUES($1,$2,$3,$4) ON CONFLICT(id) DO NOTHING', [creatorId, creatorEmail, salt, hash]);
}
// Restarting or rotating the configured password revokes creator sessions.
await pool.query("DELETE FROM auth_sessions WHERE actor_type='parent' AND actor_id=$1", [creatorId]);
app.post('/api/creator/login', async (req, res, next) => {
  try {
    const password = typeof req.body?.password === 'string' ? req.body.password : '';
    if (!creatorPassword || password.length > 200) return res.status(401).json({ error: 'Creator login is unavailable or incorrect.' });
    const digest = value => crypto.createHash('sha256').update(value).digest();
    if (!crypto.timingSafeEqual(digest(password), digest(creatorPassword))) return res.status(401).json({ error: 'Creator login is unavailable or incorrect.' });
    await issueSession('parent', creatorId, res, true);
    res.json({ creator: true });
  } catch (error) { next(error); }
});

app.post('/api/parent/register', async (req, res, next) => {
  try {
    const email = String(req.body?.email || '').trim().toLowerCase();
    const password = String(req.body?.password || '');
    if (email === creatorEmail) return res.status(400).json({ error: 'This account name is reserved.' });
    if (!validEmail(email) || password.length < 12 || password.length > 200) return res.status(400).json({ error: 'Enter a valid email and a password of 12–200 characters.' });
    const id = uuid(), salt = crypto.randomBytes(16).toString('hex'), hash = await passwordHash(password, salt);
    await pool.query('INSERT INTO parent_users(id,email,password_salt,password_hash) VALUES($1,$2,$3,$4)', [id, email, salt, hash]);
    await issueSession('parent', id, res, true);
    res.status(201).json({ email });
  } catch (error) { if (error.code === '23505') return res.status(409).json({ error: 'That email is already registered. Sign in instead.' }); next(error); }
});

app.post('/api/parent/login', async (req, res, next) => {
  try {
    const email = String(req.body?.email || '').trim().toLowerCase();
    const password = String(req.body?.password || '');
    if (email === creatorEmail) return res.status(401).json({ error: 'Email or password is incorrect.' });
    const result = await pool.query('SELECT id,password_salt,password_hash FROM parent_users WHERE email=$1', [email]);
    if (!result.rowCount) return res.status(401).json({ error: 'Email or password is incorrect.' });
    const row = result.rows[0], candidate = await passwordHash(password, row.password_salt);
    if (!safeEqual(candidate, row.password_hash)) return res.status(401).json({ error: 'Email or password is incorrect.' });
    await issueSession('parent', row.id, res, true);
    res.json({ email });
  } catch (error) { next(error); }
});

app.post('/api/parent/logout', auth('parent'), async (req, res, next) => {
  try {
    await pool.query('DELETE FROM auth_sessions WHERE token_hash=$1', [req.sessionTokenHash]);
    res.clearCookie('sg_parent_session', { httpOnly: true, secure: process.env.NODE_ENV === 'production', sameSite: 'strict', path: '/' }); res.status(204).end();
  } catch (error) { next(error); }
});
app.get('/api/parent/me', auth('parent'), async (req, res, next) => {
  try { const { rows } = await pool.query('SELECT email FROM parent_users WHERE id=$1', [req.actorId]); res.json({ email: rows[0]?.email || '', creator: req.actorId === creatorId }); }
  catch (error) { next(error); }
});

app.post('/api/parent/pair-codes', auth('parent'), async (req, res, next) => {
  const client = await pool.connect();
  try {
    await client.query('BEGIN');
    await client.query('UPDATE pairing_codes SET expires_at=now() WHERE parent_id=$1 AND used_at IS NULL AND expires_at>now()', [req.actorId]);
    let code = '', inserted = false;
    for (let attempt = 0; attempt < 5 && !inserted; attempt++) {
      code = String(crypto.randomInt(0, 1_000_000)).padStart(6, '0');
      try { await client.query('INSERT INTO pairing_codes(id,parent_id,code_hash,expires_at) VALUES($1,$2,$3,now()+interval \'10 minutes\')', [uuid(), req.actorId, pairingHash(code)]); inserted = true; }
      catch (error) { if (error.code !== '23505') throw error; }
    }
    if (!inserted) throw new Error('Could not create a pairing code. Try again.');
    await client.query('COMMIT');
    res.status(201).json({ code, expires_in_seconds: 600 });
  } catch (error) { await client.query('ROLLBACK'); next(error); }
  finally { client.release(); }
});

app.get('/api/parent/students', auth('parent'), async (req, res, next) => {
  try {
    const { rows } = await pool.query(`SELECT s.id,s.device_label,s.created_at,s.last_seen,s.focus_active,s.focus_started_at,s.focus_ends_at,s.current_app,s.current_app_updated_at,
      (SELECT c.ended_at FROM focus_commands c WHERE c.student_id=s.id AND c.parent_id=l.parent_id AND c.end_reason='student_stopped' ORDER BY c.ended_at DESC LIMIT 1) AS student_stopped_at
      FROM students s JOIN parent_student_links l ON l.student_id=s.id
      WHERE l.parent_id=$1 AND l.revoked_at IS NULL AND s.unlinked_at IS NULL ORDER BY l.linked_at`, [req.actorId]);
    res.json({ students: rows.map(row => ({ id: row.id, label: row.device_label, paired_at: row.created_at, last_seen: row.last_seen, student_stopped_at: row.student_stopped_at, current_app: row.current_app_updated_at && Date.now() - new Date(row.current_app_updated_at).getTime() < 60_000 ? row.current_app : null, focus_active: row.focus_active && row.focus_ends_at && new Date(row.focus_ends_at) > new Date(), focus_ends_at: row.focus_ends_at })) });
  } catch (error) { next(error); }
});

app.post('/api/parent/students/:studentId/commands', auth('parent'), async (req, res, next) => {
  try {
    const studentId = req.params.studentId;
    const minutes = Number(req.body?.minutes);
    const task = String(req.body?.task || 'Parent-requested study session').trim().slice(0, 100);
    if (!/^[0-9a-f-]{36}$/i.test(studentId) || !Number.isInteger(minutes) || minutes < 5 || minutes > 180 || !task) return res.status(400).json({ error: 'Choose a 5–180 minute focus session and a short task label.' });
    const linked = await pool.query('SELECT 1 FROM parent_student_links WHERE parent_id=$1 AND student_id=$2 AND revoked_at IS NULL', [req.actorId, studentId]);
    if (!linked.rowCount) return res.status(404).json({ error: 'This student is not linked to your account.' });
    const id = uuid();
    await pool.query('INSERT INTO focus_commands(id,parent_id,student_id,command,minutes,task_label,strict_mode,expires_at) VALUES($1,$2,$3,\'start_focus\',$4,$5,$6,now()+interval \'24 hours\')', [id, req.actorId, studentId, minutes, task, req.body?.strict_mode === true]);
    res.status(201).json({ command_id: id, status: 'queued', expires_in_hours: 24 });
  } catch (error) { next(error); }
});

app.post('/api/parent/students/:studentId/calls', auth('parent'), async (req, res, next) => {
  try {
    const studentId = req.params.studentId;
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(studentId)) return res.status(400).json({ error: 'Invalid student.' });
    const linked = await pool.query('SELECT 1 FROM parent_student_links WHERE parent_id=$1 AND student_id=$2 AND revoked_at IS NULL', [req.actorId, studentId]);
    if (!linked.rowCount) return res.status(404).json({ error: 'Student is not linked.' });
    const id = uuid(), token = crypto.randomBytes(32).toString('base64url');
    await pool.query("UPDATE video_calls SET status='ended',ended_at=now() WHERE student_id=$1 AND parent_id=$2 AND status IN ('requested','joined')", [studentId, req.actorId]);
    await pool.query("INSERT INTO video_calls(id,parent_id,student_id,parent_token_hash,expires_at) VALUES($1,$2,$3,$4,now()+interval '5 minutes')", [id, req.actorId, studentId, tokenHash(token)]);
    res.status(201).json({ id, token });
  } catch (error) { next(error); }
});

app.post('/api/student/calls/:id/:action', auth('student'), async (req, res, next) => {
  try {
    const { id, action } = req.params;
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id) || !['join','decline'].includes(action)) return res.status(400).json({ error: 'Invalid call.' });
    const token = crypto.randomBytes(32).toString('base64url');
    const result = action === 'join'
      ? await pool.query("UPDATE video_calls SET status='joined',student_token_hash=$3,expires_at=now()+interval '30 minutes' WHERE id=$1 AND student_id=$2 AND status='requested' AND expires_at>now()", [id, req.actorId, tokenHash(token)])
      : await pool.query("UPDATE video_calls SET status='declined',ended_at=now() WHERE id=$1 AND student_id=$2 AND status='requested' AND expires_at>now()", [id, req.actorId]);
    if (!result.rowCount) return res.status(404).json({ error: 'Call request expired or already answered.' });
    res.json(action === 'join' ? { token } : { declined: true });
  } catch (error) { next(error); }
});

const callAuth = async (req, res, next) => {
  try {
    const id = req.params.id, token = /^Bearer ([A-Za-z0-9_-]{40,})$/.exec(req.get('authorization') || '')?.[1];
    if (!token || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id)) return res.status(401).json({ error: 'Invalid call ticket.' });
    const hash = tokenHash(token);
    const { rows } = await pool.query(`SELECT c.parent_token_hash,c.student_token_hash,c.status,c.expires_at FROM video_calls c
      JOIN parent_student_links l ON l.parent_id=c.parent_id AND l.student_id=c.student_id AND l.revoked_at IS NULL WHERE c.id=$1`, [id]);
    const call = rows[0];
    if (!call || (hash !== call.parent_token_hash && hash !== call.student_token_hash)) return res.status(401).json({ error: 'Invalid call ticket.' });
    req.callRole = hash === call.parent_token_hash ? 'parent' : 'student';
    req.call = call;
    next();
  } catch (error) { next(error); }
};
app.get('/api/calls/:id/config', callAuth, (req, res) => {
  if (['ended','declined'].includes(req.call.status) || new Date(req.call.expires_at) <= new Date()) return res.status(409).json({ error: 'Call expired.' });
  const iceServers = [{ urls: process.env.STUN_URL || 'stun:stun.l.google.com:19302' }];
  if (process.env.TURN_URL && process.env.TURN_USERNAME && process.env.TURN_PASSWORD) {
    iceServers.push({ urls: process.env.TURN_URL, username: process.env.TURN_USERNAME, credential: process.env.TURN_PASSWORD });
  }
  res.json({ iceServers });
});
app.get('/api/calls/:id/signals', callAuth, async (req, res, next) => {
  try {
    if (['ended','declined'].includes(req.call.status) || new Date(req.call.expires_at) <= new Date()) return res.json({ status: req.call.status === 'declined' ? 'declined' : 'ended', signals: [] });
    const after = String(req.query.after || '0');
    if (!/^\d{1,18}$/.test(after)) return res.status(400).json({ error: 'Invalid cursor.' });
    const { rows } = await pool.query('SELECT id,payload FROM video_signals WHERE call_id=$1 AND recipient=$2 AND id>$3 ORDER BY id LIMIT 100', [req.params.id, req.callRole, after]);
    res.json({ status: req.call.status, signals: rows });
  } catch (error) { next(error); }
});
app.post('/api/calls/:id/signals', callAuth, async (req, res, next) => {
  try {
    if (!['requested','joined'].includes(req.call.status) || new Date(req.call.expires_at) <= new Date()) return res.status(409).json({ error: 'Call ended.' });
    const payload = req.body;
    if (!payload || !['offer','answer','ice'].includes(payload.type) || JSON.stringify(payload).length > 48_000) return res.status(400).json({ error: 'Invalid signal.' });
    await pool.query('INSERT INTO video_signals(call_id,recipient,payload) VALUES($1,$2,$3)', [req.params.id, req.callRole === 'parent' ? 'student' : 'parent', payload]);
    res.status(204).end();
  } catch (error) { next(error); }
});
app.post('/api/calls/:id/end', callAuth, async (req, res, next) => {
  try {
    await pool.query("UPDATE video_calls SET status='ended',ended_at=now() WHERE id=$1 AND status IN ('requested','joined')", [req.params.id]);
    await pool.query('DELETE FROM video_signals WHERE call_id=$1', [req.params.id]);
    res.status(204).end();
  } catch (error) { next(error); }
});

app.delete('/api/parent/students/:studentId', auth('parent'), async (req, res, next) => {
  const client = await pool.connect();
  try {
    await client.query('BEGIN');
    const result = await client.query('UPDATE parent_student_links SET revoked_at=now() WHERE parent_id=$1 AND student_id=$2 AND revoked_at IS NULL', [req.actorId, req.params.studentId]);
    if (!result.rowCount) { await client.query('ROLLBACK'); return res.status(404).json({ error: 'Student link not found.' }); }
    await client.query('UPDATE students SET unlinked_at=now(),focus_active=false,focus_ends_at=NULL,current_app=NULL WHERE id=$1', [req.params.studentId]);
    await client.query("UPDATE focus_commands SET status='expired' WHERE student_id=$1 AND status='queued'", [req.params.studentId]);
    await client.query("UPDATE auth_sessions SET expires_at=now() WHERE actor_type='student' AND actor_id=$1", [req.params.studentId]);
    await client.query('COMMIT');
    res.status(204).end();
  } catch (error) { await client.query('ROLLBACK'); next(error); }
  finally { client.release(); }
});

app.post('/api/student/pair', authLimit, async (req, res, next) => {
  const code = String(req.body?.code || '');
  const label = String(req.body?.device_label || 'Student phone').trim().slice(0, 60);
  if (!/^\d{6}$/.test(code) || req.body?.consent !== true) return res.status(400).json({ error: 'Enter the six-digit code and confirm parent access on this phone.' });
  const client = await pool.connect();
  try {
    await client.query('BEGIN');
    const found = await client.query('SELECT id,parent_id FROM pairing_codes WHERE code_hash=$1 AND used_at IS NULL AND expires_at>now() FOR UPDATE', [pairingHash(code)]);
    if (!found.rowCount) { await client.query('ROLLBACK'); return res.status(400).json({ error: 'Code is invalid, expired, or already used.' }); }
    const studentId = uuid(), pairing = found.rows[0];
    await client.query('UPDATE pairing_codes SET used_at=now() WHERE id=$1', [pairing.id]);
    await client.query('INSERT INTO students(id,device_label,last_seen) VALUES($1,$2,now())', [studentId, label || 'Student phone']);
    await client.query('INSERT INTO parent_student_links(parent_id,student_id) VALUES($1,$2)', [pairing.parent_id, studentId]);
    await client.query('COMMIT');
    const token = await issueSession('student', studentId, res, false);
    res.status(201).json({ token, student_id: studentId, parent_linked: true });
  } catch (error) { await client.query('ROLLBACK'); next(error); }
  finally { client.release(); }
});

app.get('/api/student/commands', auth('student'), async (req, res, next) => {
  try {
    await pool.query('UPDATE students SET last_seen=now() WHERE id=$1', [req.actorId]);
    const { rows } = await pool.query(`SELECT id,command,minutes,task_label,strict_mode,created_at,expires_at FROM focus_commands
      WHERE student_id=$1 AND status='queued' AND expires_at>now() ORDER BY created_at LIMIT 5`, [req.actorId]);
    const calls = await pool.query("SELECT id FROM video_calls WHERE student_id=$1 AND status='requested' AND expires_at>now() ORDER BY created_at DESC LIMIT 1", [req.actorId]);
    res.json({ call_id: calls.rows[0]?.id || null, commands: rows.map(row => ({ id: row.id, command: row.command, minutes: row.minutes, strict_mode: row.strict_mode, task: row.task_label, created_at: row.created_at, expires_at: row.expires_at })) });
  } catch (error) { next(error); }
});

app.post('/api/student/commands/:commandId/ack', auth('student'), async (req, res, next) => {
  try {
    const status = req.body?.status === 'accepted' ? 'accepted' : 'rejected';
    const { rowCount } = await pool.query(`UPDATE focus_commands SET status=$1,acknowledged_at=now()
      WHERE id=$2 AND student_id=$3 AND status='queued' AND expires_at>now()`, [status, req.params.commandId, req.actorId]);
    if (!rowCount) return res.status(404).json({ error: 'Command is no longer pending.' });
    res.status(204).end();
  } catch (error) { next(error); }
});

app.post('/api/student/commands/:commandId/end', auth('student'), async (req, res, next) => {
  try {
    const id = req.params.commandId;
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id)) return res.status(400).json({ error: 'Invalid command ID.' });
    const reported = Number(req.body?.ended_at);
    const endedAt = Number.isFinite(reported) && reported > 0 && reported <= Date.now() + 60_000 ? new Date(reported) : new Date();
    const result = await pool.query(`UPDATE focus_commands SET ended_at=COALESCE(ended_at,$3),end_reason='student_stopped'
      WHERE id=$1 AND student_id=$2 AND status IN ('queued','accepted')`, [id, req.actorId, endedAt]);
    if (!result.rowCount) return res.status(404).json({ error: 'Focus request not found.' });
    await pool.query('UPDATE students SET focus_active=false,focus_ends_at=NULL WHERE id=$1 AND focus_started_at <= $2', [req.actorId, endedAt]);
    res.status(204).end();
  } catch (error) { next(error); }
});

app.post('/api/student/status', auth('student'), async (req, res, next) => {
  try {
    const active = req.body?.focus_active === true;
    const endMillis = Number(req.body?.focus_ends_at);
    if (active && (!Number.isFinite(endMillis) || endMillis <= Date.now() || endMillis > Date.now() + 180 * 60_000)) return res.status(400).json({ error: 'Focus end time is invalid.' });
    const end = active ? new Date(endMillis) : null;
    const currentApp = typeof req.body?.current_app === 'string' ? req.body.current_app.replace(/[\u0000-\u001f\u007f]/g, '').trim().slice(0, 80) || null : null;
    await pool.query(`UPDATE students SET last_seen=now(),focus_active=$2,focus_started_at=CASE WHEN $2 THEN COALESCE(focus_started_at,now()) ELSE NULL END,focus_ends_at=$3,current_app=$4,current_app_updated_at=now() WHERE id=$1`, [req.actorId, active, end, currentApp]);
    res.status(204).end();
  } catch (error) { next(error); }
});

app.delete('/api/student/link', auth('student'), async (req, res, next) => {
  try {
    await pool.query('UPDATE students SET unlinked_at=now(),focus_active=false,focus_ends_at=NULL,current_app=NULL WHERE id=$1', [req.actorId]);
    await pool.query('UPDATE parent_student_links SET revoked_at=now() WHERE student_id=$1 AND revoked_at IS NULL', [req.actorId]);
    await pool.query('UPDATE auth_sessions SET expires_at=now() WHERE actor_type=\'student\' AND actor_id=$1', [req.actorId]);
    res.status(204).end();
  } catch (error) { next(error); }
});

app.use('/api', (_req, res) => res.status(404).json({ error: 'API route not found.' }));
app.use((error, _req, res, _next) => {
  if (error?.type === 'entity.parse.failed') return res.status(400).json({ error: 'Invalid JSON.' });
  console.error('Parent control request failed:', error.message);
  res.status(500).json({ error: 'Server error. Try again later.' });
});

app.listen(port, '0.0.0.0', () => console.log(`StudyGuard Parent Control listening on ${port}`));
