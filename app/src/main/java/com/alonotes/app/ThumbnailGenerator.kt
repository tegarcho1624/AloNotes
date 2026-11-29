package com.alonotes.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Miniaturas de la biblioteca: un PNG pequeño de la PRIMERA hoja de cada nota en filesDir/thumbnails/<idNota>.png.
 *
 * No toca el editor: la miniatura se dibuja en un hilo aparte, leyendo la nota desde el disco (trazos y capas ya guardados, como hace
 * el gestor de páginas), con objetos propios que nada comparten con los del editor. El editor solo avisa [request] al salir (onPause).
 * Se escribe a un archivo temporal y se renombra, así la biblioteca nunca lee un PNG a medias. Nunca lanza excepciones.
 *
 * Una miniatura está al día si es más nueva que el archivo de trazos, el de capas y la fecha de la nota; si lo está, [request] no hace nada.
 */
internal object ThumbnailGenerator {
    private const val MAX_PX = 420f // lado mayor de la miniatura (igual que las del gestor de páginas)

    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val pending = HashSet<String>()

    /** Lo pone la biblioteca mientras está visible: avisa (en el hilo principal) de que la miniatura de la nota [id] cambió. */
    @Volatile
    var onUpdated: ((String) -> Unit)? = null

    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private fun dir(c: Context) = File(c.filesDir, "thumbnails")

    fun file(c: Context, id: String) = File(dir(c), "$id.png")

    /** El bitmap de la miniatura de la nota [id], o null si no hay (se usa el cuadro de siempre). Con caché: solo se decodifica si el archivo cambió. */
    fun load(c: Context, id: String): Bitmap? {
        return try {
            val f = file(c, id)
            if (!f.isFile) return null
            val key = id + "@" + f.lastModified() + "@" + f.length()
            cache.get(key)?.let { return it }
            val bm = BitmapFactory.decodeFile(f.path)
            if (bm != null) cache.put(key, bm)
            bm
        } catch (e: Throwable) {
            null
        }
    }

    /** Pide (en segundo plano) que la miniatura de la nota [id] esté al día. Barato: si ya lo está, no dibuja nada. */
    fun request(c: Context, id: String) {
        val app = c.applicationContext
        synchronized(pending) {
            if (!pending.add(id)) return // ya hay una petición esperando turno
        }
        try {
            exec.execute {
                synchronized(pending) { pending.remove(id) }
                val changed = try {
                    generate(app, id, false)
                } catch (e: Throwable) {
                    false
                }
                if (changed) main.post { onUpdated?.invoke(id) }
            }
        } catch (e: Throwable) {
            synchronized(pending) { pending.remove(id) }
        }
    }

    /**
     * Duplicar: si la miniatura de [srcId] está al día se copia tal cual a [dstId]; si no, se pide generar la de la copia.
     * Llamar después de crear la nota nueva y sus archivos. No lanza excepciones.
     */
    fun copyOrRequest(c: Context, srcId: String, dstId: String) {
        try {
            val src = file(c, srcId)
            val item = NoteStore.get(c, srcId)
            if (item != null && src.isFile && isFresh(c, srcId, item)) {
                dir(c).mkdirs()
                val tmp = File(dir(c), "$dstId.tmp")
                src.copyTo(tmp, true)
                val dst = file(c, dstId)
                if (!tmp.renameTo(dst)) {
                    dst.delete()
                    if (!tmp.renameTo(dst)) {
                        tmp.delete()
                        request(c, dstId)
                    }
                }
                return
            }
        } catch (e: Throwable) {
            // Si no se pudo copiar, se genera.
        }
        request(c, dstId)
    }

    /** Borra la miniatura de la nota [id] (al eliminar la nota). */
    fun delete(c: Context, id: String) {
        try {
            file(c, id).delete()
            File(dir(c), "$id.tmp").delete()
        } catch (e: Throwable) {
            // Nada que borrar.
        }
    }

    // ---------- Interior ----------

    private fun isFresh(c: Context, id: String, item: NoteStore.Item): Boolean {
        val out = file(c, id)
        if (!out.isFile) return false
        val newest = max(
            max(StrokeStore.pathOf(c, id).lastModified(), LayerRepository.pathOf(c, id).lastModified()),
            item.t
        )
        return out.lastModified() > newest
    }

