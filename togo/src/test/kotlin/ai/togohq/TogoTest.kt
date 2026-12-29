package ai.togohq

import ai.togohq.core.JsonValue
import ai.togohq.core.Logger
import ai.togohq.core.MemoryIdentityStore
import ai.togohq.core.MemoryQueueStore
import ai.togohq.core.Transport
import ai.togohq.core.TransportResponse
import android.content.Context
import android.os.Build
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.net.URL
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

/** Records every upload and answers 202. */
internal class RecordingTransport : Transport {
  val sent: MutableList<JsonValue.Obj> = Collections.synchronizedList(ArrayList())
  override fun post(url: URL, writeKey: String, body: ByteArray, completion: (TransportResponse) -> Unit) {
    // The experiments fetch `$app_opened`, identify() and reset() make: not an upload, and offline.
    if (url.path.endsWith("v1/assignments")) return completion(TransportResponse(null))
    sent.add(JsonValue.parse(body) as JsonValue.Obj)
    completion(TransportResponse(202, body = "{}".toByteArray()))
  }
  val events: List<JsonValue.Obj>
    get() = synchronized(sent) { sent.flatMap { (it["events"] as JsonValue.Arr).values.map { e -> e as JsonValue.Obj } } }
}

@RunWith(RobolectricTestRunner::class)
class TogoTest {
  private val context: Context get() = RuntimeEnvironment.getApplication()
  private val logs: MutableList<String> = Collections.synchronizedList(ArrayList())
  private lateinit var network: RecordingTransport

  @Before fun before() {
    Togo.resetForTest()
    Togo.log = Logger { logs.add(it) }
    network = RecordingTransport()
  }

  @After fun after() = Togo.resetForTest()

  private fun setup(config: TogoConfig) =
    Togo.setup(context, config, Togo.Environment(MemoryIdentityStore(), MemoryQueueStore(), network))

  private fun flushAndWait() {
    val done = CountDownLatch(1)
    Togo.flush { done.countDown() }
    assertTrue("flush completed", done.await(10, TimeUnit.SECONDS))
  }

  private fun liveKey() = TogoConfig.Builder("togo_pkl_live0000000000")

  @Test fun trackIdentifyAndFlushSendOneBatchFromThisDevice() {
    ShadowBuild.setManufacturer("samsung")
    ShadowBuild.setModel("SM-S918B")
    ShadowBuild.setVersionRelease("16")
    setup(liveKey().appVersion("2.0.0").appBuild("200").build())
    Togo.track("plan_selected", mapOf("plan_id" to "pro", "seats" to 5))
    Togo.identify("user_1")
    flushAndWait()

    val batch = network.sent.single()
    assertEquals(
      JsonValue.Obj(mapOf("version" to JsonValue.Str("2.0.0"), "build" to JsonValue.Str("200"))),
      batch["app"],
    )
    val device = batch["device"] as JsonValue.Obj
    assertEquals("Android", device.string("os"))
    assertEquals("16", device.string("osVersion"))
    assertEquals("SM-S918B", device.string("model"))
    assertEquals("samsung", device.string("manufacturer"))
    assertEquals("mobile", device.string("deviceType"))
    assertEquals("install", batch.string("deviceIdMode"))
    assertEquals(listOf("\$session_started", "plan_selected", "\$identify"), network.events.map { it.string("eventName") })
    assertEquals("sdk-android", (network.events[1]["sdk"] as JsonValue.Obj).string("name"))
    assertEquals(JsonValue.Int(5), (network.events[1]["properties"] as JsonValue.Obj)["seats"])
    assertEquals("user_1", network.events[2].string("userId"))
  }

  /**
   * The id a call returns is the one its event is sent under, so a test run can
   * check exactly what it sent; a call that sends nothing returns none.
   */
  @Test fun everyCallThatSendsAnEventReturnsTheIdItIsSentUnder() {
    assertEquals(null, Togo.track("before_setup"))
    assertEquals(null, Togo.identify("user_1"))
    setup(liveKey().build())
    val returned = listOf(
      Togo.track("level_complete"),
      Togo.identify("user_1"),
      Togo.setPersonProperties(set = mapOf("plan" to "pro")),
      Togo.setPersonProperties(TogoPersonProperties.Builder().removeName().build()),
    )
    assertEquals(null, Togo.track(""))
    assertEquals(null, Togo.track("\$reserved"))
    assertEquals("the same user again sends nothing", null, Togo.identify("user_1"))
    assertEquals(null, Togo.setPersonProperties())
    assertEquals(null, Togo.setPersonProperties(TogoPersonProperties.Builder().build()))
    flushAndWait()
    assertEquals(returned, network.events.filter { it.string("eventName") != "\$session_started" }.map { it.string("eventId") })
  }

