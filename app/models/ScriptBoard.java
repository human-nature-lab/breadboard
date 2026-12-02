package models;

import akka.actor.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tinkerpop.blueprints.Edge;
import com.tinkerpop.blueprints.Graph;
import com.tinkerpop.blueprints.Vertex;
import com.tinkerpop.gremlin.groovy.GremlinGroovyPipeline;
import groovy.util.ObservableMap;
import groovy.lang.Closure;
import logging.LogCapture;
import org.apache.commons.lang3.StringUtils;
import org.codehaus.groovy.control.CompilationFailedException;
import play.Logger;
import play.Play;
import play.libs.F.Callback;
import play.libs.F.Callback0;
import play.libs.Json;
import play.mvc.WebSocket;

import javax.script.*;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import play.libs.Akka;
import scala.concurrent.duration.Duration;

public class ScriptBoard extends UntypedActor {
  private static ObjectMapper mapper = new ObjectMapper();
  /** Results of admin-run scripts; a child of "application", so it shares its configured level. */
  private static final Logger.ALogger scriptLogger = Logger.of("application.script");

  private static ScriptEngineManager manager = new ScriptEngineManager();
  private static ScriptEngine engine;

  private static Map results = new HashMap();
  private static PlayerActionsInterface playerActions;
  private static BreadboardGraphInterface graphInterface;
  private static BreadboardGraphChangedListener graphChangedListener;
  private static FileWatcher fileWatcher;
  private static EventTracker eventTracker = new EventTracker();
  private static EventBus<Map> eventBus = new EventBus();

  private static Random rand = new Random();
  // ConcurrentHashMap: the keepalive scheduler thread iterates this map
  // while the actor thread adds/removes clients. volatile: init() swaps in a
  // fresh map on reload, and the scheduler thread must see the new one.
  private static volatile Map<String, Client> clients = new ConcurrentHashMap<>();

  // Presence events emitted to the groovy scripts (see groovy/presence.groovy).
  static final String CLIENT_CONNECTED_EVENT = "__client-connected";
  static final String CLIENT_DISCONNECTED_EVENT = "__client-disconnected";
  static final String CLIENT_HEARTBEAT_EVENT = "__client-heartbeat";

  static final String HEARTBEAT_ACTION = "Heartbeat";

  static void emitPresence(String eventName, String clientId) {
    Map<String, Object> data = new HashMap<>();
    data.put("clientId", clientId);
    eventBus.emit(eventName, data);
  }

  /** The script event bus. Package-private so tests can listen for presence events. */
  static EventBus<Map> scriptEvents() {
    return eventBus;
  }

  /**
   * Report this socket's close to the scripts (tab closed, navigated away, network lost, or a
   * refresh -- consumers apply their own grace period). On a reconnect the old socket's close can
   * arrive after the new socket is installed on the client; only report the close if this socket
   * is still the client's current one.
   */
  static void watchClientClose(final Client client, final WebSocket.In<JsonNode> in, final String clientId) {
    in.onClose(new Callback0() {
      public void invoke() {
        if (client.in == in) {
          emitPresence(CLIENT_DISCONNECTED_EVENT, clientId);
        }
      }
    });
  }

  /** Handle a client heartbeat message. Returns false if {@code action} isn't a heartbeat. */
  static boolean handleHeartbeat(String action, String clientId) {
    if (!HEARTBEAT_ACTION.equals(action)) return false;
    emitPresence(CLIENT_HEARTBEAT_EVENT, clientId);
    return true;
  }

  // One shared keepalive tick for every player socket. Proxies in front of
  // Breadboard commonly kill a WebSocket after 60s without server-to-client
  // traffic (nginx's proxy_read_timeout defaults to 60s), and a static graph
  // can legitimately stay silent for longer than that. Verified on prod
  // 2026-07-11: nginx closed quiet-but-alive clients with code 1006 after
  // exactly 60s of upstream silence. Clients ignore messages without a key
  // they recognize, so this is a no-op for every frontend version. One
  // scheduler for all clients - never one timer per connection.
  private static final long KEEPALIVE_INTERVAL_MS = 25000;
  private static final AtomicBoolean keepaliveStarted = new AtomicBoolean(false);

  private static void ensureKeepalive() {
    if (!keepaliveStarted.compareAndSet(false, true)) return;
    Akka.system().scheduler().schedule(
        Duration.create(KEEPALIVE_INTERVAL_MS, TimeUnit.MILLISECONDS),
        Duration.create(KEEPALIVE_INTERVAL_MS, TimeUnit.MILLISECONDS),
        new Runnable() {
          public void run() {
            ObjectNode keepalive = Json.newObject();
            keepalive.put("keepalive", System.currentTimeMillis());
            for (Client client : clients.values()) {
              try {
                client.out.write(keepalive);
              } catch (Exception e) {
                // Dead socket; the client's own disconnect path reaps it.
              }
            }
          }
        },
        Akka.system().dispatcher());
  }

  // AMT lifecycle timers scheduled by the HitCreated handler. Tracked so they can be
  // cancelled on reload / on re-submit instead of being orphaned (MEMORY_LEAKS.md L6).
  // CopyOnWriteArrayList because the static state is shared across ScriptBoard actors.
  static final List<Timer> amtTimers = new CopyOnWriteArrayList<Timer>();

