const params = new URLSearchParams(location.hash.slice(1));
const id = params.get('id'), ticket = params.get('ticket'), role = params.get('role');
history.replaceState(null, '', location.pathname);
const el = name => document.getElementById(name);
let pc, stream, cursor = '0', timer, running = false, polling = false, closed = false;
const status = text => { el('callStatus').textContent = text; };
async function api(path, options = {}) {
  const response = await fetch(`/api/calls/${encodeURIComponent(id)}${path}`, {
    ...options, headers: { Authorization: `Bearer ${ticket}`, 'Content-Type': 'application/json' }
  });
  if (response.status === 204) return null;
  const body = await response.json();
  if (!response.ok) throw new Error(body.error || 'Call connection failed.');
  return body;
}
function stopLocal() {
  closed = true; running = false; clearInterval(timer);
  if (pc) { pc.onconnectionstatechange = null; pc.close(); }
  if (stream) stream.getTracks().forEach(track => track.stop());
  el('local').srcObject = null; el('remote').srcObject = null;
  el('join').disabled = true; el('mute').disabled = true; el('camera').disabled = true;
}
async function sendDescription() {
  if (pc.iceGatheringState !== 'complete') await new Promise(resolve => {
    const timeout = setTimeout(done, 8000);
    function done() { clearTimeout(timeout); pc.removeEventListener('icegatheringstatechange', changed); resolve(); }
    function changed() { if (pc.iceGatheringState === 'complete') done(); }
    pc.addEventListener('icegatheringstatechange', changed);
  });
  if (closed) return;
  await api('/signals', { method: 'POST', body: JSON.stringify(pc.localDescription) });
}
async function poll() {
  if (!running || polling) return;
  polling = true;
  try {
    const result = await api(`/signals?after=${cursor}`);
    if (['ended','declined'].includes(result.status)) { stopLocal(); status(result.status === 'declined' ? 'Student declined the call.' : 'Call ended.'); return; }
    for (const signal of result.signals) {
      if (signal.payload.type === 'offer' && role === 'student') {
        await pc.setRemoteDescription(signal.payload);
        await pc.setLocalDescription(await pc.createAnswer());
        await sendDescription();
      } else if (signal.payload.type === 'answer' && role === 'parent') {
        await pc.setRemoteDescription(signal.payload);
      }
      cursor = String(signal.id);
    }
  } catch (error) { status(error.message); }
  finally { polling = false; }
}
el('join').onclick = async () => {
  if (closed || running) return;
  el('join').disabled = true;
  try {
    if (!id || !ticket || !['parent','student'].includes(role)) throw new Error('This call link is invalid.');
    const config = await api('/config');
    stream = await navigator.mediaDevices.getUserMedia({ video: true, audio: true });
    el('local').srcObject = stream;
    pc = new RTCPeerConnection({ iceServers: config.iceServers });
    stream.getTracks().forEach(track => pc.addTrack(track, stream));
    pc.ontrack = event => { el('remote').srcObject = event.streams[0]; };
    pc.onconnectionstatechange = () => {
      if (pc.connectionState === 'connected') status('Connected.');
      if (pc.connectionState === 'failed') status('Connection failed. Leave and request another call. Some networks require a TURN server.');
    };
    running = true; el('mute').disabled = false; el('camera').disabled = false;
    status(role === 'parent' ? 'Waiting for student to join…' : 'Connecting…');
    if (role === 'parent') { await pc.setLocalDescription(await pc.createOffer()); await sendDescription(); }
    timer = setInterval(poll, 2000); await poll();
  } catch (error) {
    stopLocal();
    // A failed permission/device attempt should be retryable after the user
    // releases the microphone or changes the Android permission/privacy toggle.
    closed = false;
    el('join').disabled = false;
    const detail = String(error?.name || '') === 'NotReadableError' || /audio source|device.*busy|could not start/i.test(String(error?.message || ''))
      ? 'Android could not start the microphone. Close other apps using it, check the microphone privacy toggle, then retry.'
      : String(error?.name || '') === 'NotAllowedError'
        ? 'Camera or microphone access was denied. Allow both for StudyGuard in Android settings, then retry.'
        : error.message;
    status(`Could not join: ${detail}`);
  }
};
el('mute').onclick = () => { if (!stream) return; const track = stream.getAudioTracks()[0]; track.enabled = !track.enabled; el('mute').textContent = track.enabled ? 'Mute microphone' : 'Unmute microphone'; };
el('camera').onclick = () => { if (!stream) return; const track = stream.getVideoTracks()[0]; track.enabled = !track.enabled; el('camera').textContent = track.enabled ? 'Turn camera off' : 'Turn camera on'; };
el('end').onclick = async () => {
  stopLocal(); status('Call ended.');
  if (id && ticket) try { await api('/end', { method: 'POST', body: '{}' }); } catch (_) { status('Camera and microphone stopped. The server may take time to close the call.'); }
  if (window.StudyGuardCall) StudyGuardCall.closeCall();
};
window.addEventListener('pagehide', () => {
  if (running && !closed && id && ticket) fetch(`/api/calls/${encodeURIComponent(id)}/end`, {
    method: 'POST', headers: { Authorization: `Bearer ${ticket}`, 'Content-Type': 'application/json' }, body: '{}', keepalive: true
  }).catch(() => {});
  if (stream) stream.getTracks().forEach(track => track.stop());
  if (pc) pc.close();
});
if (!id || !ticket) { el('join').disabled = true; status('Open this page from a StudyGuard call request.'); }
