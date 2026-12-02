package models;

import com.fasterxml.jackson.databind.JsonNode;
import groovy.lang.Closure;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import play.libs.F.Callback0;
import play.mvc.WebSocket;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * The presence events ScriptBoard emits to the scripts (consumed by groovy/presence.groovy):
 * a socket close reports {@code __client-disconnected} unless the client has already reconnected
 * on a newer socket, and a {@code Heartbeat} message reports {@code __client-heartbeat}.
 *
 * <p>No {@code FakeApplication}: only the static helpers are exercised, with a real
 * {@link WebSocket.In} whose close callbacks are fired by hand.
 */
public class ScriptBoardPresenceTest {

    private final List<String> disconnected = new ArrayList<>();
    private final List<String> heartbeats = new ArrayList<>();
    private Closure onDisconnect;
    private Closure onHeartbeat;

    @Before
    public void listen() {
        onDisconnect = new Closure(null) {
            public void doCall(Map data) { disconnected.add(data.get("clientId").toString()); }
        };
        onHeartbeat = new Closure(null) {
            public void doCall(Map data) { heartbeats.add(data.get("clientId").toString()); }
        };
        ScriptBoard.scriptEvents().on(ScriptBoard.CLIENT_DISCONNECTED_EVENT, onDisconnect);
        ScriptBoard.scriptEvents().on(ScriptBoard.CLIENT_HEARTBEAT_EVENT, onHeartbeat);
    }

    @After
    public void unlisten() {
        ScriptBoard.scriptEvents().off(ScriptBoard.CLIENT_DISCONNECTED_EVENT, onDisconnect);
        ScriptBoard.scriptEvents().off(ScriptBoard.CLIENT_HEARTBEAT_EVENT, onHeartbeat);
    }

    private static void close(WebSocket.In<JsonNode> in) {
        for (Callback0 cb : in.closeCallbacks) {
            try {
                cb.invoke();
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        }
    }

    @Test
    public void closingTheCurrentSocketReportsADisconnect() {
        WebSocket.In<JsonNode> in = new WebSocket.In<>();
        Client client = new Client("p1", null, in, null);
        ScriptBoard.watchClientClose(client, in, "p1");

        close(in);
        assertEquals(java.util.Arrays.asList("p1"), disconnected);
    }

    @Test
    public void aStaleSocketClosingAfterAReconnectIsIgnored() {
        WebSocket.In<JsonNode> oldIn = new WebSocket.In<>();
        Client client = new Client("p2", null, oldIn, null);
        ScriptBoard.watchClientClose(client, oldIn, "p2");

        // The client reconnects (page refresh): addClient installs the new socket on the same Client.
        WebSocket.In<JsonNode> newIn = new WebSocket.In<>();
        client.setIn(newIn);
        ScriptBoard.watchClientClose(client, newIn, "p2");

        close(oldIn);                       // the old socket's close arrives late
        assertTrue("stale close must not report the reconnected client as gone", disconnected.isEmpty());

        close(newIn);
        assertEquals(java.util.Arrays.asList("p2"), disconnected);
    }

    @Test
    public void heartbeatMessagesAreReportedAndOtherActionsAreNot() {
        assertTrue(ScriptBoard.handleHeartbeat("Heartbeat", "p3"));
        assertFalse(ScriptBoard.handleHeartbeat("LogIn", "p3"));
        assertFalse(ScriptBoard.handleHeartbeat("CustomEvent", "p3"));
        assertEquals(java.util.Arrays.asList("p3"), heartbeats);
    }
}