  // A list of admins currently watching the game.
  private static ArrayList<Admin> admins = new ArrayList<>();
  private static UserDataInterface instanceData;
  private GameListener gameListener = new GameListener();

  private Long experimentId;
  private Long instanceId;

  public static boolean checkPassword(String _password) {
    // If no password is set, always return true
    if (engine == null || engine.get("password") == null)
      return true;
    Object password = engine.get("password");
    return _password.equals(password.toString());
  }

  public ScriptBoard() throws IOException, ScriptException {
    rebuildScriptBoard(null);
  }

  private void init() {
    results = new HashMap();
    mapper = new ObjectMapper();
    admins = new ArrayList<>();
    clients = new ConcurrentHashMap<>();
    eventTracker = new EventTracker();
    manager = new ScriptEngineManager();
    eventBus.clear();
  }

  private void disconnectClients () {
    // Disconnect all connected clients
    for (Client client : clients.values()) {
      client.disconnect();
      // Also drop the client from the graph-change dispatch registry. Otherwise the
      // listener keeps a reference to every client that ever connected (a leak) and
      // keeps dispatching graph updates to its now-closed socket until a same-id
      // client happens to reconnect and overwrite the entry.
      if (graphChangedListener != null) {
        graphChangedListener.removeClientListener(client);
      }
    }
    clients.clear();
  }

  /** Cancel and forget every tracked AMT lifecycle timer. Safe to call when none exist. */
  static void cancelAmtTimers() {
    for (Timer t : amtTimers) {
      t.cancel();
    }
    amtTimers.clear();
  }

  /**
   * Schedule the two AMT lifecycle timers, first cancelling any still pending from an
   * earlier HIT submission so they are never orphaned. Extracted from the HitCreated
   * handler so the scheduling/cancellation contract is unit-testable without the actor
   * or a live script engine (MEMORY_LEAKS.md L6).
   *
   * @param noNewConnectionsDelayMs delay after which no new client connections are allowed
   * @param startInitStepDelayMs    delay after which {@code initStep.start()} is sent
   * @param onNoNewConnections      action run by the first timer
   * @param onStartInitStep         action run by the second timer
   */
  static void scheduleAmtTimers(long noNewConnectionsDelayMs, long startInitStepDelayMs,
                                final Runnable onNoNewConnections, final Runnable onStartInitStep) {
    // Replace any timers still pending from an earlier submission.
    cancelAmtTimers();

    Timer noNewConnectionsTimer = new Timer();
    noNewConnectionsTimer.schedule(new TimerTask() {
      @Override
      public void run() {
        onNoNewConnections.run();
      }
    }, noNewConnectionsDelayMs);
    amtTimers.add(noNewConnectionsTimer);

    Timer startInitStepTimer = new Timer();
    startInitStepTimer.schedule(new TimerTask() {
      @Override
      public void run() {
        onStartInitStep.run();
      }
    }, startInitStepDelayMs);
    amtTimers.add(startInitStepTimer);
  }

