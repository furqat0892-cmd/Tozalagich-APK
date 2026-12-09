package uz.tozalagich

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

class Item(
    val file: File,
    val size: Long,
    val title: String,
    val note: String,
    val path: String,
    var checked: Boolean,
    val group: Int = 0,
    val keep: Boolean = false,
    val entry: Trash.Entry? = null
)

class ScanResult(val apks: List<Item>, val dups: List<Item>, val caches: List<Item>)

private class ApkInfo(val f: File, val pkg: String?, val code: Long, val ver: String, val label: String)

object Scanner {
    private val skipTop = setOf("Android", ".TozalagichSavat")
    private val cacheDirs = setOf(
        ".thumbnails", "thumbnails", "cache", ".cache", "temp", "tmp", ".tmp", ".temp", "lost.dir"
    )
    private val cacheExt = setOf("tmp", "temp", "log", "crdownload", "part", "partial", "cache")
    private const val MIN_DUP = 50L * 1024
    private const val HEAD = 64 * 1024
    private val copyRegex = Regex("""(\(\d+\)|\bcopy\b|\bnusxa\b)""", RegexOption.IGNORE_CASE)

    private fun walk(
        dir: File,
        inCache: Boolean,
        isTop: Boolean,
        cancel: () -> Boolean,
        onFile: (File, Boolean) -> Unit
    ) {
        if (cancel()) return
        val children = dir.listFiles() ?: return
        for (c in children) {
            if (cancel()) return
            if (c.isDirectory) {
                if (isTop && c.name in skipTop) continue
                val nowCache = inCache || c.name.lowercase() in cacheDirs
                walk(c, nowCache, false, cancel, onFile)
            } else {
                onFile(c, inCache)
            }
        }
    }

    /** Ichida faqat bitta APK bor ZIP (GitHub Actions natijasi) bo'lsa true. */
    private fun isApkZip(f: File): Boolean {
        if (f.length() > 300L * 1024 * 1024) return false
        return try {
            ZipFile(f).use { z ->
                val e = z.entries().toList().filter { !it.isDirectory }
                e.size == 1 && e[0].name.lowercase().endsWith(".apk")
            }
        } catch (ex: Exception) {
            false
        }
    }

    private fun analyze(ctx: Context, f: File): ApkInfo {
        val pm = ctx.packageManager
        var archive = f
        var tmp: File? = null
        try {
            if (f.extension.lowercase() == "zip") {
                val t = File(ctx.cacheDir, "scan_tmp.apk")
                tmp = t
                ZipFile(f).use { z ->
                    val e = z.entries().toList().first { !it.isDirectory }
                    z.getInputStream(e).use { ins -> t.outputStream().use { ins.copyTo(it) } }
                }
                archive = t
            }
            val pi = pm.getPackageArchiveInfo(archive.absolutePath, 0) ?: return ApkInfo(f, null, 0L, "", "")
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
            var label = ""
            try {
                val ai = pi.applicationInfo
                if (ai != null) {
                    ai.sourceDir = archive.absolutePath
                    ai.publicSourceDir = archive.absolutePath
                    label = ai.loadLabel(pm).toString()
                }
            } catch (e: Throwable) {
                // nom topilmasa fayl nomi ko'rsatiladi
            }
            return ApkInfo(f, pi.packageName, code, pi.versionName ?: "", label)
        } catch (e: Throwable) {
            return ApkInfo(f, null, 0L, "", "")
        } finally {
            tmp?.delete()
        }
    }

