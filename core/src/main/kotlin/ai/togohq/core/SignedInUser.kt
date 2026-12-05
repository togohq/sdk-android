package ai.togohq.core

/**
 * Who the app last said is signed in, readable off the engine's thread — so
 * `identify()` can answer at once whether it sends anything, instead of waiting
 * for the SDK's disk writes on the app's main thread.
 */
internal class SignedInUser {
  private var userId: String? = null

  /** False when this is the user already signed in, for whom nothing is sent. */
  @Synchronized
  fun identify(id: String): Boolean {
    if (userId == id) return false
    userId = id
    return true
  }

  @Synchronized
  fun clear() {
    userId = null
  }

  /** The user a relaunch finds stored, unless the app has already named one. */
  @Synchronized
  fun restore(stored: String?) {
    if (userId == null) userId = stored
  }
}