  private void resetEngine(Experiment experiment) throws IOException, ScriptException {
    // When started, send a message to each Admin
    for (Admin admin : admins) {
      ObjectNode jsonOutput = Json.newObject();
      ObjectNode notify = Json.newObject();
      notify.put("ScriptEngineReloading", new Date().getTime());
      jsonOutput.put("notify", notify);
      admin.getOut().write(jsonOutput);
    }
    Logger.debug("ScriptEngine reload start");
    if (engine != null) {
      // Give experiment / framework code a chance to release resources before teardown, while
      // g / a / timers are still live (see onBeforeEngineReload in events.groovy). processScript
      // already swallows + logs any error, so a misbehaving hook can never abort the reload.
      processScript("_runBeforeEngineReloadHooks()", null, null);
      // just in case
      playerActions.turnAIOff();
      // clean up the graph
      processScript("g.empty()", null, null);
      // Reset the timers
      processScript("timers.cancel()", null, null);
      // Cancel any pending AMT lifecycle timers from a previous session so they don't
      // fire against the rebuilt engine or outlive it (MEMORY_LEAKS.md L6).
      cancelAmtTimers();
    }

    // Global events used to communicate via the groovy scripting
    eventBus.clear();
    eventBus.on("__send-event", new Closure(null) {
      public void doCall (String clientId, String eventName, Object ...data) {
        Logger.debug("client send " + clientId);
        Client client = clients.get(clientId);
        if (client == null) {
          Logger.error("Client with id, " + clientId + " has not connected yet");
          return;
        }
        client.send(eventName, data);
      }
    });
    eventBus.on("__broadcast-event", new Closure(null) {
      public void doCall (String clientId, String eventName, Object ...data) {
        Logger.debug("client broadcast " + clientId);
        for (Client client : clients.values()) {
          client.send(eventName, data);
        }
      }
    });

    engine = manager.getEngineByName("gremlin-groovy");
    // Groovy println goes to the context writer: record it in the admin Logs dialog as "script".
    engine.getContext().setWriter(new PrintWriter(LogCapture.scriptOutput(), true));
    engine.getBindings(ScriptContext.ENGINE_SCOPE).put("r", rand);
    engine.getBindings(ScriptContext.ENGINE_SCOPE).put("results", results);

    engine.getBindings(ScriptContext.ENGINE_SCOPE).put("eventTracker", eventTracker);
    engine.getBindings(ScriptContext.ENGINE_SCOPE).put("gameListener", gameListener);
    engine.getBindings(ScriptContext.ENGINE_SCOPE).put("events", eventBus);

    if (experiment != null) {
      engine.getBindings(ScriptContext.ENGINE_SCOPE).put("c", experiment.contentFetcher);
    }

    // Immutable experiment/instance info for the groovy DSL (see ExperimentContext). The groovy
    // group-id sequence consumes dataDir to persist a per-experiment counter, keeping group ids
    // unique across reloads and instances. dataDir is the per-experiment data directory; null when
    // there is no experiment, in which case the sequence runs in memory.
    File experimentDataDir = (experimentId != null)
        ? new File(Play.application().path(), "data/experiments/" + experimentId)
        : null;
    engine.getBindings(ScriptContext.ENGINE_SCOPE).put("experimentContext",
        new ExperimentContext(experimentId, instanceId, experimentDataDir));

    // Load the Groovy DSL scripts. ScriptLoader is the single source of truth for which
    // files load and in what order: the core scripts first, in dependency order, then every
    // other *.groovy file alphabetically, skipping *_test.groovy. Dropping a new script into
    // the groovy directory is enough to have it loaded -- no edit here required. A failure in
    // a non-core script is logged (naming the file) and skipped rather than aborting the boot.
    // Experimental scripts (ScriptLoader.EXPERIMENTAL_SCRIPTS) load only when the
    // breadboard.experimental flag is on, defaulting to off.
    boolean experimental = Play.application().configuration().getBoolean("breadboard.experimental", false);
    File groovyDir = new File(Play.application().path().toString(), "groovy");
    ScriptLoader.loadAll(engine, groovyDir, experimental);

    // get script object on which we want to implement the interface with
    Object a = engine.get("a");
    Invocable inv = (Invocable) engine;
    playerActions = inv.getInterface(a, PlayerActionsInterface.class);

    Object d = engine.get("d");
    instanceData = inv.getInterface(d, UserDataInterface.class);

    Object g = engine.get("g");
    graphInterface = inv.getInterface(g, BreadboardGraphInterface.class);

    if (graphChangedListener == null) {
      Logger.debug("graphChangedListener == null");
      Long clientUpdateRate = play.Play.application().configuration().getMilliseconds("breadboard.clientUpdateRate");
      if (clientUpdateRate == null || clientUpdateRate == 0) {
        Logger.debug("clientUpdateRate not found or 0, using event based updating");
        graphChangedListener = new EventGraphChangedListener((Graph) g);

      } else {
        Logger.debug("clientUpdateRate found, using polling");
        graphChangedListener = new IteratedBreadboardGraphChangedListener((Graph) g);
      }
    } else {
      Logger.debug("graphChangedListener != null");
      graphChangedListener.setGraph((Graph) g);
    }

    graphInterface.addListener(graphChangedListener);

    if (fileWatcher == null) {
      fileWatcher = new FileWatcher(admins);
    }

    gameListener.engine = engine;

    // When done, send a message to each Admin
    for (Admin admin : admins) {
      ObjectNode jsonOutput = Json.newObject();
      ObjectNode notify = Json.newObject();
      notify.put("ScriptEngineReloaded", new Date().getTime());
      jsonOutput.put("notify", notify);
      admin.getOut().write(jsonOutput);
    }
    this.disconnectClients();
    Logger.debug("ScriptEngine reload complete");
  }

  private void loadSteps(Experiment experiment, ThrottledWebSocketOut out) {
    for (Step step : experiment.getSteps()) {
      //should call RunStep?
      processScript(step.source + ";null;", out, step.name);
    }
  }

  private String makeUniqueClientId (String clientId) {
    return ScriptBoardSupport.makeUniqueClientId(this.experimentId, this.instanceId, clientId);
  }

  private void rebuildScriptBoard(Experiment experiment) throws IOException, ScriptException {
    //init();
    resetEngine(experiment);
  }

  public static void addAdmin(Admin admin) {
    admins.add(admin);
    graphChangedListener.addAdminListener(admin);
  }