    private fun hash(f: File, headOnly: Boolean, cancel: () -> Boolean): String? {
        try {
            val md = MessageDigest.getInstance("MD5")
            FileInputStream(f).use { ins ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                    if (headOnly) break
                    if (cancel()) return null
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            return null
        }
    }

    @Suppress("DEPRECATION")
    fun scan(ctx: Context, progress: (String) -> Unit, cancel: () -> Boolean): ScanResult {
        val root = Environment.getExternalStorageDirectory()
        val apkFiles = ArrayList<File>()
        val cacheFiles = ArrayList<File>()
        val bySize = HashMap<Long, MutableList<File>>()
        var seen = 0

        walk(root, false, true, cancel) { f, inCache ->
            seen++
            if (seen % 300 == 0) progress("Fayllar ko'rilmoqda: $seen")
            val name = f.name
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext == "apk" || (ext == "zip" && isApkZip(f))) {
                apkFiles.add(f)
            } else if (inCache || ext in cacheExt || name.startsWith(".thumbdata")) {
                cacheFiles.add(f)
            } else {
                val len = f.length()
                if (len >= MIN_DUP) bySize.getOrPut(len) { ArrayList() }.add(f)
            }
        }

        // Ilovaning o'z keshi
        val own = listOfNotNull(ctx.cacheDir, ctx.externalCacheDir)
        for (d in own) {
            walk(d, true, false, cancel) { f, _ -> cacheFiles.add(f) }
        }

        // ---------- APK ----------
        progress("APK fayllar tahlil qilinmoqda…")
        val infos = ArrayList<ApkInfo>()
        for (f in apkFiles) {
            if (cancel()) break
            infos.add(analyze(ctx, f))
        }

        val apkItems = ArrayList<Item>()
        for (b in infos.filter { it.pkg == null }) {
            apkItems.add(
                Item(b.f, b.f.length(), b.f.name, "Buzilgan yoki yarim yuklangan APK", b.f.absolutePath, true)
            )
        }
        val valid = infos.filter { it.pkg != null }
        for ((pkg, list) in valid.groupBy { it.pkg!! }) {
            val sorted = list.sortedWith(
                compareByDescending<ApkInfo> { it.code }.thenByDescending { it.f.lastModified() }
            )
            sorted.forEachIndexed { i, a ->
                val name = if (a.label.isNotEmpty()) a.label else a.f.name
                val ver = if (a.ver.isNotEmpty()) " v" + a.ver else ""
                val kind = if (a.f.extension.lowercase() == "zip") " (ZIP)" else ""
                if (i == 0) {
                    val note = if (sorted.size > 1) "Eng yangi versiya, saqlanadi" else "Yagona nusxa, saqlanadi"
                    apkItems.add(Item(a.f, a.f.length(), name + ver + kind, note, a.f.absolutePath, false, 0, true))
                } else {
                    apkItems.add(
                        Item(a.f, a.f.length(), name + ver + kind, "Eski versiya, o'chirish mumkin", a.f.absolutePath, true)
                    )
                }
            }
        }
        apkItems.sortByDescending { it.size }

        // ---------- Dublikatlar ----------
        val dupItems = ArrayList<Item>()
        val waste = HashMap<Int, Long>()
        val candidates = bySize.values.filter { it.size > 1 }
        var gid = 0
        var done = 0
        for (sameSize in candidates) {
            if (cancel()) break
            done++
            progress("Dublikatlar tekshirilmoqda: $done/${candidates.size}")
            val byHead = HashMap<String, MutableList<File>>()
            for (f in sameSize) {
                val h = hash(f, true, cancel) ?: continue
                byHead.getOrPut(h) { ArrayList() }.add(f)
            }
            for (headGroup in byHead.values) {
                if (headGroup.size < 2) continue
                val byFull = HashMap<String, MutableList<File>>()
                for (f in headGroup) {
                    val full = if (f.length() <= HEAD) hash(f, true, cancel) else hash(f, false, cancel)
                    if (full == null) continue
                    byFull.getOrPut(full) { ArrayList() }.add(f)
                }
                for (g in byFull.values) {
                    if (g.size < 2) continue
                    gid++
                    val sorted = g.sortedWith(
                        compareBy<File>(
                            { if (copyRegex.containsMatchIn(it.name)) 1 else 0 },
                            { it.lastModified() },
                            { it.absolutePath.length }
                        )
                    )
                    val keeper = sorted[0]
                    val size = keeper.length()
                    waste[gid] = size * (sorted.size - 1)
                    dupItems.add(
                        Item(keeper, size, keeper.name, "Asl nusxa, saqlanadi", keeper.absolutePath, false, gid, true)
                    )
                    val keepFolder = keeper.parentFile?.name ?: ""
                    for (i in 1 until sorted.size) {
                        val c = sorted[i]
                        dupItems.add(
                            Item(c, size, c.name, "Nusxa (asl nusxa: $keepFolder)", c.absolutePath, true, gid)
                        )
                    }
                }
            }
        }
        val sortedDups = dupItems.sortedWith(
            compareByDescending<Item> { waste[it.group] ?: 0L }
                .thenBy { it.group }
                .thenByDescending { it.keep }
        )

        // ---------- Kesh ----------
        val cacheItems = ArrayList<Item>()
        for (f in cacheFiles) {
            cacheItems.add(Item(f, f.length(), f.name, "Kesh yoki vaqtinchalik fayl", f.absolutePath, true))
        }
        cacheItems.sortByDescending { it.size }

        return ScanResult(apkItems, sortedDups, cacheItems)
    }
}
