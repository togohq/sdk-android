package ai.togohq.consumer

import ai.togohq.ExperimentCallback
import ai.togohq.FlushCallback
import ai.togohq.Togo
import ai.togohq.TogoConfig
import ai.togohq.TogoConsent
import ai.togohq.TogoErrorListener
import ai.togohq.TogoExperimentStatus
import ai.togohq.TogoPersonProperties
import android.content.Context

// An app's code, compiled by `oldestKotlinCheck` with the oldest Kotlin compiler
// an app may use against the release library's classes. It touches every kind of
// public declaration — an object, a builder, an enum, a data class, a fun
// interface, default arguments — because the compiler reads each one's metadata,
// and a library built with a newer Kotlin than the app's fails exactly here.
fun useTheSdk(context: Context) {
  val config = TogoConfig.Builder("togo_pkt_example")
    .consent(TogoConsent.PENDING)
    .onError(TogoErrorListener { error -> println(error.code.value) })
    .experiments(listOf("checkout_button"))
    .build()
  Togo.setup(context, config)
  Togo.track("level_completed", mapOf("level" to 3))
  Togo.track("app_opened")
  Togo.identify("user_123")
  Togo.setPersonProperties(email = "person@example.org")
  Togo.setPersonProperties(TogoPersonProperties.Builder().name("Person").build())
  Togo.getExperiment("checkout_button", ExperimentCallback { result ->
    if (result.status == TogoExperimentStatus.ACTIVE && result.participating) println(result.variant)
    val (experiment, _, variant) = result
    println("$experiment $variant")
  })
  Togo.setConsent(TogoConsent.GRANTED)
  println(Togo.getSessionId())
  Togo.flush(FlushCallback { println("flushed") })
}
