package com.keyz.andromeda

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.sqrt

internal fun iconComponent(value: String?): String? {
    if (value != null && (value.startsWith("ComponentInfo{") != value.endsWith('}'))) return null
    val text = value?.removePrefix("ComponentInfo{")?.removeSuffix("}") ?: return null
    val parts = text.split('/')
    if (parts.size != 2 || !ICON_PACKAGE.matches(parts[0])) return null
    val activity = if (parts[1].startsWith('.')) parts[0] + parts[1] else parts[1]
    if (!ICON_ACTIVITY.matches(activity)) return null
    return "${parts[0]}/$activity"
}

private val ICON_PACKAGE = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
private val ICON_ACTIVITY = Regex("[A-Za-z0-9_$]+(?:\\.[A-Za-z0-9_$]+)*")
private val ICON_DRAWABLE = Regex("[A-Za-z_][A-Za-z0-9_]*")

/** Keep only installed packages; package fallback requires a single unambiguous drawable. */
internal class IconPackIndex(private val packages: Set<String>, private val nameLimit: Int = 0) {
    private val exact = LinkedHashMap<String, String>()
    /** Every drawable the mapping names, installed app or not, up to nameLimit: for borrowing and for reading the style. */
    val names = LinkedHashSet<String>()
    private val byPackage = HashMap<String, MutableSet<String>>()
    var entries = 0
        private set

    fun add(component: String?, drawable: String?) {
        val key = iconComponent(component) ?: return
        val name = drawable?.removePrefix("@drawable/")?.takeIf { ICON_DRAWABLE.matches(it) } ?: return
        entries++
        if (names.size < nameLimit) names += name
        val pkg = key.substringBefore('/')
        if (pkg !in packages) return
        exact.putIfAbsent(key, name)
        byPackage.getOrPut(pkg) { HashSet() }.add(name)
    }

    fun resolve(component: String): String? {
        val key = iconComponent(component) ?: return null
        return exact[key] ?: byPackage[key.substringBefore('/')]?.singleOrNull()
    }
}

/** Static ADW-style packs share one reader. No pack-specific packages or launch intents. */
@SuppressLint("DiscouragedApi")
internal object IconPacks {
    private const val XML_LIMIT = 8 * 1024 * 1024
    private const val BITMAP_LIMIT = 8 * 1024 * 1024 // ponytail: shared by all matched icons; per-icon cache if packs get huge
    data class Choice(val pkg: String, val label: String)
    /**
     * One or more packs merged: [icons] holds, for each app, the first pack's icon that has one (or the icon the person
     * borrowed for it). [made] adds look-alikes, drawn in the first pack's [look], for apps no pack covers.
     */
    class Pack(val pkg: String, val label: String, val icons: Map<String, Bitmap>, val look: PackLook? = null) {
        val made = HashMap<String, Bitmap>()
        fun has(component: String) = component in icons
        fun icon(resources: Resources, component: String): Drawable? {
            val bitmap = icons[component] ?: made[component] ?: return null
            val image = BitmapDrawable(resources, bitmap)
            // Thin white or black symbols need a contrasting backing on both light and glass tiles.
            var light = 0.0
            var weight = 0.0
            for (y in 0 until bitmap.height step 4) for (x in 0 until bitmap.width step 4) {
                val c = bitmap.getPixel(x, y)
                val alpha = Color.alpha(c) / 255.0
                light += (Color.red(c) * .2126 + Color.green(c) * .7152 + Color.blue(c) * .0722) / 255 * alpha
                weight += alpha
            }
            if (weight == 0.0 || light / weight in 0.2..0.8) return image
            val back = GradientDrawable().apply {
                setColor(if (light / weight > .8) 0xFF202124.toInt() else 0xFFF1F3F4.toInt())
                cornerRadius = minOf(bitmap.width, bitmap.height) * .12f
                setSize(bitmap.width, bitmap.height)
            }
            return LayerDrawable(arrayOf(back, image))
        }

        /** Pack art that is already banner-shaped (wide), drawn as is; null for square icons. */
        fun banner(resources: Resources, component: String): Drawable? =
            (icons[component] ?: made[component])?.takeIf { it.width * 10 >= it.height * 14 }?.let { BitmapDrawable(resources, it) }
    }

    fun intents() = listOf("org.adw.launcher.THEMES", "org.adw.ActivityStarter.THEMES", "com.novalauncher.THEME",
        "ch.deletescape.lawnchair.ICONPACK").map { Intent(it) } +
        Intent(Intent.ACTION_MAIN).addCategory("com.anddoes.launcher.THEME")