  public static void addClient(String experimentIdString, String experimentInstanceIdString, String clientId, final WebSocket.In<JsonNode> in, final ThrottledWebSocketOut out) throws Exception {
    ensureKeepalive();
    try {
      Long experimentId = Long.parseLong(experimentIdString);
      Long experimentInstanceId = Long.parseLong(experimentInstanceIdString);

      Experiment experiment = Experiment.findById(experimentId);
      if (experiment == null) {
        Logger.debug("addClient: experiment == null");
        return;
      }

      ExperimentInstance experimentInstance = null;
      if (experimentInstanceId.equals(Experiment.TEST_INSTANCE_ID)) {
        experimentInstance = experiment.getTestInstance();
      } else {
        experimentInstance = ExperimentInstance.findById(experimentInstanceId);
      }
      if (experimentInstance == null) {
        Logger.debug("addClient: experimentInstance == null");
        return;
      }

      Client client = clients.get(clientId);

      if (client == null && experimentInstance.hasStarted) {
        Logger.debug("New client trying to join after game has already started.");
        return;
      }

      if (client == null) {
        // New client, let's create a new Client object
        client = new Client(clientId, experimentInstance, in, out);
        clients.put(clientId, client);
      } else {
        // Reconnecting: let's change the in / out so they continue to receive messages
        client.setIn(in);
        client.setOut(out);
      }

      watchClientClose(client, in, clientId);

      in.onMessage(new Callback<JsonNode>() {
        public void invoke(JsonNode event) {
          try {
            ObjectMapper mapper = new ObjectMapper();
            // TODO: is event.toString() the correct method here?
            Map<String, Object> jsonInput = mapper.readValue(event.toString(), Map.class);
            String action = jsonInput.get("action").toString();
            if (handleHeartbeat(action, clientId)) {
              // presence only; nothing else to do
            } else if (action.equals("LogIn")) {
              String clientId = jsonInput.get("clientId").toString();
              String referer = jsonInput.get("referer").toString();
              String connection = jsonInput.get("connection").toString();
              String accept = jsonInput.get("accept").toString();
              String acceptLanguage = jsonInput.get("acceptLanguage").toString();
              String acceptEncoding = jsonInput.get("acceptEncoding").toString();
              String userAgent = jsonInput.get("userAgent").toString();
              String host = jsonInput.get("host").toString();
              String ipAddress = jsonInput.get("ipAddress").toString();
              String requestURI = jsonInput.get("requestURI").toString();

              if (eventTracker != null) {
                LinkedHashMap<Object, Object> data = new LinkedHashMap<Object, Object>();
                data.put("clientId", clientId);
                data.put("referer", referer);
                data.put("connection", connection);
                data.put("acceptLanguage", acceptLanguage);
                data.put("acceptEncoding", acceptEncoding);
                data.put("userAgent", userAgent);
                data.put("host", host);
                data.put("ipAddress", ipAddress);
                data.put("requestURI", requestURI);
                eventTracker.track("clientLogIn", data);
              }
            } else if (action.equals("MakeChoice")) {
              String choiceUID = jsonInput.get("choiceUID").toString();
              String params = (jsonInput.containsKey("params")) ? jsonInput.get("params").toString() : null;
              makeChoice(choiceUID, params, out);
            } else if (action.equals("CustomEvent")) {
              // TODO: Is is possible for this to be emitted before the event has been registered? 
              //       I think it is and I think it will cause exceptions to be thrown...
              eventBus.emit("CustomEvent", jsonInput, new HashMap<String, String>() {{
                put("clientId", clientId);
            }});
            }
          } catch (java.io.IOException ignored) {
            Logger.debug("java.io.IOException");
          } catch (Exception e) {
            ScriptLoader.humanizeStackTrace(e);
            Logger.error("Error handling client message", e);
          }
        }
      });

      if (graphChangedListener != null) {
        graphChangedListener.addClientListener(client);
      }

      if (graphInterface != null) {
        if (!experimentInstance.hasStarted) {
          graphInterface.addPlayer(clientId);
        }
        Graph wholeGraph = (Graph) engine.get("g");
        Vertex clientVertex = wholeGraph.getVertex(clientId);
        if (clientVertex != null) {
          if (graphChangedListener instanceof EventGraphChangedListener) {
            client.updateGraph(clientVertex);
          }
        }
      }

      emitPresence(CLIENT_CONNECTED_EVENT, clientId);

      // Update the client's state
      ObjectNode jsonOutput = Json.newObject();
      jsonOutput.put("style", experimentInstance.experiment.getStyle());
      Logger.debug("addClient, " + clientId);
      out.write(jsonOutput);
    } catch (NumberFormatException nfe) {
      Logger.debug("addClient: NumberFormatException");
    }
  }