    /** Dibuja y guarda la miniatura de [id] (hilo secundario). true si se escribió una nueva. */
    private fun generate(c: Context, id: String, force: Boolean): Boolean {
        val item = NoteStore.get(c, id) ?: return false
        if (item.folder) return false
        val first = item.pages.optJSONObject(0) ?: return false

        StrokeStore.flush() // lo que el editor aún esté escribiendo, a disco
        LayerRepository.flush()
        if (!force && isFresh(c, id, item)) return false

        val sz = NoteStore.pageSize(first)
        val spec = PageViewport.Spec(sz[0], sz[1], first.optInt("bg", 0xFFFFFFFF.toInt()), NoteStore.pagePattern(first))
        val d = StrokeStore.load(c, id)
        LayerRepository.applyTo(c, id, d)
        val bm = render(spec, d.page(0))

        try {
            val folder = dir(c)
            folder.mkdirs()
            val tmp = File(folder, "$id.tmp")
            FileOutputStream(tmp).use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }
            // Si la nota se borró mientras se dibujaba, no se deja un PNG suelto.
            if (NoteStore.get(c, id) == null) {
                tmp.delete()
                return false
            }
            val out = file(c, id)
            if (!tmp.renameTo(out)) {
                out.delete()
                if (!tmp.renameTo(out)) {
                    tmp.delete()
                    return false
                }
            }
            return true
        } finally {
            bm.recycle()
        }
    }

    /**
     * Dibuja la hoja (color, patrón, imagen de fondo y, por capa visible: imágenes, textos y trazos) en un bitmap pequeño. Es el mismo dibujo
     * de las miniaturas del gestor de páginas, con una diferencia: las imágenes se decodifican aquí mismo (sin la caché de ImageUtil) y se
     * liberan al terminar, para no desplazar de esa caché lo que el editor esté usando.
     */
    private fun render(spec: PageViewport.Spec, pl: PageLayers): Bitmap {
        val k = MAX_PX / max(spec.wMm, spec.hMm)
        val w = (spec.wMm * k).roundToInt().coerceAtLeast(1)
        val h = (spec.hMm * k).roundToInt().coerceAtLeast(1)
        val bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bm)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val pen = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = spec.bg
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        if (spec.pattern != 0) PagePattern.draw(c, spec.wMm, spec.hMm, w.toFloat() / spec.wMm, spec.pattern, spec.bg)
        val bgf = pl.backgroundFile
        val bgBm = if (bgf != null) decode(bgf.path, 640) else null
        if (bgBm != null) {
            c.drawBitmap(bgBm, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), paint)
            bgBm.recycle()
        }
        for (ly in pl.layers) {
            if (!ly.isVisible) continue
            val sc = LayerBlend.begin(c, ly, w.toFloat(), h.toFloat())
            val n = c.save()
            c.clipRect(0f, 0f, w.toFloat(), h.toFloat())
            for (im in ly.items) {
                val src = decode(im.file.path, 512) ?: continue
                im.drawBitmap(c, k, src)
                src.recycle()
            }
            for (t in ly.texts) t.draw(c, k) { }
            c.restoreToCount(n)
            for (s in ly.canvas) StrokeRender.draw(c, s, k, pen)
            if (sc >= 0) c.restoreToCount(sc)
        }
        return bm
    }

    /** Lee una imagen reducida a [maxPx] (sin caché). null si falla. */
    private fun decode(path: String, maxPx: Int): Bitmap? {
        return try {
            val o = BitmapFactory.Options()
            o.inJustDecodeBounds = true
            BitmapFactory.decodeFile(path, o)
            if (o.outWidth <= 0 || o.outHeight <= 0) return null
            var s = 1
            while (o.outWidth / (s * 2) >= maxPx || o.outHeight / (s * 2) >= maxPx) s *= 2
            val o2 = BitmapFactory.Options()
            o2.inSampleSize = s
            BitmapFactory.decodeFile(path, o2)
        } catch (e: Throwable) {
            null
        }
    }
}
