package ai.togohq

import ai.togohq.core.AppLifecycle
import ai.togohq.core.Engine
import ai.togohq.core.EngineOptions
import ai.togohq.core.ExperimentStore
import ai.togohq.core.FileExperimentStore
import ai.togohq.core.FileIdentityStore
import ai.togohq.core.FileQueueStore
import ai.togohq.core.HttpTransport
import ai.togohq.core.IdentityStore
import ai.togohq.core.Logger
import ai.togohq.core.MemoryExperimentStore
import ai.togohq.core.QueueStore
import ai.togohq.core.SDK_NAME
import ai.togohq.core.SdkIdentity
import ai.togohq.core.SerialExecutor
import ai.togohq.core.TogoExecutor
import ai.togohq.core.Transport
import ai.togohq.core.Wire
import ai.togohq.core.WriteKeys
import ai.togohq.core.randomId
import ai.togohq.core.toProps
import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File

/**
 * The Togo AI Android SDK: the same surface as the web, server and iOS SDKs.
 *
 * ```kotlin
 * class App : Application() {
 *   override fun onCreate() {
 *     super.onCreate()
 *     Togo.setup(this, TogoConfig.Builder(if (BuildConfig.DEBUG) "togo_pkt_…" else "togo_pkl_…").build())
 *   }
 * }
 * Togo.track("plan_selected", mapOf("plan_id" to "pro"))
 * ```
 *
 * **Every method can be called from any thread and never blocks on the
 * network.** Calls are queued, in order, onto one thread that owns the SDK's
 * state; the getters wait only for the calls made before them. No method
 * throws: a refusal is a `[togo]` log line and an `onError` call.
 */
public object Togo {
  private val lock = Any()
  private var engine: Engine? = null
  private var executor: SerialExecutor? = null
  private var callbacks: SerialExecutor? = null
  private var warnedNotSetUp = false
  /** `setup()` ran in a process that is not the app's main one: every call is a no-op, silently. */
  private var inert = false
  /**
   * The consent the SDK's thread will hold when it runs the call enqueued
   * next: set by `setup()` and `setConsent()`, and read by every call that
   * sends an event, so a call under `denied` returns no id without waiting
   * for that thread. Read or written only together with the enqueue, under
   * [consentLock]: otherwise a `setConsent()` on another thread could land
   * between the read and the enqueue, and the event would be sent under an
   * id that was never returned. Device consent is never stored, so these two
   * calls are its only sources.
   */
  private var callerConsent = TogoConsent.NOT_REQUIRED
  private val consentLock = Any()
  /** A test's way into the moment between reading [callerConsent] and the enqueue, which the lock must cover. */
  internal var betweenReadAndEnqueue: (() -> Unit)? = null
  /** A test's way into the moment between the enqueue and the caller-side change beside it, which the lock must cover too. */
  internal var betweenEnqueueAndBeside: (() -> Unit)? = null
  internal var log: Logger = Logger { message -> Log.i("togo", "[togo] $message") }

  /**
   * Configure the SDK, once, in `Application.onCreate()` — before a consent
   * decision exists if need be (`consent(TogoConsent.PENDING)`). Stores nothing
   * and sends nothing until consent permits, and never starts a session:
   * `onCreate()` runs for a broadcast or a job as often as for a person. In any
   * process but the app's main one it does nothing, and says so once.
   */
  @JvmStatic
  public fun setup(context: Context?, config: TogoConfig?) {
    // Every parameter on this object is nullable on purpose: a Java caller can
    // pass null, and a non-null Kotlin parameter would throw a
    // NullPointerException on the caller's thread — a crash, where the promise
    // is that no call throws. Each null is refused the way an empty value is.
    if (context == null || config == null) {
      log.log("Togo.setup() was given a null ${if (context == null) "context" else "config"} and did nothing.")
      return
    }
    setup(context, config, Processes.currentName()) { executor -> Environment.device(context, executor) }
  }

