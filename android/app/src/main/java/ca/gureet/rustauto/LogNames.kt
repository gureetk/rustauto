package ca.gureet.rustauto

import android.content.ComponentName
import ca.gureet.rustauto.carhost.CarApps

/**
 * Keeps the names of the phone's apps out of the logs. The logs are made to
 * be shared, and which apps are on the phone is nobody else's business.
 *
 * Log lines call an app "app 3" instead ([app]). The number stays the same
 * for as long as rustauto runs, so the lines about one app can still be
 * followed through a drive. Vela Maps, the default navigation app, keeps its
 * name: its version and classes matter when the map goes wrong.
 *
 * Android and its libraries log app names too, in rustauto's own process
 * (`MediaBrowser: onConnectFailed for ComponentInfo{…}`), so [LogExport]
 * also passes every line it shares through [hide].
 */
object LogNames {
    private const val HIDDEN = "[app]"

    /** A package or class name, with the class after the slash if it's a component. */
    private val DOTTED = Regex("""([A-Za-z]\w*(?:\.[A-Za-z_][\w$]*)+)(?:/[\w.$]+)?""")

    private val numbers = HashMap<String, Int>()

    /** What to call [packageName] in a log line, such as "app 3". Any thread. */
    fun app(packageName: String): String {
        if (packageName == CarApps.VELA_PACKAGE) return "Vela"
        if (packageName == CarApps.VELA_TEST_PACKAGE) return "Vela test"
        val number = synchronized(numbers) { numbers.getOrPut(packageName) { numbers.size + 1 } }
        return "app $number"
    }

    /** What to call [component] in a log line: in full for Vela, else like [app]. */
    fun component(component: ComponentName): String =
        if (CarApps.isVela(component.packageName)) component.flattenToShortString() else app(component.packageName)

    /**
     * Whether [hide] should hide [packageName]. Android's own parts stay:
     * they're on every phone, and codec and system lines need them.
     */
    fun isPrivate(packageName: String, ownPackage: String): Boolean =
        packageName != ownPackage && !CarApps.isVela(packageName) &&
            packageName != "android" && !packageName.startsWith("com.android.")

    /** [line] with every name that belongs to one of [packages], or to a class under it, replaced. */
    fun hide(line: String, packages: Set<String>): String =
        DOTTED.replace(line) { match ->
            val name = match.groupValues[1]
            if (prefixes(name).any { it in packages }) HIDDEN else match.value
        }

    /** "a.b.C" as "a.b.C", "a.b" and "a". */
    private fun prefixes(name: String): Sequence<String> =
        generateSequence(name) { it.substringBeforeLast('.', "").ifEmpty { null } }
}
