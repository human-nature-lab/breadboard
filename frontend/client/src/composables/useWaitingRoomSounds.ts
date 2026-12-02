import { watch, Ref } from 'vue'
import { playReadyUpSound, playReadyUpFailedSound, unlockAudio } from '../lib/sound'

type WaitingRoomState = {
  state?: string
  readyUpFailures?: number
} | null | undefined

/**
 * Play the waiting-room sound cues:
 *  - a chime when the Ready button appears (state changes to 'ready-up');
 *  - a buzz when this player misses a ready-up (readyUpFailures goes up).
 * Nothing plays for the state the page loads in -- only for changes after that.
 */
export function useWaitingRoomSounds (waitingRoom: Ref<WaitingRoomState>) {
  unlockAudio()

  watch(
    () => waitingRoom.value?.state,
    (state, prev) => {
      if (state === 'ready-up' && prev !== 'ready-up') {
        playReadyUpSound()
      }
    },
  )

  watch(
    () => waitingRoom.value?.readyUpFailures,
    (failures, prev) => {
      if (typeof failures === 'number' && typeof prev === 'number' && failures > prev) {
        playReadyUpFailedSound()
      }
    },
  )
}
