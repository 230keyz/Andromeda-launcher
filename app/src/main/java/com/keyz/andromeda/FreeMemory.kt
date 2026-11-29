package com.keyz.andromeda

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * "Free up memory": closes the apps that are still running in the background, so the one on screen gets the TV's
 * memory and processor back. It goes through the TV's own ADB (the same one Termux uses): `am force-stop` for each
 * of the user's apps that runs now, as Settings > Apps > Force stop does. An app on its own can't close other apps:
 * killBackgroundProcesses needs a new permission and, from Android 14, only ends the caller's own processes.
 * Never closed: Andromeda, the keyboard, apps with an accessibility service or notification access (Android would
 * switch those off), the screensaver, the TV's own launcher, Android's own apps, and whatever is playing now.
 */
internal object FreeMemory {
    /** The TV's own launchers: closing one only makes it start again, and Google TV needs its launcher running. */
    private val LAUNCHERS = setOf(
        "com.google.android.apps.tv.launcherx", "com.google.android.tvlauncher", "com.google.android.leanbacklauncher",
        "com.amazon.tv.launcher",
    )
    private val packageName = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
    private const val MAX_COMMAND = 3_500 // ADB takes 4 KB for the whole command

    /** The packages in settings that hold component lists: keyboard, accessibility, notification access, screensaver. */
    fun keep(c: Context): Set<String> {
        val r = c.contentResolver
        val lists = listOf(Settings.Secure.DEFAULT_INPUT_METHOD, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "enabled_notification_listeners", "screensaver_components")
            .mapNotNull { runCatching { Settings.Secure.getString(r, it) }.getOrNull() }
        return lists.flatMap { it.split(':', ',') }.mapNotNull { ComponentName.unflattenFromString(it.trim())?.packageName }
            .toSet() + c.packageName
    }

    /** Which of [apps] may be closed: real package names, none of [keep], and none of Android's or the TV's own. */
    fun targets(apps: List<String>, keep: Set<String>): List<String> = apps.distinct().filter { p ->
        packageName.matches(p) && p !in keep && p !in LAUNCHERS && p != "android" && !p.startsWith("com.android.") &&
            !p.startsWith("com.google.android.gms") && !p.startsWith("com.google.android.gsf")
    }

    /**
     * One shell line: for each of [apps] that has a process now (its own, or one named "app:something"), force-stop
     * it and print its name. Apps that are not running are left alone, so their channels and alarms keep working.
     */
    fun command(apps: List<String>): String {
        val head = "r=\" \$(ps -A -o NAME 2>/dev/null | cut -d: -f1 | tr '\\n' ' ') \"; for p in"
        val tail = "; do case \"\$r\" in *\" \$p \"*) am force-stop \$p && echo \$p;; esac; done"
        val list = StringBuilder()
        for (p in apps) if (head.length + list.length + p.length + 1 + tail.length <= MAX_COMMAND) list.append(' ').append(p)
        return head + list + tail
    }

    /** The package names a [command] printed: the apps it closed. */
    fun closed(printed: String): List<String> = printed.lines().map { it.trim() }.filter { packageName.matches(it) }.distinct()

    /** The memory apps can use right now, in bytes. */
    fun available(c: Context): Long =
        ActivityManager.MemoryInfo().also { c.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.availMem

    /**
     * Andromeda's own ADB key, kept in its private no-backup folder, so the TV's "Always allow" covers every later
     * press of the button. Only Andromeda can read it, and it never goes into a backup.
     */
    fun adbKey(c: Context): KeyPair {
        val file = File(c.noBackupFilesDir, "adb-key")
        runCatching {
            val (pub, priv) = file.readText().trim().split('\n').map { Base64.getDecoder().decode(it) }
            val rsa = KeyFactory.getInstance("RSA")
            return KeyPair(rsa.generatePublic(X509EncodedKeySpec(pub)), rsa.generatePrivate(PKCS8EncodedKeySpec(priv)))
        }
        val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val encode = Base64.getEncoder()
        runCatching { file.writeText(encode.encodeToString(key.public.encoded) + "\n" + encode.encodeToString(key.private.encoded)) }
        return key
    }
}
