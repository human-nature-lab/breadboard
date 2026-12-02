// Tests for presence.groovy (PlayerPresence). Run via:
//   sbt -java-home <jdk8> "testOnly GroovyScriptTests"
// Each test uses its own PlayerPresence (or unique ids on the engine's `presence`) so state can't
// leak between tests.

test("an unknown player counts as present") {
  def p = new PlayerPresence()
  assert p.isPresent("never-seen")
  assert p.awayMillis("never-seen") == 0
}

test("a closed socket makes a player absent immediately, and a reconnect makes them present") {
  def p = new PlayerPresence()
  p.markConnected("pr-a")
  assert p.isPresent("pr-a")

  p.markDisconnected("pr-a")
  assert !p.isPresent("pr-a")          // absent at once, even though away for ~0ms
  Thread.sleep(30)
  assert p.awayMillis("pr-a") >= 30

  p.markConnected("pr-a")
  assert p.isPresent("pr-a")
  assert p.awayMillis("pr-a") == 0
}

test("a heartbeating client goes absent once its heartbeat is stale, and a heartbeat revives it") {
  def p = new PlayerPresence()
  p.heartbeatTimeoutMs = 40
  p.markConnected("pr-hb")
  p.markSeen("pr-hb")
  assert p.isPresent("pr-hb")

  Thread.sleep(80)
  assert !p.isPresent("pr-hb")          // socket still "open", but silent past the timeout
  assert p.awayMillis("pr-hb") > 0

  p.markSeen("pr-hb")
  assert p.isPresent("pr-hb")
}

test("custom-event activity keeps a heartbeating client alive but never opts a client in") {
  def p = new PlayerPresence()
  p.heartbeatTimeoutMs = 40
  p.markConnected("pr-old")
  p.markActive("pr-old")                // an old frontend that never heartbeats
  Thread.sleep(80)
  assert p.isPresent("pr-old")          // not judged on heartbeats at all

  p.markSeen("pr-new")
  Thread.sleep(25)
  p.markActive("pr-new")                // activity refreshes the heartbeat clock
  Thread.sleep(25)
  assert p.isPresent("pr-new")
}

test("the engine's presence tracker is driven by the server's socket and heartbeat events") {
  assert PlayerPresence.current.is(presence)

  events.emit("__client-connected", [clientId: "pr-ev"])
  assert presence.isPresent("pr-ev")
  events.emit("__client-disconnected", [clientId: "pr-ev"])
  assert !presence.isPresent("pr-ev")
  events.emit("__client-connected", [clientId: "pr-ev"])
  assert presence.isPresent("pr-ev")

  events.emit("__client-heartbeat", [clientId: "pr-ev"])
  // A heartbeat opts the client into heartbeat liveness; it's fresh, so still present.
  assert presence.isPresent("pr-ev")
  presence.forget("pr-ev")
}