  /**
   * Send an event. The name is stored as given and becomes queryable by its registry key.
   *
   * Returns the event's id, for `verify_tracking`, or `null` before [setup] and
   * for a refused name. The id comes back at once, before the event is queued,
   * so with a rejected key it names an event that is never sent. While consent
   * is denied it returns `null`: nothing is sent.
   */
  @JvmStatic
  @JvmOverloads
  public fun track(eventName: String?, properties: Map<String, Any?>? = null): String? {
    val copy = properties?.let { HashMap(it) }
    // A null name is refused as an empty one: event_name_empty, through onError.
    val name = eventName ?: ""
    // Minted here: waiting for the SDK's thread would put its disk writes on the caller's.
    val eventId = randomId()
    val (engine, consent) = sending { it.track(name, copy, eventId) }
    return if (engine == null || engine.refusesName(name) || consent == TogoConsent.DENIED) null else eventId
  }

  /** The signed-in user: your account id — preferably not an email address, which changes and rides on every event. A different id first does what [reset] does. Returns the id of the `$identify` event as [track] does, or `null` for the same id again or while consent is denied. */
  @JvmStatic
  public fun identify(userId: String?): String? {
    // A null id is refused as an empty one: user_id_invalid, and nothing changes.
    val id = userId ?: ""
    val eventId = randomId()
    var sends = false
    // The signed-in user is noted in the step that enqueues, so a withdrawal on
    // another thread clears it after this call or before it, never between; and
    // under `denied` as well, as the engine notes it.
    val (engine, consent) = enqueue(null, { it.identify(id, eventId) }) { engine ->
      sends = !engine.refusesUserId(id) && engine.signedInUser.identify(id)
    }
    return if (engine == null || !sends || consent == TogoConsent.DENIED) null else eventId
  }

  /** Update the person's profile: `email` and `name` are Togo's typed fields; `set` takes your own keys. Returns the update's event id as [track] does, or `null` for an empty update or while consent is denied. When every property is refused (`onError` says why), the id names an event never sent. */
  @JvmStatic
  @JvmOverloads
  public fun setPersonProperties(set: Map<String, Any?>? = null, email: String? = null, name: String? = null): String? {
    val copy = set?.let { HashMap(it) }
    val eventId = randomId()
    val (engine, consent) = sending { it.setPersonProperties(email = email, name = name, set = copy, eventId = eventId) }
    val empty = set.isNullOrEmpty() && email == null && name == null
    return if (engine == null || empty || consent == TogoConsent.DENIED) null else eventId
  }

  /** The whole profile update, with `setOnce`, `unset` and removals. */
  @JvmStatic
  public fun setPersonProperties(update: TogoPersonProperties?): String? {
    if (update == null) {
      log.log("Togo.setPersonProperties() was given null and sent nothing.")
      return null
    }
    val eventId = randomId()
    val (engine, consent) = sending {
      it.setPersonProperties(
        email = update.email, name = update.name, set = update.set, setOnce = update.setOnce,
        unset = update.unset, removeEmail = update.removeEmail, removeName = update.removeName, eventId = eventId,
      )
    }
    return if (engine == null || update.isEmpty || consent == TogoConsent.DENIED) null else eventId
  }

  // The same calls as they were before they returned an id. A library compiled
  // against an older version calls these, and would crash if they were gone.

  @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
  @JvmStatic
  @JvmOverloads
  public fun track(eventName: String?, properties: Map<String, Any?>? = null) {
    track(eventName, properties)
  }

  @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
  @JvmStatic
  public fun identify(userId: String?) {
    identify(userId)
  }

  @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
  @JvmStatic
  @JvmOverloads
  public fun setPersonProperties(set: Map<String, Any?>? = null, email: String? = null, name: String? = null) {
    setPersonProperties(set, email, name)
  }

  @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
  @JvmStatic
  public fun setPersonProperties(update: TogoPersonProperties?) {
    setPersonProperties(update)
  }

  /**
   * Which variant of an experiment this device gets:
   *
   * ```kotlin
   * Togo.getExperiment("checkout_redesign") { result ->
   *   if (result.variant == "new") showNewCheckout() else showCheckout()
   * }
   * ```
   *
   * A participant's first answer records `$experiment_entered` — once per
   * person per experiment, across launches — and later events carry the
   * variant; there is no separate logging call. **A stored answer comes back
   * at once, offline included**, and is refreshed in the background when old;
   * with none stored it asks the network, for at most 800 ms. A `null` variant
   * means run your default path: before the first answer with no network, with
   * consent pending or denied, or with the app in the background. `callback`
   * runs on the main thread.
   */
  @JvmStatic
  public fun getExperiment(name: String?, callback: ExperimentCallback?) {
    if (callback == null) {
      log.log("Togo.getExperiment() was given no callback and did nothing.")
      return
    }
    val main = Handler(Looper.getMainLooper())
    val deliver = { result: TogoExperiment -> main.post { callback.onResult(result) }; Unit }
    val (engine, executor) = synchronized(lock) { engine to executor }
    // A null name is a name the server cannot hold: not_found, as an empty one.
    if (engine == null || executor == null) return deliver(TogoExperiment.unavailable(name ?: ""))
    executor.execute { engine.getExperiment(name ?: "", deliver) }
  }

