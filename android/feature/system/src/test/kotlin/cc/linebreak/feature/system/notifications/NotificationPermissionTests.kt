package cc.linebreak.feature.system.notifications

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.withDependenciesSuspending
import cc.linebreak.core.testing.TestIsolationRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationPermissionTests {
    @get:Rule val isolation = TestIsolationRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val application get() = shadowOf(app)
    private val manager get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val preferences get() = app.getSharedPreferences("session-notifications", Context.MODE_PRIVATE)

    @Test fun freshAndLegacyInstallsCanRequestAfterCancellation() = permissionTest { notifications ->
        assertEquals(NotificationPermission.NotDetermined, notifications.permissionStatus())
        val first = async(start = CoroutineStart.UNDISPATCHED) { notifications.requestPermission() }
        val activity = permissionActivity()
        activity.answer(intArrayOf())
        assertEquals(NotificationPermission.NotDetermined, first.await())
        assertEquals(emptyMap<String, Any>(), preferences.all)

        preferences.edit().putBoolean("permission-asked", true).apply()
        assertEquals(NotificationPermission.NotDetermined, notifications.permissionStatus())
        val retry = async(start = CoroutineStart.UNDISPATCHED) { notifications.requestPermission() }
        val abandoned = permissionActivity()
        abandoned.get().finish()
        abandoned.pause().stop().destroy()
        assertEquals(NotificationPermission.NotDetermined, retry.await())
        assertEquals(mapOf("permission-asked" to true), preferences.all)
    }

    @Test fun firstDenialAndDialogDismissalLeaveThePermissionRetryable() = permissionTest { notifications ->
        val dismissed = async(start = CoroutineStart.UNDISPATCHED) { notifications.requestPermission() }
        permissionActivity().answer(intArrayOf(PackageManager.PERMISSION_DENIED))
        assertEquals(NotificationPermission.NotDetermined, dismissed.await())
        assertEquals(emptyMap<String, Any>(), preferences.all)

        val denied = async(start = CoroutineStart.UNDISPATCHED) { notifications.requestPermission() }
        val activity = permissionActivity()
        rationale(true)
        activity.answer(intArrayOf(PackageManager.PERMISSION_DENIED))
        assertEquals(NotificationPermission.NotDetermined, denied.await())

        // A send does not retry the dismissed/denied prompt. The user's toggle still can.
        assertEquals(NotificationPermission.NotDetermined, notifications.requestPermission(automatic = true))
        assertNull(application.nextStartedActivity)
        val retry = async(start = CoroutineStart.UNDISPATCHED) { notifications.requestPermission() }
        permissionActivity().answer(intArrayOf(PackageManager.PERMISSION_DENIED))
        assertEquals(NotificationPermission.NotDetermined, retry.await())
    }

    @Test fun rotationDoesNotRestartThePromptOrLoseThePermanentDenial() = permissionTest { notifications ->
        rationale(true)
        val request = async(start = CoroutineStart.UNDISPATCHED) { notifications.requestPermission() }
        val controller = permissionActivity()
        val original = controller.get()
        rationale(false)
        controller.configurationChange(Configuration(original.resources.configuration).apply {
            orientation = if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
                Configuration.ORIENTATION_PORTRAIT
            } else {
                Configuration.ORIENTATION_LANDSCAPE
            }
        })
        check(controller.get() !== original)
        assertFalse(request.isCompleted)
        assertNull(shadowOf(controller.get()).lastRequestedPermission)
        controller.answer(intArrayOf(PackageManager.PERMISSION_DENIED))

        assertEquals(NotificationPermission.Disabled, request.await())
        assertEquals(NotificationPermission.Disabled, notifications.requestPermission())
        assertNull(application.nextStartedActivity)
    }

    @Test fun previouslyObservedGrantIsBlockedWhenRevokedInAndroidSettings() = permissionTest { notifications ->
        application.grantPermissions(PERMISSION)
        manager.setNotificationsEnabled(true)
        assertEquals(NotificationPermission.Enabled, notifications.permissionStatus())

        application.denyPermissions(PERMISSION)
        manager.setNotificationsEnabled(false)
        assertEquals(NotificationPermission.Disabled, notifications.permissionStatus())
        assertEquals(NotificationPermission.Disabled, notifications.requestPermission())
        assertNull(application.nextStartedActivity)
    }

    private fun rationale(value: Boolean) {
        shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(PERMISSION, value)
    }

    private fun permissionActivity(): ActivityController<NotificationPermissionActivity> {
        val intent = checkNotNull(application.nextStartedActivity)
        assertEquals(NotificationPermissionActivity::class.java.name, intent.component?.className)
        val controller = Robolectric.buildActivity(NotificationPermissionActivity::class.java, intent).setup()
        assertArrayEquals(arrayOf(PERMISSION), shadowOf(controller.get()).lastRequestedPermission.requestedPermissions)
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", application.nextStartedActivity?.action)
        return controller
    }

    private fun ActivityController<NotificationPermissionActivity>.answer(results: IntArray) {
        get().onRequestPermissionsResult(1, if (results.isEmpty()) emptyArray() else arrayOf(PERMISSION), results)
        pause().stop().destroy()
    }

    private fun permissionTest(block: suspend CoroutineScope.(SessionNotifications) -> Unit) = runTest {
        application.denyPermissions(PERMISSION)
        manager.setNotificationsEnabled(false)
        rationale(false)
        withDependenciesSuspending({ this[AppContext] = app }) {
            coroutineScope { block(SessionNotifications.shared) }
        }
    }

    private companion object {
        const val PERMISSION = Manifest.permission.POST_NOTIFICATIONS
    }
}
