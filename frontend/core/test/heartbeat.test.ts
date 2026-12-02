import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { Emitter } from 'goodish'
import { BreadboardClass, HEARTBEAT_INTERVAL_MS } from '../src/breadboard'
import { SocketState } from '../src/socket'

// A stand-in for Socket: records what is sent and lets the test drive state / 'open'.
class FakeSocket extends Emitter {
  state = SocketState.PENDING
  sent: any[] = []
  send (message: string) {
    this.sent.push(JSON.parse(message))
  }
  close () {
    this.state = SocketState.CLOSED
  }
}

describe('Breadboard heartbeat', () => {
  let bb: any
  let socket: FakeSocket

  beforeEach(() => {
    vi.useFakeTimers()
    bb = new BreadboardClass()
    socket = new FakeSocket()
    bb.socket = socket
    bb.startHeartbeat()
  })

  afterEach(() => {
    bb.stopHeartbeat()
    vi.useRealTimers()
  })

  const heartbeats = () => socket.sent.filter(m => m.action === 'Heartbeat')

  it('sends nothing (and queues nothing) while the socket is not open', () => {
    vi.advanceTimersByTime(HEARTBEAT_INTERVAL_MS * 3)
    expect(heartbeats()).toHaveLength(0)
  })

  it('sends one immediately on open, then one per interval', () => {
    socket.state = SocketState.OPEN
    socket.emit('open')
    expect(heartbeats()).toHaveLength(1)
    vi.advanceTimersByTime(HEARTBEAT_INTERVAL_MS * 2)
    expect(heartbeats()).toHaveLength(3)
  })

  it('stops when disconnected', () => {
    socket.state = SocketState.OPEN
    bb.disconnect()
    vi.advanceTimersByTime(HEARTBEAT_INTERVAL_MS * 3)
    expect(heartbeats()).toHaveLength(0)
  })
})