  /**
   * The answer this device has stored for `name`, now, with no network: for
   * choosing the first screen before anything could arrive. `null` when there
   * is none — run your default path. Records the exposure as [getExperiment]
   * does, so the answer you branch on is the one counted.
   */
  @JvmStatic
  public fun cachedExperiment(name: String?): TogoExperiment? = read(null) { it.cachedExperiment(name ?: "") }

  /** Call at logout. A new anonymous visitor and a new session on this device; the device id stays. */
  @JvmStatic
  public fun reset() {
    enqueue(null, { it.reset() }) { it.signedInUser.clear() }
  }

  /** Idempotent, callable at any time. GRANTED after PENDING sends what was held; DENIED deletes what is stored. */
  @JvmStatic
  public fun setConsent(consent: TogoConsent?) {
    if (consent == null) {
      log.log("Togo.setConsent() was given null and changed nothing.")
      return
    }
    // Withdrawal forgets the signed-in user, in the step that enqueues it.
    enqueue(consent, { it.setConsent(consent) }) { engine ->
      if (consent == TogoConsent.DENIED) engine.signedInUser.clear()
    }
  }

  @JvmStatic
  public fun getConsent(): TogoConsent = read(TogoConsent.NOT_REQUIRED) { it.consent }

  /** Read-only, never mints: `null` before the first event consent permits. */
  @JvmStatic
  public fun getAnonymousId(): String? = read(null) { it.anonymousId }

  @JvmStatic
  public fun getDeviceId(): String? = read(null) { it.deviceId }

  /** Read-only, never mints: `null` when there is no session. */
  @JvmStatic
  public fun getSessionId(): String? = read(null) { it.sessionId }

  /**
   * Send what is queued now. `callback` runs after the attempt, on the SDK's
   * callback thread, so it may call any `Togo` method; a failure stays queued
   * and is retried.
   */
  @JvmStatic
  @JvmOverloads
  public fun flush(callback: FlushCallback? = null) {
    val (engine, executor, callbacks) = synchronized(lock) { Triple(engine, executor, callbacks) }
    if (engine == null || executor == null || callbacks == null) {
      callback?.onComplete()
      return
    }
    val done: (() -> Unit)? = callback?.let { { callbacks.execute { it.onComplete() } } }
    executor.execute { engine.flush(done) }
  }

  // Below: the device, and what a test replaces.

