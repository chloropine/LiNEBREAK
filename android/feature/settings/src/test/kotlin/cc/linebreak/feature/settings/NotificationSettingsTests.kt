package cc.linebreak.feature.settings

import cc.linebreak.feature.system.notifications.NotificationPermission
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationSettingsTests {
    @Test fun promptEligiblePermissionEnablesTheSwitch() {
        val status = NotificationsStatus(permission = NotificationPermission.NotDetermined, isOffered = true)
        assertTrue(status.canToggle)
        assertFalse(status.showsAndroidSettings)
    }

    @Test fun blockedPermissionOffersAndroidSettings() {
        val status = NotificationsStatus(permission = NotificationPermission.Disabled, isOffered = true)
        assertFalse(status.canToggle)
        assertTrue(status.showsAndroidSettings)
        assertFalse(status.copy(isOffered = false).showsAndroidSettings)
    }
}
