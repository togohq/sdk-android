plugins {
  id("com.android.library") version "9.5.1" apply false
  id("com.android.application") version "9.5.1" apply false
  id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
}

// The permissions a merged manifest declares — `uses-permission` and
// `uses-permission-sdk-23` — read one way for both gates that hold the SDK to
// INTERNET alone: the library's own manifest (`:togo:manifestPermissionCheck`)
// and what it adds to an app (`:examples:app:sdkFootprintCheck`). Two parsers
// could come to disagree about what the SDK asks for.
val declaredPermissions: (File) -> Set<String> = { manifest ->
  val ns = "http://schemas.android.com/apk/res/android"
  val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
  val document = factory.newDocumentBuilder().parse(manifest)
  listOf("uses-permission", "uses-permission-sdk-23").flatMap { tag ->
    val nodes = document.getElementsByTagName(tag)
    (0 until nodes.length).map { (nodes.item(it) as org.w3c.dom.Element).getAttributeNS(ns, "name") }
  }.toSet()
}
extra["declaredPermissions"] = declaredPermissions

// The Kotlin the SDK's classes and POM are held to, and the oldest Kotlin an app
// that compiles against it may use. A Kotlin compiler reads metadata up to one
// version newer than its own, so classes held to 2.2 — the oldest language
// version the SDK's compiler does not deprecate — are read by an app on 2.1.
// The standard library is the lowest 2.2 patch, so the SDK raises the library of
// no app already on 2.2 or newer. `:togo:oldestKotlinCheck` holds both.
extra["sdkKotlinLanguage"] = "2.2"
extra["sdkKotlinStdlib"] = "2.2.0"
extra["oldestConsumerKotlin"] = "2.1.21"