  /**
   * What the client stores to and sends through, and what tells it about the
   * app. A test of the rest of the surface passes memory stores, a fake network
   * and no lifecycle.
   */
  internal class Environment(
    val identity: IdentityStore,
    val queue: QueueStore,
    val transport: Transport,
    /** The stored experiment answers, `experiments.json` beside the identity file. */
    val experiments: ExperimentStore = MemoryExperimentStore(),
    /** When the package was installed: the input of the install rule. */
    val firstInstallMs: Long? = null,
    /**
     * Starts what sends the app's lifecycle into [Signals]: the activity
     * callbacks and the unlock receiver. Called once, AFTER `setup()` has
     * released its lock, since it may signal at once. `null` sends no
     * lifecycle event at all, and every event may open a session.
     */
    val observe: ((Signals) -> Unit)? = null,
  ) {
    companion object {
      /**
       * Two files in `noBackupFilesDir`, which Auto Backup never copies whatever
       * the app's backup rules say, so neither follows a backup onto other
       * hardware: the identity and the queue. While the device is locked after
       * a reboot neither is read, and nothing is minted.
       */
      fun device(context: Context, executor: TogoExecutor, transport: Transport = HttpTransport()): Environment {
        val app = context.applicationContext ?: context
        val directory = File(app.noBackupFilesDir, "togo")
        val unlock = UnlockWatcher(app)
        return Environment(
          FileIdentityStore(File(directory, "identity.json"), executor, { UnlockWatcher.userUnlocked(app) }, log),
          FileQueueStore(File(directory, "queue.jsonl")),
          transport,
          FileExperimentStore(File(directory, "experiments.json")),
          Platform.firstInstallMs(app),
          observe = { signals ->
            val application = app as? Application
            if (application == null) {
              log.log("Togo.setup() was given a context with no Application, so no lifecycle event is sent.")
            } else {
              val callbacks = ActivityCallbacks(MainThreadScheduler(), signals, unlock) { log.log(it) }
              application.registerActivityLifecycleCallbacks(callbacks)
              // An activity already in front is seen by no callback. Off the
              // main thread — a Solar2D game's setup, on its engine thread —
              // ask now, so the first event after setup() has its session.
              // On it, ask after what the main thread has queued: in
              // Application.onCreate() the launch's activity starts there,
              // is counted, and nothing is seeded, as before.
              val seed = { callbacks.seedIfInFront { Processes.inFront(application) } }
              if (Looper.myLooper() == Looper.getMainLooper()) Handler(Looper.getMainLooper()).post { seed() } else seed()
            }
            unlock.start(signals.unlocked)
          },
        )
      }
    }
  }

  /** A test's setup: its environment, in the main process. */
  internal fun setup(context: Context, config: TogoConfig, environment: Environment) =
    setup(context, config, Processes.mainName(context)) { environment }

  internal fun setup(context: Context, config: TogoConfig, processName: String?, environment: (TogoExecutor) -> Environment) {
    var start: (() -> Unit)? = null
    synchronized(lock) {
      start = configure(context, config, processName, environment)
    }
    // Outside the lock: what starts the lifecycle may signal at once, and a
    // signal — or a callback it reaches — takes this lock. The iOS SDK's first
    // launch hung on exactly this.
    start?.invoke()
  }

  /** Everything `setup()` does under the lock. Returns what starts the lifecycle's signals, when there is one. */
  private fun configure(
    context: Context,
    config: TogoConfig,
    processName: String?,
    makeEnvironment: (TogoExecutor) -> Environment,
  ): (() -> Unit)? {
    if (engine != null || inert) {
      log.log("Togo.setup() was called again and ignored: the first configuration stands.")
      return null
    }
    if (!Processes.isMain(context, processName)) {
      inert = true
      log.log(
        "Togo.setup() ran in the process \"$processName\", not the app's main process " +
          "(\"${Processes.mainName(context)}\"); the SDK does nothing in this process. Two processes would " +
          "write one identity file and one queue, so only the main process sends events.",
      )
      return null
    }
    val app = context.applicationContext ?: context
    val executor = SerialExecutor("togo")
    val environment = makeEnvironment(executor)
    val callbacks = SerialExecutor("togo-callbacks")
    val log = log
    val onError = config.onError
    val options = EngineOptions(
      writeKey = config.writeKey,
      endpoint = config.endpoint,
      sessionTimeoutSeconds = config.sessionTimeoutSeconds.toDouble(),
      consent = config.consent,
      consentBufferMaxEvents = config.consentBufferMaxEvents,
      defaultProperties = toProps(config.defaultProperties) { key, _ ->
        log.log("defaultProperties \"$key\" was not used: a key is a string, and a value a string, a number, a boolean or null.")
      },
      app = Platform.app(app, config.appVersion, config.appBuild),
      device = Platform.device(app),
      timezone = Platform.timezone(),
      onError = onError?.let { listener -> { error: TogoError -> listener.onError(error) } },
      sdk = sdkIdentity(config),
      firstInstallMs = environment.firstInstallMs,
      assignEndpoint = config.assignEndpoint,
      experiments = config.experiments,
    )
    val problem = WriteKeys.problem(config.writeKey)
    val lifecycle = environment.observe?.let { AppLifecycle() }
    val created = executor.await {
      Engine(
        options, environment.identity, queueStore = environment.queue, experimentStore = environment.experiments,
        transport = environment.transport,
        executor = executor, callbacks = callbacks, clock = AndroidClock, log = log,
        humanPresent = if (lifecycle == null) ({ true }) else ({ lifecycle.isForeground }),
      ).also { engine ->
        // A malformed key is a typo or an unsubstituted build setting: the
        // client is inert with one error that says why, never a crash.
        if (problem != null) engine.disable(problem, TogoErrorCode.WRITE_KEY_INVALID)
        // The launch: its install or update decision, and no session.
        lifecycle?.launched(engine)
        // With no lifecycle there is no `$app_opened` to fetch at: fetch now.
        if (lifecycle == null) engine.preloadExperiments(config.experiments)
      }
    }
    synchronized(consentLock) { callerConsent = config.consent }
    engine = created
    this.executor = executor
    this.callbacks = callbacks
    val observe = environment.observe ?: return null
    val signals = Signals(
      foreground = { executor.execute { lifecycle?.foregrounded() } },
      background = { executor.execute { lifecycle?.backgrounded() } },
      unlocked = { executor.execute { created.identityBecameAvailable() } },
    )
    return { observe(signals) }
  }