  /** Under `denied` nothing is sent, so no call returns an id — the web and server SDKs' rule. */
  @Test fun noCallReturnsAnIdWhileConsentIsDenied() {
    setup(liveKey().consent(TogoConsent.DENIED).build())
    assertNull(Togo.track("level_complete"))
    assertNull(Togo.identify("user_1"))
    assertNull(Togo.setPersonProperties(set = mapOf("plan" to "pro")))
    assertNull(Togo.setPersonProperties(TogoPersonProperties.Builder().name("Ada").build()))
    flushAndWait()
    assertEquals(emptyList<JsonValue.Obj>(), network.events)
  }

  /** A `pending` event is held under the id it returned, and sent under it once granted. */
  @Test fun aPendingCallReturnsTheIdItIsSentUnderOnceGranted() {
    setup(liveKey().consent(TogoConsent.PENDING).build())
    val id = Togo.track("level_complete")
    assertNotNull(id)
    Togo.setConsent(TogoConsent.GRANTED)
    flushAndWait()
    assertEquals(listOf(id), network.events.filter { it.string("eventName") == "level_complete" }.map { it.string("eventId") })
  }

  /** A change of consent decides the very next call on the same thread, with no wait. */
  @Test fun theCallAfterSetConsentAnswersForTheNewConsent() {
    setup(liveKey().build())
    Togo.setConsent(TogoConsent.DENIED)
    assertNull(Togo.track("while_denied"))
    assertNull("the signed-in user is noted, and nothing sent", Togo.identify("user_1"))
    Togo.setConsent(TogoConsent.GRANTED)
    val id = Togo.track("after_grant")
    assertNotNull(id)
    flushAndWait()
    val names = network.events.map { it.string("eventName") }
    assertTrue(names.toString(), "while_denied" !in names && "after_grant" in names)
    assertEquals(listOf(id), network.events.filter { it.string("eventName") == "after_grant" }.map { it.string("eventId") })
  }

  /**
   * A grant on another thread that lands between a call reading consent and
   * enqueueing its work: under one lock it waits for the enqueue, so the event
   * is dropped as its `null` said. Without the lock the grant is queued first
   * and the event is sent under an id its call never returned.
   */
  @Test fun aGrantOnAnotherThreadCannotLandBetweenTheReadAndTheEnqueue() {
    setup(liveKey().consent(TogoConsent.DENIED).build())
    val granted = CountDownLatch(1)
    Togo.betweenReadAndEnqueue = {
      Togo.betweenReadAndEnqueue = null
      Thread { Togo.setConsent(TogoConsent.GRANTED); granted.countDown() }.start()
      // An unblocked grant finishes here at once; a blocked one waits for this call, so this times out.
      granted.await(1, TimeUnit.SECONDS)
    }
    val id = Togo.track("raced")
    assertTrue("the grant finished", granted.await(10, TimeUnit.SECONDS))
    // A getter waits for every call queued before it, so the flush starts on a drained queue.
    assertEquals(TogoConsent.GRANTED, Togo.getConsent())
    flushAndWait()
    assertNull("tracked while denied", id)
    assertEquals("sent under an id no call returned", emptyList<String>(), network.events.filter { it.string("eventName") == "raced" }.map { it.string("eventId") })
  }

