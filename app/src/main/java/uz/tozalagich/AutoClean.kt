package uz.tozalagich

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Environment
import android.system.Os
import java.io.File
import java.util.zip.ZipFile

/** Eski APK va APK-ZIP fayllarni avtomatik Savatga ko'chiradi. */
object AutoClean {
    private const val JOB_ID = 100
    private const val PREFS = "auto"
    private const val KEY = "on"
    private val skipTop = setOf("Android", ".TozalagichSavat")

    private class Apk(val file: File, val pkg: String, val code: Long, val time: Long)

    fun isOn(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun setOn(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        schedule(ctx)
    }

    /** Yoqilgan bo'lsa kuniga bir marta ishlaydigan vazifa qo'yadi. */
    fun schedule(ctx: Context) {
        val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        if (!isOn(ctx)) {
            js.cancel(JOB_ID)
            return
        }
        if (js.allPendingJobs.any { it.id == JOB_ID }) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, CleanJob::class.java))
            .setPeriodic(24L * 60 * 60 * 1000)
            .setPersisted(true)
            .build()
        js.schedule(job)
    }

    // Fayl telefonga tushgan vaqt (ZIPdan chiqqan faylda eski sana bo'lishi mumkin)
    private fun arrived(f: File): Long {
        val changed = try {
            Os.stat(f.absolutePath).st_ctime * 1000L
        } catch (e: Exception) {
            0L
        }
        return maxOf(f.lastModified(), changed)
    }

    @Suppress("DEPRECATION")
    private fun codeOf(p: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    private fun readApk(ctx: Context, apk: File, source: File): Apk? {
        val p = ctx.packageManager.getPackageArchiveInfo(apk.absolutePath, 0) ?: return null
        return Apk(source, p.packageName, codeOf(p), arrived(source))
    }

    /** Faqat bitta APKdan iborat ZIP (GitHub Actions natijasi) bo'lsa o'qiydi. */
    private fun readZip(ctx: Context, zip: File): Apk? {
        val tmp = File(ctx.cacheDir, "check.apk")
        try {
            ZipFile(zip).use { z ->
                val entries = z.entries().toList().filter { !it.isDirectory }
                val e = entries.singleOrNull() ?: return null
                if (!e.name.lowercase().endsWith(".apk")) return null
                z.getInputStream(e).use { input -> tmp.outputStream().use { input.copyTo(it) } }
            }
            return readApk(ctx, tmp, zip)
        } finally {
            tmp.delete()
        }
    }

    private fun collect(ctx: Context, dir: File, isTop: Boolean, out: MutableList<Apk>) {
        for (f in dir.listFiles() ?: return) {
            if (f.isDirectory) {
                if (!(isTop && f.name in skipTop)) collect(ctx, f, false, out)
                continue
            }
            try {
                val a = when (f.extension.lowercase()) {
                    "apk" -> readApk(ctx, f, f)
                    "zip" -> readZip(ctx, f)
                    else -> null
                }
                if (a != null) out.add(a)
            } catch (e: Exception) {
                // o'qib bo'lmagan faylga tegilmaydi
            }
        }
    }

    /**
     * Eski hisoblanadi:
     * 1) o'rnatilgan versiyadan past;
     * 2) versiyasi o'rnatilgan bilan teng va oxirgi o'rnatishdan oldin telefonga tushgan;
     * 3) ilova o'rnatilmagan bo'lsa, shu ilovaning eng yangi faylidan boshqalari.
     */
    private fun findOld(ctx: Context): List<File> {
        val all = ArrayList<Apk>()
        collect(ctx, Environment.getExternalStorageDirectory(), true, all)
        val old = ArrayList<File>()
        for ((pkg, list) in all.groupBy { it.pkg }) {
            val inst = try {
                ctx.packageManager.getPackageInfo(pkg, 0)
            } catch (e: Exception) {
                null
            }
            if (inst != null) {
                val code = codeOf(inst)
                list.filter { it.code < code || (it.code == code && it.time <= inst.lastUpdateTime) }
                    .forEach { old.add(it.file) }
            } else {
                list.sortedWith(compareByDescending<Apk> { it.code }.thenByDescending { it.time })
                    .drop(1)
                    .forEach { old.add(it.file) }
            }
        }
        return old
    }

    /** Eski fayllarni Savatga ko'chiradi, ko'chganlar sonini qaytaradi. */
    @Synchronized
    fun run(ctx: Context): Int {
        Trash.purgeOld()
        val old = findOld(ctx)
        return if (old.isEmpty()) 0 else Trash.move(ctx, old).size
    }

    fun hasAccess(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager()
        return ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }
}

class CleanJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val ctx = applicationContext
        if (!AutoClean.isOn(ctx) || !AutoClean.hasAccess(ctx)) return false
        Thread {
            try {
                AutoClean.run(ctx)
            } catch (e: Throwable) {
                // keyingi safar qayta uriniladi
            }
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