  public void onReceive(Object message) throws Exception {
    try {
      if (message instanceof Breadboard.BreadboardMessage) {
        Breadboard.BreadboardMessage breadboardMessage = (Breadboard.BreadboardMessage) message;
        if (breadboardMessage.user != null) {
          gameListener.user = breadboardMessage.user;
          gameListener.out = breadboardMessage.out;
        }
        if (message instanceof Breadboard.AddAdmin) {
          Breadboard.AddAdmin addAdmin = (Breadboard.AddAdmin) message;

          addAdmin(new Admin(addAdmin.user, addAdmin.scriptBoardController, addAdmin.out));
        } else if (message instanceof Breadboard.RunGame) {
          if (breadboardMessage.user != null) {
            // Run Game
            processScript("initStep.start()", breadboardMessage.out, null);
          }

        } else if (message instanceof Breadboard.HitCreated) {
          Breadboard.HitCreated hitCreated = (Breadboard.HitCreated) message;
          if (breadboardMessage.user != null) {
            Integer lifetimeInMs = hitCreated.lifetimeInSeconds * 1000;
            Integer tutorialTimeInMs = hitCreated.tutorialTime * 1000;
            Long timerTime = System.currentTimeMillis() + (lifetimeInMs + tutorialTimeInMs);
            // startAt will be used to add timer to clients for start of game
            processScript("startAt = " + timerTime, breadboardMessage.out, null);

            final ThrottledWebSocketOut breadboardOut = breadboardMessage.out;
            // Schedule the two AMT lifecycle timers via the tracked registry so they are
            // cancelled on reload / superseded on re-submit instead of leaking. Same delays
            // and actions as before: at lifetimeInMs no new connections are allowed; at
            // lifetimeInMs + tutorialTimeInMs initStep.start() is sent (MEMORY_LEAKS.md L6).
            scheduleAmtTimers(lifetimeInMs, lifetimeInMs + tutorialTimeInMs,
              new Runnable() {
                @Override
                public void run() {
                  gameListener.hasStarted();
                }
              },
              new Runnable() {
                @Override
                public void run() {
                  processScript("initStep.start()", breadboardOut, null);
                  Logger.debug("initStep.start()");
                }
              });
          }
        } else if (message instanceof Breadboard.SendScript) {
          Breadboard.SendScript sendScript = (Breadboard.SendScript) message;

          if (breadboardMessage.user != null) {
            // Save script in database
            breadboardMessage.user.currentScript = sendScript.script;
            breadboardMessage.user.update();

            // Process script
            processScript(sendScript.script, breadboardMessage.out, null);
          }

        } else if (message instanceof Breadboard.MakeChoice) {
          Breadboard.MakeChoice makeChoice = (Breadboard.MakeChoice) message;
          makeChoice(makeChoice.uid, makeChoice.params, breadboardMessage.out);
        } else if (message instanceof Breadboard.SendStep) {
          Breadboard.SendStep sendStep = (Breadboard.SendStep) message;

          if (breadboardMessage.user != null && breadboardMessage.user.selectedExperiment != null) {
            Logger.debug("SendStep: " + sendStep.id + ", " + sendStep.name + ", " + sendStep.source);
            // Now we only run the step
            Breadboard.instances.get(breadboardMessage.user.email).tell(new Breadboard.RunStep(breadboardMessage.user, sendStep.source, breadboardMessage.out), null);
          }
        } else if (message instanceof Breadboard.RunStep) {
          // TODO: Compile step here and make available to scripting engine
          Breadboard.RunStep runStep = (Breadboard.RunStep) message;
          processScript(runStep.source, breadboardMessage.out, null);
        } else if (message instanceof Breadboard.ChangeExperiment) {
          if (breadboardMessage.user != null) {
            rebuildScriptBoard(breadboardMessage.user.selectedExperiment);
            loadSteps(breadboardMessage.user.selectedExperiment, breadboardMessage.out);
            Breadboard.ChangeExperiment changeExperiment = (Breadboard.ChangeExperiment) message;

            //reset the instance
            if (breadboardMessage.user.experimentInstanceId != -1) {
              ExperimentInstance runningInstance = ExperimentInstance.findById(breadboardMessage.user.experimentInstanceId);
              if (runningInstance != null) {
                if (runningInstance.status == ExperimentInstance.Status.RUNNING && runningInstance.experiment.id.equals(changeExperiment.experiment.id)) {
                  eventTracker.setExperimentInstance(runningInstance);
                  gameListener.experimentInstance = runningInstance;
                  for (Data param : runningInstance.data) {
                    initParam(param, changeExperiment.experiment);
                  }
                }
              } else {
                Logger.error("runningInstance == null");
              }
            }
          }
        } else if (message instanceof Breadboard.DeleteExperiment) {
          Breadboard.DeleteExperiment deleteExperiment = (Breadboard.DeleteExperiment) message;

          Experiment toBeDeleteExperiment = deleteExperiment.user.getExperimentByName(deleteExperiment.experimentName);
          Logger.debug("DeleteExperiment: " + toBeDeleteExperiment.name);

          //also stops the game
          for (Parameter p : breadboardMessage.user.getExperiment().getParameters()) {
            Logger.debug("Key: " + p.name);
            if (engine.getBindings(ScriptContext.ENGINE_SCOPE).containsKey(p.name))
              engine.getBindings(ScriptContext.ENGINE_SCOPE).remove(p.name);
          }

          breadboardMessage.user.currentScript = "";
          processScript("g.empty()", breadboardMessage.out, null);

          if (toBeDeleteExperiment != null) {
            //needs to remove all the selectedExperiment and ownedExperiments which is this toBeDeleteExperiment
            List<User> users = User.find.all();

            boolean update;
            boolean updateManyToMany;
            for (User user : users) {
              if (user.email.equalsIgnoreCase(breadboardMessage.user.email)) {
                user = breadboardMessage.user;
                user.setExperimentInstanceId(-1L);
              }
              update = false;
              updateManyToMany = false;
              if (user.selectedExperiment != null && user.selectedExperiment.id == toBeDeleteExperiment.id) {
                update = true;
                user.setSelectedExperiment(null);
              }
              if (user.ownedExperiments.contains(toBeDeleteExperiment)) {
                updateManyToMany = true;
                user.ownedExperiments.remove(toBeDeleteExperiment);
              }
              if (update) {
                user.update();
              }
              if (updateManyToMany) {
                user.saveManyToManyAssociations("ownedExperiments");
              }
            }

            toBeDeleteExperiment.delete();
          }

          Breadboard.breadboardController.tell(new Breadboard.Update(breadboardMessage.user, breadboardMessage.out), null);
        } else if (message instanceof Breadboard.LaunchGame) {
          Breadboard.LaunchGame launchGame = (Breadboard.LaunchGame) message;

          if (breadboardMessage.user.selectedExperiment != null) {
            rebuildScriptBoard(breadboardMessage.user.selectedExperiment);
            ExperimentInstance instance = startGame(launchGame.name, breadboardMessage.user.experimentInstanceId, launchGame.parameters,
                breadboardMessage.user.selectedExperiment, breadboardMessage.user);

            instanceData.addPropertyChangeListener(new UserDataChangeListener(instance));

            eventTracker.enable();
            eventTracker.setExperimentInstance(instance);
            gameListener.experimentInstance = instance;
            gameListener.start();

            // Re-run the Steps
            for (Step step : instance.experiment.getSteps())
              Breadboard.instances.get(breadboardMessage.user.email).tell(new Breadboard.RunStep(breadboardMessage.user, step.source, breadboardMessage.out), null);

          } // END if (breadboardMessage.user.selectedExperiment != null)
          // Update User JSON
          Breadboard.breadboardController.tell(new Breadboard.Update(breadboardMessage.user, breadboardMessage.out), null);

        } // END else if(message instanceof Breadboard.LaunchGame)
        else if (message instanceof Breadboard.SelectInstance) {
          Breadboard.SelectInstance selectInstance = (Breadboard.SelectInstance) message;
          rebuildScriptBoard(breadboardMessage.user.selectedExperiment);
          loadSteps(breadboardMessage.user.selectedExperiment, selectInstance.out);
          breadboardMessage.user.setExperimentInstanceId(selectInstance.id);
          breadboardMessage.user.update();

          gameListener.stop();
          ExperimentInstance instance = ExperimentInstance.findById(selectInstance.id);
          if (instance.status.isRunnable()) {
            List<Data> parameters = instance.data;
            for (Data param : parameters) {
              initParam(param, breadboardMessage.user.selectedExperiment);
            } // END for (Data param : parameters)

            eventTracker.enable();
            eventTracker.setExperimentInstance(instance);
            gameListener.experimentInstance = instance;
            gameListener.start();

            instanceData.addPropertyChangeListener(new UserDataChangeListener(instance));

            //don't know why... ebean bug? if don't do this, the instances in the selectedExperiment doesn't get updated
            //which is causing the launch button still shows up (because the status isn't updated) instead of the stop button for the instance
            breadboardMessage.user.selectedExperiment = Experiment.findById(breadboardMessage.user.selectedExperiment.id);
          }
          Breadboard.breadboardController.tell(new Breadboard.Update(breadboardMessage.user, breadboardMessage.out), null);
        } // END else if(message instanceof Breadboard.SelectInstance)
        else if (message instanceof Breadboard.StopGame) {
          Breadboard.StopGame stopGame = (Breadboard.StopGame) message;

          ExperimentInstance instance = ExperimentInstance.findById(stopGame.id);
          if (gameListener.experimentInstance != null && gameListener.experimentInstance.equals(instance)) {
            for (Parameter p : breadboardMessage.user.getExperiment().getParameters()) {
              //Logger.debug("Key: " + p.name);
              if (engine.getBindings(ScriptContext.ENGINE_SCOPE).containsKey(p.name))
                engine.getBindings(ScriptContext.ENGINE_SCOPE).remove(p.name);
            }

            if (gameListener.experimentInstance == null) {
              Logger.debug("gameListener.experimentInstance == null");
              gameListener.experimentInstance = ExperimentInstance.findById(breadboardMessage.user.experimentInstanceId);
            }

            if (gameListener.experimentInstance.status.isRunnable()) {
              Logger.debug("gameListener.experimentInstance.status.isRunnable()");
              gameListener.stop();
            }

          } else {
            if (instance.status.isRunnable()) {
              instance.stop();
            }
          }
          breadboardMessage.user.setExperimentInstanceId(-1L);
          breadboardMessage.user.update();
          // Update User JSON
          Breadboard.breadboardController.tell(new Breadboard.Update(breadboardMessage.user, breadboardMessage.out), null);
        } // END else if(message instanceof Breadboard.StopGame)
        else if (message instanceof Breadboard.RunOnJoinStep) {
          Breadboard.RunOnJoinStep runOnJoinStep = (Breadboard.RunOnJoinStep) message;
          runOnJoinStep.user.refresh();
          //the script engine was throwing exception for ArbesmanRand because of missing onJoinStep
          if (runOnJoinStep.user.selectedExperiment != null && runOnJoinStep.user.selectedExperiment.hasOnJoinStep()) {
            Vertex player = runOnJoinStep.vertex;
            String script = "onJoinStep.start(\"" + player.getId().toString() + "\")";
            processScript(script, runOnJoinStep.out, null);
          }

        } // END else if(message instanceof Breadboard.RunOnJoinStep)
        else if (message instanceof Breadboard.RunOnLeaveStep) {
          Breadboard.RunOnLeaveStep runOnLeaveStep = (Breadboard.RunOnLeaveStep) message;
          runOnLeaveStep.user.refresh();
          //the script engine was throwing exception for ArbesmanRand because of missing runOnLeaveStep
          if (runOnLeaveStep.user.selectedExperiment != null && runOnLeaveStep.user.selectedExperiment.hasOnLeaveStep()) {
            Vertex player = runOnLeaveStep.vertex;
            if (engine.get("onLeaveStep.start()") != null) {
              processScript("onLeaveStep.start(\"" + player.getId().toString() + "\")", runOnLeaveStep.out, null);
            }
          }

        } // END else if(message instanceof Breadboard.RunOnLeaveStep)
        else if (message instanceof Breadboard.Refresh) {
          Logger.debug("Breadboard.Refresh");

          //need to refresh the listeners
          for (Admin admin : admins) {
            admin.setOut(breadboardMessage.out);
          }

          //ObjectNode jsonOutput = Json.newObject();
          Graph wholeGraph = (Graph) engine.get("g");

          for (Admin admin : admins) {
            for (Vertex v : wholeGraph.getVertices()) {
              admin.vertexAdded(v, false);
            }
            for (Edge e : wholeGraph.getEdges()) {
              admin.edgeAdded(e);
            }
          }
          //breadboardMessage.out.write(jsonOutput);
        } else if (message instanceof Breadboard.GameFinish) {
          Breadboard.instances.get(breadboardMessage.user.email).tell(new Breadboard.ReloadEngine(breadboardMessage.user, breadboardMessage.out), null);
          Breadboard.breadboardController.tell(new Breadboard.Update(breadboardMessage.user, breadboardMessage.out), null);
        } else if (message instanceof Breadboard.ReloadEngine) {
          Experiment selectedExperiment = breadboardMessage.user.getExperiment();
          rebuildScriptBoard(selectedExperiment);
          loadSteps(selectedExperiment, breadboardMessage.out);
          Breadboard.ReloadEngine reloadEngine = (Breadboard.ReloadEngine) message;
          if (reloadEngine.user.experimentInstanceId != -1) {
            ExperimentInstance ei = ExperimentInstance.findById(reloadEngine.user.experimentInstanceId);
            if (ei != null) {
              eventTracker.enable();
              eventTracker.setExperimentInstance(ei);
              for (Data d : ei.data) {
                initParam(d, selectedExperiment);
              }
            }
          }
        }
      }
    } catch (Exception e) {
      ScriptLoader.humanizeStackTrace(e);
      Logger.error("Unhandled error in ScriptBoard.onReceive", e);
    }
  }

