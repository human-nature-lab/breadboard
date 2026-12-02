import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'

// jsdom has no Web Audio; a minimal fake records the oscillators each cue schedules.
function installFakeAudio (initialState: string) {
  const oscillators: any[] = []
  const contexts: any[] = []
  const param = () => ({
    setValueAtTime: vi.fn(),
    linearRampToValueAtTime: vi.fn(),
    exponentialRampToValueAtTime: vi.fn(),
  })
  class FakeAudioContext {
    state = initialState
    currentTime = 0
    destination = {}
    constructor () { contexts.push(this) }
    resume = vi.fn(() => { this.state = 'running'; return Promise.resolve() })
    createOscillator () {
      const osc = { type: '', frequency: param(), connect: vi.fn(), start: vi.fn(), stop: vi.fn() }
      oscillators.push(osc)
      return osc
    }
    createGain () {
      return { gain: param(), connect: vi.fn() }
    }
  }
  vi.stubGlobal('AudioContext', FakeAudioContext)
  return Object.assign(oscillators, { contexts })
}

describe('sound cues', () => {
  beforeEach(() => {
    vi.resetModules() // sound.ts caches its AudioContext per module instance
  })
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('the ready-up chime schedules a rising three-note arpeggio, twice', async () => {
    const oscillators = installFakeAudio('running')
    const { playReadyUpSound } = await import('../src/lib/sound')
    playReadyUpSound()
    expect(oscillators).toHaveLength(6)
    const freqs = oscillators.map(o => o.frequency.setValueAtTime.mock.calls[0][0])
    expect(freqs).toEqual([523.25, 659.25, 783.99, 523.25, 659.25, 783.99])
    oscillators.forEach(o => expect(o.start).toHaveBeenCalled())
  })

  it('the failure cue schedules two falling tones', async () => {
    const oscillators = installFakeAudio('running')
    const { playReadyUpFailedSound } = await import('../src/lib/sound')
    playReadyUpFailedSound()
    expect(oscillators).toHaveLength(2)
    for (const o of oscillators) {
      const from = o.frequency.setValueAtTime.mock.calls[0][0]
      const to = o.frequency.linearRampToValueAtTime.mock.calls[0][0]
      expect(to).toBeLessThan(from)
    }
  })

  it('a user gesture resumes a suspended audio context', async () => {
    const { contexts } = installFakeAudio('suspended')
    const { unlockAudio } = await import('../src/lib/sound')
    unlockAudio()
    expect(contexts).toHaveLength(0)          // nothing created before a gesture
    window.dispatchEvent(new Event('pointerdown'))
    expect(contexts).toHaveLength(1)
    expect(contexts[0].resume).toHaveBeenCalledTimes(1)
    await Promise.resolve()
    expect(contexts[0].state).toBe('running')
  })

  it('does nothing when Web Audio is unavailable', async () => {
    vi.stubGlobal('AudioContext', undefined)
    const { playReadyUpSound, playReadyUpFailedSound } = await import('../src/lib/sound')
    expect(() => { playReadyUpSound(); playReadyUpFailedSound() }).not.toThrow()
  })
})
