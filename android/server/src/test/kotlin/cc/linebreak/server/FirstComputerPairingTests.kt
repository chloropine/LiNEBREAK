package cc.linebreak.server

import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.model.LiNEBREAKProject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class FirstComputerPairingTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun project(directory: String, name: String? = null) = LiNEBREAKProject(id = directory, name = name ?: directory, directory = directory)

    @Test
    fun homeFoldersAreNotProjects() {
        for (directory in listOf("/", "/Users/kit", "/home/kit", "/root", "/var/root", "C:\\Users\\kit", "/Users/kit/")) {
            assertTrue(directory, project(directory).isHomeFolder)
        }
        for (directory in listOf("/Users/kit/code", "/srv/web", "/home/kit/app", "/Volumes/SSD", "/tmp")) {
            assertFalse(directory, project(directory).isHomeFolder)
        }
    }
}