  private ExperimentInstance startGame(String gameName, long currentExperimentInstanceId, LinkedHashMap parameters, Experiment selectedExperiment, User user) {
    ExperimentInstance instance = new ExperimentInstance(gameName, selectedExperiment);
    instance.hasStarted = false;
    instance.status = ExperimentInstance.Status.STOPPED;

    if (currentExperimentInstanceId != -1) {
      ExperimentInstance runningInstance = ExperimentInstance.findById(currentExperimentInstanceId);
      if (runningInstance != null && runningInstance.status.isRunnable()) {
        runningInstance.status = ExperimentInstance.Status.STOPPED;
        runningInstance.update();
      }
    }

    initAllParam(parameters, selectedExperiment, instance);

    selectedExperiment.instances.add(instance);
    selectedExperiment.save();

    user.setExperimentInstanceId(instance.id);
    user.update();

    return instance;
  }

  private void initAllParam(Map params, Experiment experiment, ExperimentInstance instance) {

    Iterator it = params.keySet().iterator();
    while (it.hasNext()) {
      Object key = it.next();
      // Add the initial parameters to the data of the ExperimentInstance
      Data data = new Data();
      data.name = key.toString();
      data.value = params.get(key).toString();
      if (instance != null) {
        instance.data.add(data);
      }

      initParam(data, experiment);
    } // END while(it.hasNext())
  }

