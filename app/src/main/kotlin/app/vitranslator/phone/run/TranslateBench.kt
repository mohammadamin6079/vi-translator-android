package app.vitranslator.phone.run

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Debug builds only: ML Kit's translation of a list of lines, timed (to compare with the desktop's
 * offline model). Reads <files>/bench.json ([{"en": …}]), writes bench-out.json
 * ([{"en", "out", "ms"}]); `adb shell am start … --es bench_translate ar`.
 */
object TranslateBench {
    fun run(ctx: Context, lang: String) {
        Thread {
            try {
                val dir = ctx.filesDir
                val rows = JSONArray(File(dir, "bench.json").readText())
                val t0 = System.nanoTime()
                MlTranslate.download(lang)
                Log.i(TAG, "model ready in ${(System.nanoTime() - t0) / 1_000_000} ms")
                MlTranslate.translate(lang, "Warm up.")
                val out = JSONArray()
                for (i in 0 until rows.length()) {
                    val en = rows.getJSONObject(i).getString("en")
                    val t = System.nanoTime()
                    val o = MlTranslate.translate(lang, en)
                    out.put(JSONObject().put("en", en).put("out", o).put("ms", (System.nanoTime() - t) / 1_000_000.0))
                }
                File(dir, "bench-out.json").writeText(out.toString(1))
                Log.i(TAG, "done ${out.length()}")
            } catch (e: Exception) {
                Log.e(TAG, "failed", e)
            }
        }.start()
    }

    /**
     * A game-like picture with [text] as a subtitle, fed to the core as a console's frames would be
     * (as the iOS app's -vitDemoText): read with ML Kit, translated with the service chosen (the free
     * local translator: ML Kit's). `--es demo_text "…"`; the lines show on Home and in the log.
     */
    fun demo(text: String) {
        Thread {
            try {
                val core = app.vitranslator.phone.App.core
                core.prepare("gta6", "ar")
                val bmp = android.graphics.Bitmap.createBitmap(1280, 720, android.graphics.Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(bmp)
                c.drawColor(0xff293345.toInt())
                c.drawRect(0f, 430f, 1280f, 720f, android.graphics.Paint().apply { color = 0xff73594c.toInt() })
                val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = 34f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    textAlign = android.graphics.Paint.Align.CENTER
                }
                p.style = android.graphics.Paint.Style.STROKE
                p.strokeWidth = 6f
                p.color = 0xff000000.toInt()
                c.drawText(text, 640f, 645f, p)
                p.style = android.graphics.Paint.Style.FILL
                p.color = 0xffffffff.toInt()
                c.drawText(text, 640f, 645f, p)
                val buf = java.nio.ByteBuffer.allocate(bmp.byteCount)
                bmp.copyPixelsToBuffer(buf)
                val rgba = buf.array()
                for (i in 0 until 80) {
                    core.processFrame(rgba, 1280, 720)
                    Thread.sleep(250)
                    if (i % 20 == 19) for (l in core.lines(3)) Log.i(TAG, "line: ${l.original} -> ${l.translated}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "demo failed", e)
            }
        }.start()
    }

    /**
     * What the game's pages script reads on every frame in <files>/<dir> (PNG or JPEG), with ML Kit, then
     * with PaddleOCR for the pages' text, written to <files>/<dir>-mlkit.txt and <dir>-paddle.txt (as the
     * desktop's --read-pages, to set them side by side; each frame read by a script just loaded); `--es read_pages frames`.
     */
    fun readPages(ctx: Context, dir: String) {
        Thread {
            try {
                val core = app.vitranslator.phone.App.core as? app.vitranslator.phone.core.RustCore ?: return@Thread
                val frames = File(ctx.filesDir, dir)
                for ((name, paddle) in listOf("mlkit" to false, "paddle" to true)) {
                    val out = core.readPagesFolder(frames.path, paddle, fresh = true)
                    File(ctx.filesDir, "$dir-$name.txt").writeText(out)
                    Log.i(TAG, "read_pages $name: ${out.lineSequence().filter { it.isNotBlank() }.toList().takeLast(2).joinToString(" / ")}")
                }
            } catch (e: Throwable) {
                Log.e(TAG, "read_pages failed", e)
            }
        }.start()
    }

    private const val TAG = "VIT-BENCH"
}