  /**
   * The `sdk` events name: a wrapper's own when `TogoWrapper.set()` gave one the
   * server reads, else this SDK's. A refused one is said once and costs nothing.
   */
  private fun sdkIdentity(config: TogoConfig): SdkIdentity {
    val name = config.wrapperName ?: return SdkIdentity.NATIVE
    return SdkIdentity.wrapper(name, config.wrapperVersion ?: "") ?: run {
      log.log(
        "Togo.setup() was given a wrapper name or version the server would not read (a name is " +
          "one of ${Wire.wrapperSdkNames.joinToString(", ")}; a version is 1 to " +
          "${Wire.maxSdkVersionLength} characters with no spaces), so events name $SDK_NAME instead.",
      )
      SdkIdentity.NATIVE
    }
  }

  /** Run `work` on the SDK's thread, in call order. Before `setup()` the call is dropped with one log line. */
  private fun client(work: (Engine) -> Unit): Engine? = enqueue(null, work).first

  /** [client] for a call that sends an event: also the consent the SDK's thread will hold when it runs `work`. */
  private fun sending(work: (Engine) -> Unit): Pair<Engine?, TogoConsent> = enqueue(null, work)

  /**
   * Enqueue `work` and return the consent the SDK's thread will hold when it
   * runs it, in one locked step: `next` — `setConsent()`'s — becomes that
   * consent, and `beside` runs in the same step, for the caller-side state
   * that must change in call order with the queue (the signed-in user).
   */
  private fun enqueue(
    next: TogoConsent?,
    work: (Engine) -> Unit,
    beside: ((Engine) -> Unit)? = null,
  ): Pair<Engine?, TogoConsent> {
    var warn = false
    val (engine, executor) = synchronized(lock) {
      if (engine == null && !inert && !warnedNotSetUp) {
        warnedNotSetUp = true
        warn = true
      }
      engine to executor
    }
    if (warn) log.log("a call was made before Togo.setup() and was dropped. Call setup() first.")
    if (engine == null || executor == null) return null to TogoConsent.NOT_REQUIRED
    // Never waits: the executor only queues `work`, so no call blocks here on I/O.
    val consent = synchronized(consentLock) {
      if (next != null) callerConsent = next
      val seen = callerConsent
      betweenReadAndEnqueue?.invoke()
      executor.execute { work(engine) }
      if (beside != null) betweenEnqueueAndBeside?.invoke()
      beside?.invoke(engine)
      seen
    }
    return engine to consent
  }

  /**
   * A getter: waits for the calls queued before it, never for the network.
   * Already on the SDK's thread — an `onError` an app routed back onto it — it
   * reads directly, since waiting on its own thread would never return.
   */
  private fun <T> read(fallback: T, value: (Engine) -> T): T {
    val (engine, executor) = synchronized(lock) { engine to executor }
    if (engine == null || executor == null) return fallback
    if (executor.isCurrent) return value(engine)
    return executor.await { value(engine) }
  }

  /** Forget the configured client, so the next test can set up its own. */
  internal fun resetForTest() {
    synchronized(lock) {
      engine = null
      executor = null
      callbacks = null
      warnedNotSetUp = false
      inert = false
    }
    synchronized(consentLock) { callerConsent = TogoConsent.NOT_REQUIRED }
    betweenReadAndEnqueue = null
    betweenEnqueueAndBeside = null
  }
}
