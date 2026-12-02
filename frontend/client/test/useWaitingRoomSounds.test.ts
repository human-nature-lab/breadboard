import { describe, it, expect, beforeEach, vi } from 'vitest'
import { ref, nextTick } from 'vue'

vi.mock('../src/lib/sound', () => ({
  playReadyUpSound: vi.fn(),
  playReadyUpFailedSound: vi.fn(),
  unlockAudio: vi.fn(),
}))

import { playReadyUpSound, playReadyUpFailedSound, unlockAudio } from '../src/lib/sound'
import { useWaitingRoomSounds } from '../src/composables/useWaitingRoomSounds'

beforeEach(() => {
  vi.clearAllMocks()
})

describe('useWaitingRoomSounds', () => {
  it('arms audio unlocking', () => {
    useWaitingRoomSounds(ref({ state: 'waiting-room', readyUpFailures: 0 }))
    expect(unlockAudio).toHaveBeenCalledTimes(1)
  })

  it('chimes when the ready-up button appears, not for the state the page loads in', async () => {
    const wr = ref<any>({ state: 'ready-up', readyUpFailures: 0 })
    useWaitingRoomSounds(wr)
    await nextTick()
    expect(playReadyUpSound).not.toHaveBeenCalled()

    wr.value.state = 'waiting-room'
    await nextTick()
    wr.value.state = 'ready-up'
    await nextTick()
    expect(playReadyUpSound).toHaveBeenCalledTimes(1)
    expect(playReadyUpFailedSound).not.toHaveBeenCalled()
  })

  it('buzzes when this player misses a ready-up', async () => {
    const wr = ref<any>({ state: 'ready-up', readyUpFailures: 0 })
    useWaitingRoomSounds(wr)

    // The server ends the round: back to waiting, with one more failure.
    wr.value = { state: 'waiting-room', readyUpFailures: 1 }
    await nextTick()
    expect(playReadyUpFailedSound).toHaveBeenCalledTimes(1)
  })

  it('stays quiet when failures reset (readmitted) or the waiting-room state disappears', async () => {
    const wr = ref<any>({ state: 'waiting-room', readyUpFailures: 2 })
    useWaitingRoomSounds(wr)
    wr.value = { state: 'waiting-room', readyUpFailures: 0 }
    await nextTick()
    wr.value = undefined
    await nextTick()
    expect(playReadyUpFailedSound).not.toHaveBeenCalled()
    expect(playReadyUpSound).not.toHaveBeenCalled()
  })
})