  private void initParam(Data param, Experiment experiment) {
    String key = param.name;
    Logger.debug("initParam: " + key);
    Parameter parameter = experiment == null ? null : experiment.getParameterByName(key);
    String type = parameter == null ? null : parameter.type;

    // Coercion logic lives in ScriptBoardSupport.coerceParam so it can be unit-tested
    // without the engine/DB. A null result means "leave the binding unset" -- which for
    // Integer/Decimal indicates a parse failure worth logging (as the original did).
    Object coerced = ScriptBoardSupport.coerceParam(type, param.value);
    if (coerced != null) {
      engine.getBindings(ScriptContext.ENGINE_SCOPE).put(key, coerced);
    } else if ("Integer".equals(type) || "Decimal".equals(type)) {
      Logger.error("Breadboard.LaunchGame: Caught NumberFormatException parsing string as "
          + type + ": " + param.value);
    }
  }

  private static void makeChoice(String uid, String params, ThrottledWebSocketOut out) {
    try {
      playerActions.choose(uid, params);
    } catch (Exception e) {
      ScriptLoader.humanizeStackTrace(e);
      Logger.error("Failed to make choice " + uid + ": " + ScriptBoardSupport.describeError(e), e);
    }
    out.write(Json.newObject());
  }

  /**
   * Evaluates {@code script} in the shared engine. Results and errors go to the server log (the
   * admin Logs dialog), not back over {@code out}; a non-null {@code out} only marks the run as
   * admin-initiated, so its result is logged. Engine-internal runs pass null and log only errors.
   */
  public static void processScript(String script, ThrottledWebSocketOut out, String scriptName) {
    boolean named = scriptName != null;
    if (scriptName == null) scriptName = "Unnamed Script";

    //TODO: better way to handle this?
    boolean initStep = false;
    synchronized (ScriptBoard.class) {
      if (script.contains("initStep.start()")) {
        if (engine.get("initStep.start()") != null) {
          Logger.warn("The initStep has started already.");
          return;
        }
        engine.put("initStep.start()", true);
        initStep = true;
      }
    }
    try {
      Object outputObject = engine.eval(script);
      if (out != null) {
        String result = null;
        if (outputObject instanceof GremlinGroovyPipeline) {
          // Iterate fully, as before, so side-effecting pipelines still run to completion.
          result = StringUtils.join(((GremlinGroovyPipeline) outputObject).toList(), "\n==>");
        } else if (outputObject != null) {
          result = outputObject.toString();
        }
        scriptLogger.info(ScriptBoardSupport.describeScriptRun(named ? scriptName : null, script, result));
      }
    } catch (CompilationFailedException cfe) {
      // Translate Groovy's opaque "Script<N>.groovy" names back to real file names in both the
      // logged stack trace and the message (see ScriptLoader.humanize*).
      ScriptLoader.humanizeStackTrace(cfe);
      Logger.error("Unable to compile " + scriptName + ": " + ScriptBoardSupport.describeError(cfe), cfe);
      if (initStep) {
        engine.put("initStep.start()", null);
      }
    } catch (ScriptException se) {
      ScriptLoader.humanizeStackTrace(se);
      Logger.error("Script error in " + scriptName + ": " + ScriptBoardSupport.describeError(se), se);
      if (initStep) {
        engine.put("initStep.start()", null);
      }
    } catch (Exception e) {
      ScriptLoader.humanizeStackTrace(e);
      Logger.error("Failed to process " + scriptName + ": " + ScriptBoardSupport.describeError(e), e);
      if (initStep) {
        engine.put("initStep.start()", null);
      }
    }
  }

