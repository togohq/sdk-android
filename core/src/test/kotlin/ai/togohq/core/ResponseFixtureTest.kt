package ai.togohq.core

import java.io.File
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The shared response fixture, `scenarios/fixtures/responses.json`: every answer an upload can
 * get, and the outcome every SDK owes it. The browser, Node, iOS and .NET suites loop over the same
 * file. This SDK's transport answers every redirect rather than following it, so a case's redirect
 * reaches the engine as the redirect, and it is the engine that follows a same-host 307 or 308.
 */
class ResponseFixtureTest {
  private val endpointHost = "in.example.test"
  private val moved = "/moved/v1/events"
  private val elsewhere = "/elsewhere/v1/events"
  private val otherPort = "/other-port/v1/events"

  private fun fixture(): JsonValue.Obj {
    // `scenarios/` inside the library where it is its own repository, else beside it.
    val library = File(System.getProperty("togo.library") ?: File("..").absolutePath).absoluteFile
    val own = File(library, "scenarios/fixtures/responses.json")
    val file = if (own.exists()) own else File(library.parentFile, "scenarios/fixtures/responses.json")
    return JsonValue.parse(file.readBytes()) as JsonValue.Obj
  }

  @Test fun eachAnswerGetsTheOutcomeEverySdkOwesIt() {
    val fixture = fixture()
    val cases = (fixture["cases"] as JsonValue.Arr).values.map { it as JsonValue.Obj }
    // A moved or emptied file would otherwise make every case below vanish and pass.
    assertTrue("fewer than 15 cases", cases.size >= 15)
    assertEquals(JsonValue.Int(Engine.MAX_REDIRECTS.toLong()), fixture["maxRedirects"])
    for (case in cases) check(case)
  }

  private fun check(case: JsonValue.Obj) {
    val name = case.string("name")!!
    val response = case["response"] as JsonValue.Obj
    val expect = case["expect"] as JsonValue.Obj
    val expected = ((expect["byTransport"] as? JsonValue.Obj)?.get("refuses") as? JsonValue.Obj) ?: expect
    val outcome = expected.string("outcome")!!
    // Twice, so "warns once" is warning once over two such answers.
    val times = if (outcome == "retry") 2 else 1

    val h = Harness()
    val attempts = ArrayList<Int>() // indexes into network.sent of uploads to the endpoint itself
    h.network.respond = respond@{ url ->
      val index = h.network.urls.size - 1
      val then = (response["then"] as? JsonValue.Int)?.value?.toInt()
      if (url.path == moved) {
        return@respond if (response["loop"] == JsonValue.Bool(true)) {
          redirect(307, "https://$endpointHost$moved")
        } else {
          TransportResponse(then, body = "{}".toByteArray())
        }
      }
      if (url.path == elsewhere || url.path == otherPort) return@respond TransportResponse(then, body = "{}".toByteArray())
      attempts.add(index)
      if (attempts.size > times) return@respond FakeNetwork.accepted
      if (response["thrown"] == JsonValue.Bool(true)) return@respond TransportResponse(null)
      (response["redirect"] as? JsonValue.Int)?.let {
        val to = when (response.string("to")) {
          "same-host" -> "https://$endpointHost$moved"
          "same-host-other-port" -> "https://$endpointHost:8443$otherPort"
          else -> "https://elsewhere.example$elsewhere"
        }
        return@respond redirect(it.value.toInt(), to)
      }
      TransportResponse(
        (response["status"] as JsonValue.Int).value.toInt(),
        (response["retryAfter"] as? JsonValue.Int)?.value?.toDouble(),
        "{}".toByteArray(),
      )
    }

    h.engine.track("song_played", mapOf("level" to 3))
    h.flush()
    h.flush()
    h.flush()
    val uploads = attempts.map { eventIds(h.network.sent[it]) }
    val first = uploads.firstOrNull() ?: return fail("$name: nothing was uploaded")
    val codes = h.errors.map { it.code.value }

    when (outcome) {
      "delivered" -> {
        assertEquals(name, 1, uploads.size)
        assertEquals(name, emptyList<String>(), codes)
        assertEquals(name, 0, h.engine.queuedCount)
      }
      "retry" -> {
        // The case's answer twice, then 202, and nothing after it.
        assertEquals(name, 3, uploads.size)
        assertEquals("$name: the same eventIds", first, uploads.last())
        assertEquals("$name: nothing is lost, so no onError", emptyList<String>(), codes)
        assertEquals(name, 0, h.engine.queuedCount)
        if (expected["warns"] == JsonValue.Bool(true)) {
          assertEquals("$name: said once", 1, h.logs.count { it.contains("not 202") })
        }
      }
      "drop" -> {
        assertEquals(name, 1, uploads.size)
        assertEquals(name, listOf(expected.string("error")), codes)
        assertEquals(name, first, h.errors.first().eventIds)
        assertEquals(name, 0, h.engine.queuedCount)
      }
      "disable" -> {
        assertEquals(name, 1, uploads.size)
        assertEquals(name, listOf(expected.string("error")), codes)
        assertEquals("$name: kept on the device", first.size, h.engine.queuedCount)
      }
      else -> fail("no outcome for \"$name\"")
    }
  }

  /** A 308 from https to http on the same host is never followed: the write key does not leave https. */
  @Test fun httpsIsNeverFollowedToHttp() {
    val h = Harness()
    h.network.answers.add(redirect(308, "http://$endpointHost/plain/v1/events"))
    h.engine.track("a")
    h.flush()
    assertEquals(listOf("/v1/events"), h.network.urls.map(URL::getPath))
    assertEquals("kept", 2, h.engine.queuedCount)
  }

  /** Consent withdrawn while an upload was out: its redirect is not followed, since that would be a new request carrying the withdrawn visitor's events. */
  @Test fun aRedirectIsNotFollowedOnceConsentIsWithdrawn() {
    val h = Harness()
    h.network.holds = true
    h.engine.track("a")
    h.flush()
    h.engine.setConsent(ai.togohq.TogoConsent.DENIED)
    h.network.holds = false
    h.network.answer(redirect(307, "https://$endpointHost$moved"))
    assertEquals(listOf("/v1/events"), h.network.urls.map(URL::getPath))
  }

  private fun redirect(status: Int, location: String) = TransportResponse(status, location = location)

  private fun eventIds(batch: JsonValue.Obj): List<String> =
    (batch["events"] as JsonValue.Arr).values.map { (it as JsonValue.Obj).string("eventId")!! }
}