  /**
   * A withdrawal on another thread that lands while `identify()` is noting the
   * signed-in user: under one lock it waits, then forgets the user as the
   * engine does. Landing between the enqueue and the note, it would be undone —
   * the SDK would keep a user the engine forgot, and the next identify of that
   * user after a grant would return no id and send nothing.
   */
  @Test fun aWithdrawalOnAnotherThreadCannotLandBetweenIdentifyAndItsSignedInUser() {
    setup(liveKey().build())
    val withdrawn = CountDownLatch(1)
    Togo.betweenEnqueueAndBeside = {
      Togo.betweenEnqueueAndBeside = null
      Thread { Togo.setConsent(TogoConsent.DENIED); withdrawn.countDown() }.start()
      // An unblocked withdrawal finishes here at once; a blocked one waits for this call, so this times out.
      withdrawn.await(1, TimeUnit.SECONDS)
    }
    Togo.identify("user_1")
    assertTrue("the withdrawal finished", withdrawn.await(10, TimeUnit.SECONDS))
    Togo.setConsent(TogoConsent.GRANTED)
    val id = Togo.identify("user_1")
    assertNotNull("signed in again after the withdrawal forgot the user", id)
    flushAndWait()
    assertEquals(listOf(id), network.events.filter { it.string("eventName") == "\$identify" }.map { it.string("eventId") })
  }

  /** Every relaunch identifies the stored user again, which sends nothing. */
  @Test fun identifyingTheStoredUserAfterARelaunchReturnsNoId() {
    val identity = MemoryIdentityStore()
    for (launch in 1..2) {
      Togo.resetForTest()
      network = RecordingTransport()
      Togo.setup(context, liveKey().build(), Togo.Environment(identity, MemoryQueueStore(), network, observe = {}))
      assertEquals("launch $launch", launch == 2, Togo.identify("user_1") == null)
      flushAndWait()
      assertEquals("launch $launch", launch == 1, network.events.any { it.string("eventName") == "\$identify" })
      Togo.reset()
      assertTrue("signed in again after a logout", Togo.identify("user_1") != null)
      flushAndWait()
    }
  }

  /** A library compiled against 1.3.0 or earlier calls the methods that returned nothing. */
  @Test fun theMethodsThatReturnedNothingAreStillThere() {
    val void = Togo::class.java.methods.filter { it.returnType == Void.TYPE }
      .map { m -> m.name + m.parameterTypes.joinToString(",", "(", ")") { it.simpleName } }
    for (old in listOf(
      "track(String)", "track(String,Map)", "track\$default(String,Map,int,Object)", "identify(String)",
      "setPersonProperties()", "setPersonProperties(Map)", "setPersonProperties(Map,String)",
      "setPersonProperties(Map,String,String)", "setPersonProperties(TogoPersonProperties)",
      "setPersonProperties\$default(Map,String,String,int,Object)",
    )) assertTrue("$old in $void", old in void)
  }

  /** A wrapper (the Solar2D plugin) names itself on every event, `$` events included. */
  @Test fun aWrapperNamesItselfOnEveryEvent() {
    val builder = liveKey()
    ai.togohq.wrapper.TogoWrapper.set(builder, "sdk-solar2d", "1.2.0")
    setup(builder.build())
    Togo.track("level_complete")
    flushAndWait()
    val sdks = network.events.map { (it["sdk"] as JsonValue.Obj).let { s -> "${s.string("name")}@${s.string("version")}" } }
    assertTrue(sdks.isNotEmpty())
    assertEquals(setOf("sdk-solar2d@1.2.0"), sdks.toSet())
  }

  /** A name the server would not read, or a version the edge would refuse, never costs the batch: one line, and events name this SDK. */
  @Test fun aWrapperTheEdgeWouldRefuseIsIgnoredAndSaidOnce() {
    for ((name, version) in listOf<Pair<String?, String?>>(
      "Solar2D" to "1.0.0",
      "sdk-" to "1.0.0",
      "sdk-solar2d" to "",
      "sdk-solar2d" to "1".repeat(33),
      "sdk-" + "a".repeat(61) to "1.0.0",
      "sdk-solar2d" to "1.0 beta",
      // A wrapper the server does not read a platform for would land as unknown.
      "sdk-flutter" to "1.0.0",
      // 17 emoji are 34 UTF-16 units, past the edge's 32.
      "sdk-solar2d" to "\uD83D\uDE42".repeat(17),
      // A build field never filled.
      "sdk-solar2d" to null,
      null to "1.0.0",
    )) {
      Togo.resetForTest()
      Togo.log = Logger { logs.add(it) }
      logs.clear()
      network = RecordingTransport()
      val builder = liveKey()
      ai.togohq.wrapper.TogoWrapper.set(builder, name, version)
      setup(builder.build())
      Togo.track("a")
      flushAndWait()
      val names = network.events.map { (it["sdk"] as JsonValue.Obj).string("name") }.toSet()
      assertEquals("$name@$version", setOf("sdk-android"), names)
      assertEquals("$name@$version", 1, logs.count { it.contains("wrapper name or version") })
    }
  }

