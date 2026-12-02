import java.util.concurrent.ConcurrentHashMap

// ---------------------------------------------------------------------------
// Player presence: is a participant's browser still connected?
// ---------------------------------------------------------------------------
// Two signals feed this tracker, both delivered on the global event bus by ScriptBoard:
//
//   * Socket lifecycle -- "__client-connected" / "__client-disconnected" fire when a player's
//     WebSocket opens / closes. Fast and exact for tab closes, navigations and refreshes.
//   * Liveness -- "__client-heartbeat" (the core client sends one every few seconds) and any
//     CustomEvent from the client. Catches the silent cases where the socket never reports a
//     close: a laptop going to sleep, a dropped network. A client is only judged on heartbeats
//     once it has sent one, so older frontends that never heartbeat fall back to socket events.
//
// A player we have never heard about (e.g. a vertex created by a script, or a unit test) counts as
// present: presence only ever makes a player *absent* on positive evidence.
//
// Consumers (e.g. WaitingRoom) ask awayMillis(id) / isPresent(id) and decide their own grace
// periods. A refresh briefly closes the socket, so callers should not treat a short absence as a
// departure.
class PlayerPresence {
  // The tracker for the currently loaded engine. Classes can't see script bindings, so classes
  // such as WaitingRoom read the instance from here; presence.groovy assigns it on every load.
  static PlayerPresence current = null

  // How long without a heartbeat (from a client that does heartbeat) before it counts as away.
  // Browsers throttle timers in background tabs (Chrome: down to once a minute after a few minutes
  // hidden), so this must comfortably exceed 60s or every tabbed-away participant looks gone.
  long heartbeatTimeoutMs = 90000

  // Per-client state, keyed by client (= player vertex) id. Written from socket threads, read from
  // timer threads: ConcurrentHashMaps of immutable-ish values.
  private final Map<String, Boolean> connected = new ConcurrentHashMap<String, Boolean>()
  private final Map<String, Long> disconnectedAt = new ConcurrentHashMap<String, Long>()
  private final Map<String, Long> lastHeartbeat = new ConcurrentHashMap<String, Long>()

  public void markConnected(String id) {
    if (id == null) return
    connected.put(id, true)
    disconnectedAt.remove(id)
    // A fresh socket is proof of life; reset the heartbeat clock so a stale value from before a
    // long disconnect doesn't immediately mark them away again.
    if (lastHeartbeat.containsKey(id)) lastHeartbeat.put(id, now())
  }

  public void markDisconnected(String id) {
    if (id == null) return
    connected.put(id, false)
    disconnectedAt.put(id, now())
  }

  // A heartbeat: opts this client into heartbeat-based liveness and refreshes it.
  public void markSeen(String id) {
    if (id == null) return
    lastHeartbeat.put(id, now())
  }

  // Other client activity (a custom event). Refreshes liveness for clients that heartbeat, but
  // never opts a client in -- a frontend that doesn't heartbeat must not time out after 90s.
  public void markActive(String id) {
    if (id == null) return
    if (lastHeartbeat.containsKey(id)) lastHeartbeat.put(id, now())
  }

  // How long this player has been away, in ms: time since the socket closed, or time past the
  // heartbeat timeout, whichever is longer. 0 if present or unknown. Use isPresent for yes/no.
  public long awayMillis(String id) {
    if (id == null) return 0
    long t = now()
    long away = 0
    Long closedAt = disconnectedAt.get(id)
    if (Boolean.FALSE.equals(connected.get(id)) && closedAt != null) {
      away = t - closedAt
    }
    Long hb = lastHeartbeat.get(id)
    if (hb != null) {
      long silentFor = t - hb
      if (silentFor > heartbeatTimeoutMs) {
        away = Math.max(away, silentFor - heartbeatTimeoutMs)
      }
    }
    return away
  }

  // Present = socket not known to be closed, and (for heartbeating clients) heartbeat not stale.
  // Not derived from awayMillis: a player who disconnected this very millisecond is away for 0ms
  // but must already count as absent.
  public boolean isPresent(String id) {
    if (id == null) return true
    if (Boolean.FALSE.equals(connected.get(id))) return false
    Long hb = lastHeartbeat.get(id)
    return hb == null || now() - hb <= heartbeatTimeoutMs
  }

  // Forget a client entirely (e.g. once they've finished the study).
  public void forget(String id) {
    if (id == null) return
    connected.remove(id)
    disconnectedAt.remove(id)
    lastHeartbeat.remove(id)
  }

  protected long now() {
    return System.currentTimeMillis()
  }
}

presence = new PlayerPresence()
PlayerPresence.current = presence

// Event names must match ScriptBoard.addClient (app/models/ScriptBoard.java).
events.on("__client-connected", { Map data ->
  presence.markConnected(data?.clientId?.toString())
})
events.on("__client-disconnected", { Map data ->
  presence.markDisconnected(data?.clientId?.toString())
})
events.on("__client-heartbeat", { Map data ->
  presence.markSeen(data?.clientId?.toString())
})
// Any client-originated custom event is also proof of life.
events.on("CustomEvent", { Map params, Map clientData ->
  presence.markActive(clientData?.clientId?.toString())
})
