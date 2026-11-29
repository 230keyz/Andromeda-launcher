package com.keyz.andromeda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeMemoryTest {
    @Test fun closesOnlyTheUsersOwnApps() {
        val apps = listOf("com.netflix.ninja", "com.keyz.andromeda", "com.android.tv.settings", "com.google.android.apps.tv.launcherx",
            "com.spotify.tv.android", "com.google.android.youtube.tv", "com.netflix.ninja", "bad name; reboot")
        val keep = setOf("com.keyz.andromeda", "com.spotify.tv.android")
        assertEquals(listOf("com.netflix.ninja", "com.google.android.youtube.tv"), FreeMemory.targets(apps, keep))
    }

    @Test fun theCommandStopsOnlyAppsThatRunAndSaysWhich() {
        val command = FreeMemory.command(listOf("com.netflix.ninja", "com.google.android.youtube.tv"))
        assertTrue(command.startsWith("r=\" \$(ps -A -o NAME"))
        assertTrue(" com.netflix.ninja com.google.android.youtube.tv; do" in command)
        assertTrue("am force-stop \$p && echo \$p" in command)
    }

    @Test fun theCommandFitsInOneAdbMessage() {
        val many = (1..400).map { "com.example.app$it" }
        assertTrue(FreeMemory.command(many).length <= 3_500)
    }

    @Test fun readsTheClosedAppsFromWhatTheShellPrinted() {
        assertEquals(listOf("com.netflix.ninja", "com.plexapp.android"),
            FreeMemory.closed("com.netflix.ninja\r\ncom.plexapp.android\n\nsh: something odd\ncom.netflix.ninja\n"))
    }
}