    fun discover(context: Context): List<Choice> {
        val pm = context.packageManager
        return intents().flatMap { pm.queryIntentActivities(it, 0) }.distinctBy { it.activityInfo.packageName }
            .mapNotNull { info ->
                val pkg = info.activityInfo.packageName
                try {
                    read(pm.getResourcesForApplication(pkg), pkg, emptySet())
                    Choice(pkg, info.loadLabel(pm).toString())
                } catch (_: Exception) { null }
            }.sortedBy { it.label.lowercase() }
    }

    fun stamp(context: Context, pkg: String?): String {
        if (pkg == null) return ""
        if (',' in pkg) return order(pkg).joinToString(";") { stamp(context, it) }
        return try {
            val pm = context.packageManager
            if (!pm.getApplicationInfo(pkg, 0).enabled) "$pkg:unavailable"
            else "$pkg:${pm.getPackageInfo(pkg, 0).lastUpdateTime}:${context.resources.displayMetrics.densityDpi}"
        } catch (_: Exception) { "$pkg:unavailable" }
    }

    /** "a,b,c": the packs in the order they are asked for an icon. */
    fun order(value: String?): List<String> = value?.split(',')?.map { it.trim() }?.filter { ICON_PACKAGE.matches(it) }?.distinct().orEmpty()

    /**
     * IO thread only. Each app gets the first pack's icon in [pkgs] that has one; [borrowed] (app component to
     * "pack|drawable") wins over that. Packs that can't be read are skipped; it throws only when none can.
     */
    fun loadAll(context: Context, pkgs: List<String>, components: List<String>, borrowed: Map<String, String>): Pack {
        val pm = context.packageManager
        val wanted = components.distinct()
        val installed = wanted.map { it.substringBefore('/') }.toSet()
        class Source(val pkg: String, val resources: Resources, val index: IconPackIndex)
        val sources = pkgs.mapNotNull { pkg ->
            try {
                if (!pm.getApplicationInfo(pkg, 0).enabled) null
                else pm.getResourcesForApplication(pkg).let { Source(pkg, it, read(it, pkg, installed, if (pkg == pkgs.first()) 400 else 0)) }
            } catch (_: Exception) { null }
        }
        require(sources.isNotEmpty())
        val byPkg = sources.associateBy { it.pkg }
        val matches = wanted.mapNotNull { component ->
            borrowed[component]?.split('|')?.takeIf { it.size == 2 }?.let { (p, name) -> byPkg[p]?.let { return@mapNotNull Triple(component, it, name) } }
            sources.firstNotNullOfOrNull { src -> src.index.resolve(component)?.let { Triple(component, src, it) } }
        }
        val area = minOf(384 * 384, BITMAP_LIMIT / 4 / maxOf(1, matches.size))
        val icons = matches.mapNotNull { (component, src, name) ->
            raster(src.resources, src.pkg, name, area)?.let { component to it }
        }.toMap()
        // The style is read from the main pack only: its matched icons, topped up with others it ships.
        val main = sources.first()
        val own = matches.filter { it.second === main }.mapNotNull { icons[it.first] }.take(12)
        val extra = if (own.size >= 8) emptyList() else main.index.names.asSequence().filterIndexed { i, _ -> i % 7 == 0 }
            .mapNotNull { raster(main.resources, main.pkg, it, 96 * 96) }.take(12 - own.size).toList()
        val look = try { PackLook.read((own + extra).map { b -> small(b) }) } catch (_: Exception) { null }
        extra.forEach { it.recycle() }
        val label = sources.joinToString(" + ") { pm.getApplicationLabel(pm.getApplicationInfo(it.pkg, 0)).toString() }
        return Pack(sources.joinToString(",") { it.pkg }, label, icons, look)
    }

    private fun small(b: Bitmap): Pixels {
        val k = minOf(1f, 96f / maxOf(b.width, b.height))
        val s = if (k < 1f) Bitmap.createScaledBitmap(b, maxOf(1, (b.width * k).toInt()), maxOf(1, (b.height * k).toInt()), true) else b
        val px = IntArray(s.width * s.height).also { s.getPixels(it, 0, s.width, 0, 0, s.width, s.height) }
        return Pixels(s.width, s.height, px).also { if (s !== b) s.recycle() }
    }

    /** IO thread only. Every icon [pkg] draws, by drawable name, for picking one to borrow. */
    fun catalogue(context: Context, pkg: String): List<String> {
        val resources = context.packageManager.getResourcesForApplication(pkg)
        return read(resources, pkg, emptySet(), 100_000).names.sorted()
    }

