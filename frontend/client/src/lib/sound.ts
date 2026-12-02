// Short synthesized sound cues (Web Audio API, no audio files to ship).
//
// Browsers block audio until the page has had a user gesture. unlockAudio() creates/resumes the
// AudioContext on the first click/keypress, so cues can play later even when they are triggered by
// a server update rather than a click. Before that, play attempts are silently skipped.

type Tone = {
  freq: number        // Hz at the start of the tone
  endFreq?: number    // Hz at the end (glide), defaults to freq
  start: number       // seconds after the cue begins
  duration: number    // seconds
  type?: OscillatorType
  gain?: number       // peak volume 0..1
}

let ctx: AudioContext | null = null

function getContext (): AudioContext | null {
  if (ctx) return ctx
  const Ctor = (window as any).AudioContext || (window as any).webkitAudioContext
  if (!Ctor) return null
  try {
    ctx = new Ctor() as AudioContext
  } catch (e) {
    return null
  }
  return ctx
}

const UNLOCK_EVENTS = ['pointerdown', 'keydown', 'touchstart']

function unlock () {
  const c = getContext()
  if (c && c.state === 'suspended') {
    c.resume().catch(() => {})
  }
  if (!c || c.state === 'running') {
    UNLOCK_EVENTS.forEach(e => window.removeEventListener(e, unlock, true))
  }
}

/** Arrange for audio to be enabled on the next user gesture. Safe to call repeatedly. */
export function unlockAudio () {
  UNLOCK_EVENTS.forEach(e => window.addEventListener(e, unlock, true))
}

function play (tones: Tone[]) {
  const c = getContext()
  if (!c) return
  if (c.state === 'suspended') {
    // May succeed if the page has had a gesture; otherwise the tones are dropped silently.
    c.resume().catch(() => {})
  }
  const t0 = c.currentTime + 0.01
  for (const tone of tones) {
    const osc = c.createOscillator()
    const amp = c.createGain()
    osc.type = tone.type || 'sine'
    const start = t0 + tone.start
    const end = start + tone.duration
    osc.frequency.setValueAtTime(tone.freq, start)
    if (tone.endFreq) {
      osc.frequency.linearRampToValueAtTime(tone.endFreq, end)
    }
    // Short attack and exponential release so tones don't click.
    const peak = tone.gain ?? 0.25
    amp.gain.setValueAtTime(0.0001, start)
    amp.gain.exponentialRampToValueAtTime(peak, start + 0.02)
    amp.gain.exponentialRampToValueAtTime(0.0001, end)
    osc.connect(amp)
    amp.connect(c.destination)
    osc.start(start)
    osc.stop(end + 0.05)
  }
}

/** Bright rising chime, played twice: "the Ready button is here". */
export function playReadyUpSound () {
  const notes = [523.25, 659.25, 783.99] // C5 E5 G5
  const tones: Tone[] = []
  for (const repeat of [0, 0.7]) {
    notes.forEach((freq, i) => {
      tones.push({ freq, start: repeat + i * 0.12, duration: 0.35 })
    })
  }
  play(tones)
}

/** Low falling buzz: "you missed the ready-up". */
export function playReadyUpFailedSound () {
  play([
    { freq: 392, endFreq: 330, start: 0, duration: 0.25, type: 'triangle', gain: 0.3 },
    { freq: 311, endFreq: 196, start: 0.28, duration: 0.5, type: 'triangle', gain: 0.3 },
  ])
}
