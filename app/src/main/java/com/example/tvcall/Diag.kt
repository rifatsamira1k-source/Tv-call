package com.example.tvcall

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** ক্র্যাশ ও ঘটনার ছোট লগ ফাইলে রাখে, যাতে অ্যাপ ক্র্যাশ করলেও পরে মূল স্ক্রিনে দেখা যায়। */
object Diag {
    private var dir: File? = null
    fun init(c: Context) { dir = c.filesDir }

    @Synchronized fun log(msg: String) {
        try {
            val f = File(dir, "events.txt")
            val old = if (f.exists()) f.readLines().takeLast(25) else emptyList()
            val line = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + " " + msg
            f.writeText((old + line).joinToString("\n"))
        } catch (_: Throwable) { }
    }

    @Synchronized fun saveCrash(t: Throwable, thread: String) {
        try { File(dir, "crash.txt").writeText("[" + thread + "]\n" + Log.getStackTraceString(t).take(2200)) } catch (_: Throwable) { }
    }

    fun events(): String = try { File(dir, "events.txt").readText() } catch (_: Throwable) { "" }
    fun crash(): String = try { File(dir, "crash.txt").readText() } catch (_: Throwable) { "" }
    fun clear() { try { File(dir, "events.txt").delete(); File(dir, "crash.txt").delete() } catch (_: Throwable) { } }
}
