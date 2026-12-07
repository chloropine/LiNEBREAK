package cc.linebreak.feature.system.notifications

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle

internal sealed interface NotificationPermissionOutcome {
    data object Granted : NotificationPermissionOutcome
    data class Denied(val shouldShowRationale: Boolean) : NotificationPermissionOutcome
    data object Cancelled : NotificationPermissionOutcome
}

internal fun notificationPermissionOutcome(
    grantResult: Int?,
    rationaleBeforeRequest: Boolean,
    rationaleAfterRequest: Boolean,
): NotificationPermissionOutcome = when {
    grantResult == PackageManager.PERMISSION_GRANTED -> NotificationPermissionOutcome.Granted
    // The permission controller can return PERMISSION_DENIED on dismissal without changing its flags.
    grantResult == PackageManager.PERMISSION_DENIED && rationaleBeforeRequest != rationaleAfterRequest ->
        NotificationPermissionOutcome.Denied(rationaleAfterRequest)
    else -> NotificationPermissionOutcome.Cancelled
}

/**
 * Shows Android's notification permission dialog for [SessionNotifications.requestPermission],
 * reports the answer, and goes.
 */
class NotificationPermissionActivity : Activity() {
    private var answered = false
    private var rationaleBeforeRequest = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            rationaleBeforeRequest = savedInstanceState.getBoolean(RATIONALE_BEFORE_REQUEST)
            return
        }
        rationaleBeforeRequest = shouldShowRequestPermissionRationale(PERMISSION)
        requestPermissions(arrayOf(PERMISSION), REQUEST)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(RATIONALE_BEFORE_REQUEST, rationaleBeforeRequest)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST) return
        answer(notificationPermissionOutcome(
            grantResults.getOrNull(permissions.indexOf(PERMISSION)),
            rationaleBeforeRequest,
            shouldShowRequestPermissionRationale(PERMISSION),
        ))
        finish()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) answer(NotificationPermissionOutcome.Cancelled)
        super.onDestroy()
    }

    private fun answer(outcome: NotificationPermissionOutcome) {
        if (answered) return
        answered = true
        SessionNotifications.shared.permissionAnswered(outcome)
    }

    private companion object {
        const val REQUEST = 1
        const val PERMISSION = Manifest.permission.POST_NOTIFICATIONS
        const val RATIONALE_BEFORE_REQUEST = "rationale-before-request"
    }
}