  private class UserDataChangeListener implements PropertyChangeListener {

    private ExperimentInstance experimentInstance;

    private UserDataChangeListener(ExperimentInstance experimentInstance) {
      this.experimentInstance = experimentInstance;
    }

    @Override
    public void propertyChange(PropertyChangeEvent evt) {
      List<Data> dataList = experimentInstance.data;
      Data foundData = null;
      if (evt.getPropertyName() != null) {
        foundData = findDataByName(evt.getPropertyName());
      }
      if (evt instanceof ObservableMap.PropertyAddedEvent) {
        Data newData = foundData == null ? new Data() : foundData;
        newData.name = evt.getPropertyName();
        newData.value = evt.getNewValue().toString();
        newData.experimentInstance = experimentInstance;
        if (foundData == null) {
          dataList.add(newData);
          experimentInstance.save();
        } else {
          newData.save();
        }
        initParam(newData, null);

      } else if (evt instanceof ObservableMap.PropertyClearedEvent) {
        List<Parameter> parameters = experimentInstance.experiment.getParameters();
        List<String> parameterNames = new ArrayList<String>();
        for (Parameter parameter : parameters) {
          parameterNames.add(parameter.name);
        }
        Iterator<Data> dataIterator = dataList.iterator();
        while (dataIterator.hasNext()) {
          Data d = dataIterator.next();
          //make sure not removing the parameters
          if (!parameterNames.contains(d.name)) {
            dataIterator.remove();
            engine.getBindings(ScriptContext.ENGINE_SCOPE).remove(d.name);
          }
        }
        experimentInstance.save();

      } else if (evt instanceof ObservableMap.PropertyRemovedEvent) {
        if (foundData != null) {
          dataList.remove(foundData);
          engine.getBindings(ScriptContext.ENGINE_SCOPE).remove(foundData.name);
        }
        experimentInstance.save();
      } else if (evt instanceof ObservableMap.PropertyUpdatedEvent) {
        if (foundData != null) {
          foundData.value = evt.getNewValue().toString();
        }
        foundData.save();
        initParam(foundData, null);
      }
    }

    private Data findDataByName(String name) {
      List<Data> dataList = experimentInstance.data;
      for (Data d : dataList) {
        //this should be case-sensitive
        if (d.name.equals(name)) {
          return d;
        }
      }
      return null;
    }
  }
}
