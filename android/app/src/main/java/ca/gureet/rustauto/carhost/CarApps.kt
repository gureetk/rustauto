package ca.gureet.rustauto.carhost

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import ca.gureet.rustauto.theme.AppDetails

/** An installed app that offers a `CarAppService`. */
data class CarAppInfo(
    val component: ComponentName,
    val label: String,
    /** Navigation apps draw their own map, which is what rustauto shows. */
    val isNavigation: Boolean,
)

/** Finds the car apps installed on this phone. */
object CarApps {
    const val ACTION_CAR_APP_SERVICE = "androidx.car.app.CarAppService"
    const val CATEGORY_NAVIGATION = "androidx.car.app.category.NAVIGATION"
    const val VELA_PACKAGE = "app.vela"

    /** A test build of Vela Maps that installs beside the real one. */
    const val VELA_TEST_PACKAGE = "app.vela.dev"

    fun isVela(packageName: String?): Boolean = packageName == VELA_PACKAGE || packageName == VELA_TEST_PACKAGE

    /** Installed car apps: navigation apps first (Vela Maps leading), then by name. */
    fun installed(context: Context): List<CarAppInfo> {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val found = pm.queryIntentServices(Intent(ACTION_CAR_APP_SERVICE), PackageManager.GET_RESOLVED_FILTER)
        return found
            .filter { it.serviceInfo?.exported == true }
            .map { info ->
                val service = info.serviceInfo
                CarAppInfo(
                    component = ComponentName(service.packageName, service.name),
                    label = info.loadLabel(pm).toString().ifBlank { service.packageName },
                    isNavigation = info.filter?.hasCategory(CATEGORY_NAVIGATION) == true,
                )
            }
            .distinctBy { it.component }
            .sortedWith(
                compareBy<CarAppInfo> { !it.isNavigation }
                    .thenBy { !isVela(it.component.packageName) }
                    .thenBy { it.label.lowercase() },
            )
    }

    /** The app's name for messages, or its package name if it's gone. */
    fun label(context: Context, component: ComponentName): String =
        AppDetails.label(context, component.packageName)?.ifBlank { null } ?: component.packageName
}