  /** A null builder, or nothing to set, changes nothing and says nothing. */
  @Test fun aNullWrapperArgumentLeavesThisSdksName() {
    val builder = liveKey()
    ai.togohq.wrapper.TogoWrapper.set(builder, null, null)
    ai.togohq.wrapper.TogoWrapper.set(null, "sdk-solar2d", "1.0.0")
    setup(builder.build())
    Togo.track("a")
    flushAndWait()
    assertEquals(setOf("sdk-android"), network.events.map { (it["sdk"] as JsonValue.Obj).string("name") }.toSet())
    assertEquals(0, logs.count { it.contains("wrapper name or version") })
  }

  /** Without the options, the app's version and build come from its package. */
  @Test fun theAppVersionAndBuildAreReadFromThePackage() {
    val info = shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName)
    info.versionName = "3.1.4"
    info.longVersionCode = 314
    setup(liveKey().build())
    Togo.track("a")
    flushAndWait()
    assertEquals(
      JsonValue.Obj(mapOf("version" to JsonValue.Str("3.1.4"), "build" to JsonValue.Str("314"))),
      network.sent.single()["app"],
    )
  }

  /** `tablet` at a smallest width of 600 dp or more — never `phone`. */
  @Test
  @Config(qualifiers = "sw600dp")
  fun aSixHundredDpDeviceIsATablet() {
    setup(liveKey().build())
    Togo.track("a")
    flushAndWait()
    assertEquals("tablet", (network.sent.single()["device"] as JsonValue.Obj).string("deviceType"))
  }

  @Test fun theGettersReadWithoutMinting() {
    setup(liveKey().build())
    assertNull(Togo.getAnonymousId())
    assertNull(Togo.getDeviceId())
    assertNull(Togo.getSessionId())
    assertEquals(TogoConsent.NOT_REQUIRED, Togo.getConsent())
    Togo.track("a")
    assertNotNull(Togo.getAnonymousId())
    assertNotNull(Togo.getDeviceId())
    assertNotNull(Togo.getSessionId())
  }

  /** A getter called from a flush callback — or from `onError` — returns; it never waits on itself. */
  @Test fun aGetterFromAFlushCallbackOrOnErrorDoesNotHang() {
    val seen = CountDownLatch(2)
    var fromCallback: String? = null
    setup(
      liveKey().onError {
        Togo.getSessionId()
        seen.countDown()
      }.build(),
    )
    Togo.track("a")
    Togo.track("\$reserved") // refused under a live key: onError runs
    Togo.flush {
      fromCallback = Togo.getAnonymousId()
      seen.countDown()
    }
    assertTrue(seen.await(10, TimeUnit.SECONDS))
    assertNotNull(fromCallback)
  }

  @Test fun pendingConsentHoldsUntilGranted() {
    setup(liveKey().consent(TogoConsent.PENDING).build())
    Togo.track("a")
    flushAndWait()
    assertTrue(network.sent.isEmpty())
    assertEquals(TogoConsent.PENDING, Togo.getConsent())
    Togo.setConsent(TogoConsent.GRANTED)
    flushAndWait()
    assertEquals(listOf("\$session_started", "a"), network.events.map { it.string("eventName") })
  }

  @Test fun personPropertiesTakeTheTypedFieldsAndTheBuilder() {
    setup(liveKey().build())
    Togo.setPersonProperties(set = mapOf("plan" to "pro"), email = "ada@example.com")
    Togo.setPersonProperties(TogoPersonProperties.Builder().removeName().setOnce(mapOf("first_seen" to "android")).unset(listOf("legacy")).build())
    flushAndWait()
    val ops = network.events.filter { it.string("eventName") == "\$set_person_properties" }.map { it["personProperties"] as JsonValue.Obj }
    assertEquals(
      JsonValue.Obj(mapOf("\$email" to JsonValue.Str("ada@example.com"), "plan" to JsonValue.Str("pro"))),
      ops[0]["set"],
    )
    assertEquals(JsonValue.Obj(mapOf("\$name" to JsonValue.Null)), ops[1]["set"])
    assertEquals(JsonValue.Obj(mapOf("first_seen" to JsonValue.Str("android"))), ops[1]["setOnce"])
  }

  /** The caller's map is copied at the call: a change after it never reaches the queued event. */
  @Test fun aMapChangedAfterTheCallIsNotWhatIsSent() {
    setup(liveKey().build())
    val properties = HashMap<String, Any?>(mapOf("step" to 1))
    Togo.track("a", properties)
    properties["step"] = 2
    flushAndWait()
    assertEquals(JsonValue.Int(1), (network.events[1]["properties"] as JsonValue.Obj)["step"])
  }

  @Test fun aCallBeforeSetupIsDroppedWithOneLine() {
    Togo.track("a")
    Togo.identify("user_1")
    assertEquals(1, logs.count { it.contains("before Togo.setup()") })
    assertNull(Togo.getAnonymousId())
    flushAndWait() // returns at once, with nothing to send
  }

  @Test fun aSecondSetupIsIgnored() {
    setup(liveKey().build())
    setup(TogoConfig.Builder("togo_pkt_other").build())
    assertTrue(logs.any { it.contains("called again and ignored") })
  }

  /** A malformed or secret key disables the client with one error, never a crash. */
  @Test fun aKeyThatIsNotAWriteKeyDisablesTheClient() {
    val errors = Collections.synchronizedList(ArrayList<TogoError>())
    val reported = CountDownLatch(1)
    setup(
      TogoConfig.Builder("togo_sk_secret").onError {
        errors.add(it)
        reported.countDown()
      }.build(),
    )
    Togo.track("a")
    flushAndWait()
    assertTrue(reported.await(5, TimeUnit.SECONDS))
    assertTrue(network.sent.isEmpty())
    assertEquals(listOf(TogoErrorCode.WRITE_KEY_INVALID), errors.map { it.code })
    assertTrue(errors[0].message.contains("SECRET"))
  }

  /** The device's own environment keeps both files in `noBackupFilesDir`, excluded from Auto Backup. */
  @Test fun theQueueAndIdentityFilesAreInNoBackupFilesDir() {
    val environment = Togo.Environment.device(context, ai.togohq.core.SerialExecutor("test"))
    val queue = environment.queue as ai.togohq.core.FileQueueStore
    assertEquals(File(File(context.noBackupFilesDir, "togo"), "queue.jsonl"), queue.file)
    val identity = environment.identity as ai.togohq.core.FileIdentityStore
    assertEquals(File(File(context.noBackupFilesDir, "togo"), "identity.json"), identity.file)
  }

  /** `<= 0` disables sessions through the public option too. */
  @Test fun aZeroTimeoutSendsNoSession() {
    setup(liveKey().sessionTimeoutSeconds(0).build())
    Togo.track("a")
    flushAndWait()
    assertEquals("disabled", network.sent.single().string("sessionIdMode"))
    assertEquals(listOf("a"), network.events.map { it.string("eventName") })
  }

  @Test fun theBuildIsOnTheNewestApi() {
    // Robolectric runs the suite on the SDK the library compiles against.
    assertEquals(36, Build.VERSION.SDK_INT)
  }
}

/**
 * The importance the system gives this process. Robolectric reports it in
 * front by default; a test that sets nothing up in front says otherwise, the
 * way a process started for a broadcast or a job is.
 */
internal fun setImportance(context: Context, importance: Int) {
  val info = android.app.ActivityManager.RunningAppProcessInfo(context.packageName, android.os.Process.myPid(), arrayOf(context.packageName))
  info.importance = importance
  shadowOf(context.getSystemService(android.app.ActivityManager::class.java)).setProcesses(listOf(info))
}

/** For the Java test: an `internal` name is mangled outside Kotlin. */
object TestSupport {
  @JvmStatic fun reset() = Togo.resetForTest()
}
