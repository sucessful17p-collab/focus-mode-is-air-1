const $ = (id) => document.getElementById(id);
let refreshTimer = 0;
const focusDrafts = new Map();
function message(text, error = false) { const box = $('notice'); box.textContent = text; box.className = `notice${error ? ' error' : ''}`; box.style.display = 'block'; }
async function api(path, options = {}) {
  const response = await fetch(`/api${path}`, { credentials: 'same-origin', ...options, headers: { 'Content-Type': 'application/json', ...(options.headers || {}) } });
  if (response.status === 204) return null;
  const body = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(body.error || `Request failed (${response.status}).`);
  return body;
}
function showAuth() { $('auth').hidden = false; $('dashboard').hidden = true; clearInterval(refreshTimer); }
async function showDashboard() { $('auth').hidden = true; $('dashboard').hidden = false; $('creatorBadge').hidden = true; $('pairCode').hidden = true; try { const me = await api('/parent/me'); $('creatorBadge').hidden = !me.creator; } catch { showAuth(); return; } refreshStudents(); clearInterval(refreshTimer); refreshTimer = setInterval(refreshStudents, 15000); }
async function authenticate(path) {
  try { await api(path, { method: 'POST', body: JSON.stringify({ email: $('email').value.trim(), password: $('password').value }) }); $('password').value = ''; showDashboard(); message('Signed in. Generate a one-time code to link a student phone.'); }
  catch (error) { message(error.message, true); }
}
$('register').addEventListener('click', () => authenticate('/parent/register'));
$('login').addEventListener('click', () => authenticate('/parent/login'));
$('creatorLogin').addEventListener('click', async () => {
  try { await api('/creator/login', { method: 'POST', body: JSON.stringify({ password: $('creatorPassword').value }) }); $('creatorPassword').value = ''; showDashboard(); message('Creator admin signed in. Pair each device to manage it.'); }
  catch (error) { message(error.message, true); }
});
$('makeCode').addEventListener('click', async () => {
  try { const result = await api('/parent/pair-codes', { method: 'POST', body: '{}' }); $('pairCode').textContent = `${result.code} · expires in 10 minutes`; $('pairCode').hidden = false; message('Give this code to the student to enter on their phone. The student must approve pairing there.'); }
  catch (error) { message(error.message, true); }
});
function formatTime(value) { if (!value) return '—'; return new Date(value).toLocaleString(); }
function createStudentCard(student) {
  const card = document.createElement('article'); card.className = 'student';
  const head = document.createElement('div'); head.className = 'student-head';
  const name = document.createElement('strong'); name.textContent = student.label;
  const badge = document.createElement('span'); badge.className = `badge${student.focus_active ? '' : ' off'}`; badge.textContent = student.focus_active ? `Focus until ${formatTime(student.focus_ends_at)}` : 'Focus off';
  head.append(name, badge); card.append(head);
  const seen = document.createElement('p'); seen.textContent = `Last connected: ${formatTime(student.last_seen)}`; card.append(seen);
  const current = document.createElement('p'); current.textContent = `Current app: ${student.current_app || 'Not shared or unavailable'}`; card.append(current);
  if (student.student_stopped_at) {
    const stopped = document.createElement('p'); stopped.textContent = `Student ended a parent focus session early · ${formatTime(student.student_stopped_at)}`; card.append(stopped);
  }
  const draft = focusDrafts.get(student.id) || { task: 'Study session', minutes: 25, strict: true };
  const form = document.createElement('div'); form.className = 'commands';
  const taskLabel = document.createElement('label'); taskLabel.textContent = 'Study task';
  const task = document.createElement('input'); task.maxLength = 100; task.value = draft.task; taskLabel.append(task);
  const timeLabel = document.createElement('label'); timeLabel.textContent = 'Duration';
  const minutes = document.createElement('select');
  [25, 45, 60, 90, 120, 180].forEach(n => { const option = document.createElement('option'); option.value = String(n); option.textContent = `${n} minutes`; minutes.append(option); }); timeLabel.append(minutes);
  minutes.value = String(draft.minutes);
  const strictLabel = document.createElement('label');
  const strict = document.createElement('input'); strict.type = 'checkbox'; strict.checked = draft.strict;
  strictLabel.append(strict, document.createTextNode(' Use strict blocking for this session'));
  const saveDraft = () => focusDrafts.set(student.id, { task: task.value, minutes: Number(minutes.value), strict: strict.checked });
  task.addEventListener('input', saveDraft); minutes.addEventListener('change', saveDraft); strict.addEventListener('change', saveDraft);
  const start = document.createElement('button'); start.textContent = 'Request focus'; start.disabled = student.focus_active;
  start.addEventListener('click', async () => {
    try { await api(`/parent/students/${encodeURIComponent(student.id)}/commands`, { method: 'POST', body: JSON.stringify({ minutes: Number(minutes.value), task: task.value.trim(), strict_mode: strict.checked }) }); message('Focus request queued. The student phone must be online with StudyGuard and its reminder service enabled.'); refreshStudents(); }
    catch (error) { message(error.message, true); }
  });
  const unlink = document.createElement('button'); unlink.className = 'secondary'; unlink.textContent = 'Unlink'; unlink.addEventListener('click', async () => {
    if (!confirm(`Unlink ${student.label}?`)) return;
    try { await api(`/parent/students/${encodeURIComponent(student.id)}`, { method: 'DELETE' }); message('Student unlinked.'); refreshStudents(); }
    catch (error) { message(error.message, true); }
  });
  const call = document.createElement('button'); call.className = 'secondary'; call.textContent = 'Request video call';
  call.addEventListener('click', async () => {
    const tab = window.open('about:blank', '_blank');
    if (!tab) { message('Allow popups to open the call page.', true); return; }
    try {
      const result = await api(`/parent/students/${encodeURIComponent(student.id)}/calls`, { method: 'POST', body: '{}' });
      tab.location.href = `/parent/call.html#${new URLSearchParams({ id: result.id, ticket: result.token, role: 'parent' })}`;
      message('Video call requested. The student can join or decline on their phone.');
    } catch (error) { tab.close(); message(error.message, true); }
  });
  form.append(taskLabel, timeLabel, strictLabel, start, call, unlink); card.append(form); return card;
}
async function refreshStudents() {
  try { const result = await api('/parent/students'); const list = $('students'); list.replaceChildren(); if (!result.students.length) { const empty = document.createElement('p'); empty.textContent = 'No student phones linked yet. Generate a code, then have the student approve it in StudyGuard.'; list.append(empty); } else result.students.forEach(student => list.append(createStudentCard(student))); }
  catch (error) { if (/sign in|session expired/i.test(error.message)) showAuth(); else message(error.message, true); }
}
$('refresh').addEventListener('click', refreshStudents);
$('logout').addEventListener('click', async () => { try { await api('/parent/logout', { method: 'POST', body: '{}' }); } finally { showAuth(); message('Signed out.'); } });
api('/parent/me').then(showDashboard).catch(showAuth);
