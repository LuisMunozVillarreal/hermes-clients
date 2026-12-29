import { speechGate } from './composer.js';

export function voice({ onSegment, onState }) {
  let active;
  let pending = Promise.resolve();

  function stop() {
    active?.finish();
    return pending;
  }

  async function start() {
    if (active) return;
    const session = { finish };
    active = session;
    let context, stream, timer, clip;

    function finish(message = 'Stopped') {
      if (active !== session) return;
      active = null;
      clearInterval(timer);
      if (clip?.recorder.state === 'recording') {
        if (clip.voiced && message === 'Stopped') segment(clip);
        else clip.recorder.stop();
      }
      stream?.getTracks().forEach(track => {
        track.onended = null;
        track.stop();
      });
      context?.close().catch(() => {});
      onState(message);
    }

    function record() {
      const recorder = new MediaRecorder(stream);
      const parts = [];
      clip = {
        recorder, parts, started: performance.now(), voiced: false,
        // The zero-delay gate lets Stop flush only sustained speech.
        hasSpeech: speechGate(0), shouldSend: speechGate(4),
      };
      recorder.ondataavailable = ({ data }) => { if (data.size) parts.push(data); };
      recorder.onerror = () => {
        if (clip.recorder === recorder) finish('Microphone recording failed');
      };
      recorder.start(1000);
    }

    function segment({ recorder: current, parts }) {
      // Reserve the send order before the asynchronous final data event.
      const ready = new Promise(resolve => { current.onstop = () => resolve(); });
      current.stop();
      pending = pending.then(async () => {
        await ready;
        if (!parts.length) throw new Error('Empty recording');
        const type = current.mimeType || parts[0].type;
        const extension = type.includes('mp4') ? 'm4a' : type.includes('ogg') ? 'ogg' : 'webm';
        await onSegment(new File(parts, `voice-${Date.now()}.${extension}`, { type }));
      }).catch(() => { if (active === session) onState('Could not send voice message'); });
    }

    onState('Starting microphone…');
    try {
      context = new AudioContext();
      await context.resume();
      if (active !== session) return;
      stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      if (active !== session) return stream.getTracks().forEach(track => track.stop());
      stream.getTracks().forEach(track => { track.onended = () => finish('Microphone disconnected'); });
      const analyser = context.createAnalyser();
      analyser.fftSize = 2048;
      context.createMediaStreamSource(stream).connect(analyser);
      const samples = new Float32Array(analyser.fftSize);
      record();
      timer = setInterval(() => {
        if (context.state !== 'running') return;
        analyser.getFloatTimeDomainData(samples);
        let energy = 0;
        for (const sample of samples) energy += sample * sample;
        const now = performance.now();
        const rms = Math.sqrt(energy / samples.length);
        clip.voiced ||= clip.hasSpeech(now, rms);
        // Discard idle recordings so a long wait cannot become a huge upload.
        const idle = !clip.voiced && rms < 0.025 && now - clip.started >= 5000;
        if (!clip.shouldSend(now, rms) && !idle) return;
        try {
          if (idle) clip.recorder.stop();
          else segment(clip);
          record();
        } catch { finish('Microphone recording failed'); }
      }, 50);
      onState('Listening');
    } catch (error) {
      if (active !== session) return;
      finish('Could not start microphone');
      throw error;
    }
  }
  return { start, stop };
}