    /** IO thread only. One of [pkg]'s icons, small, for a list. */
    fun preview(context: Context, pkg: String, name: String): Bitmap? = try {
        raster(context.packageManager.getResourcesForApplication(pkg), pkg, name, 72 * 72)
    } catch (_: Exception) { null }

    private fun raster(resources: Resources, pkg: String, name: String, area: Int): Bitmap? = try {
        val id = resources.getIdentifier(name, "drawable", pkg)
        if (id == 0) null else raster(resources, id, area)
    } catch (_: Exception) { null }

    /** IO thread only. The complete snapshot has at most 8 MB of pixels; wide artwork gets the same area as a square icon. */
    fun load(context: Context, pkg: String, components: List<String>): Pack {
        val pm = context.packageManager
        require(pm.getApplicationInfo(pkg, 0).enabled)
        val resources = pm.getResourcesForApplication(pkg)
        val index = read(resources, pkg, components.map { it.substringBefore('/') }.toSet())
        val matches = components.distinct().mapNotNull { component -> index.resolve(component)?.let { component to it } }
        val area = minOf(384 * 384, BITMAP_LIMIT / 4 / maxOf(1, matches.size))
        val icons = matches.mapNotNull { (component, name) ->
            try {
                val id = resources.getIdentifier(name, "drawable", pkg)
                if (id == 0) null else raster(resources, id, area)?.let { component to it }
            } catch (_: Exception) { null }
        }.toMap()
        return Pack(pkg, pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString(), icons)
    }

    private fun raster(resources: Resources, id: Int, area: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true; inScaled = false }
        BitmapFactory.decodeResource(resources, id, bounds)
        var decoded: Bitmap? = null
        val drawable = if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            if (bounds.outWidth > 8192 || bounds.outHeight > 8192 || bounds.outWidth.toLong() * bounds.outHeight > 32_000_000) return null
            var sample = 1
            while (bounds.outWidth.toLong() / sample * (bounds.outHeight / sample) > area * 4L) sample *= 2
            val bitmap = BitmapFactory.decodeResource(resources, id, BitmapFactory.Options().apply { inSampleSize = sample; inScaled = false }) ?: return null
            decoded = bitmap
            BitmapDrawable(resources, bitmap)
        } else resources.getDrawable(id, null)
        val fallback = sqrt(area.toDouble()).toInt()
        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: fallback
        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: fallback
        val scale = minOf(sqrt(area.toDouble() / (w.toLong() * h)).toFloat(), 960f / maxOf(w, h), 1f)
        val bitmap = Bitmap.createBitmap(maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()), Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(0, 0, bitmap.width, bitmap.height)
            drawable.draw(Canvas(bitmap))
        } finally { decoded?.recycle() }
        return bitmap
    }

    private fun read(resources: Resources, pkg: String, packages: Set<String>, names: Int = 0): IconPackIndex {
        for (type in listOf("xml", "raw", "assets")) try {
            if (type == "assets") return resources.assets.open("appfilter.xml").use { parse(it, packages, names) }
            val id = resources.getIdentifier("appfilter", type, pkg)
            if (id == 0) continue
            if (type == "xml") return resources.getXml(id).use { parse(it, packages, names) }
            return resources.openRawResource(id).use { parse(it, packages, names) }
        } catch (_: Exception) { /* Another supported location can contain a valid mapping. */ }
        throw IllegalArgumentException("No readable static appfilter")
    }

    internal fun parse(input: InputStream, packages: Set<String>, names: Int = 0): IconPackIndex {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(bytes.size() + count <= XML_LIMIT) { "Icon mapping is too large" }
            bytes.write(buffer, 0, count)
        }
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(ByteArrayInputStream(bytes.toByteArray()), null)
        return parse(parser, packages, names)
    }

    internal fun parse(parser: XmlPullParser, packages: Set<String>, names: Int = 0): IconPackIndex {
        val index = IconPackIndex(packages, names)
        var tokens = 0
        var root = false
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            require(++tokens <= 300_000 && parser.depth <= 16) { "Icon mapping is too complex" }
            require(parser.eventType != XmlPullParser.DOCDECL) { "Document declarations are not supported" }
            if (parser.eventType == XmlPullParser.START_TAG) {
                require(parser.attributeCount <= 32)
                for (i in 0 until parser.attributeCount) require(parser.getAttributeValue(i).length <= 2048)
                if (parser.depth == 1) { require(parser.name == "resources"); root = true }
                if (parser.depth == 2 && parser.name == "item") {
                    index.add(parser.getAttributeValue(null, "component"), parser.getAttributeValue(null, "drawable"))
                    require(index.entries <= 100_000)
                }
            }
            parser.nextToken()
        }
        require(root && index.entries > 0) { "No static icon mappings" }
        return index
    }
}
