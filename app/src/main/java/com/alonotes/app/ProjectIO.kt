package com.alonotes.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** El archivo no es un proyecto válido (corrupto, incompleto o de otro tipo). No se hizo ningún cambio. */
internal class InvalidProject(msg: String) : Exception(msg)

/**
 * Exportar e importar una nota completa como un archivo .alont: un .zip con
 *   manifest.json  datos del paquete (formato y versión),
 *   note.json      el JSON principal de la nota (nombre, hojas con su tamaño y color, y el id de origen),
 *   layers.json    el JSON de capas (filesDir/layers/<id>.json),
 *   strokes.bin    los trazos (filesDir/strokes/<id>.bin),
 *   images/        la carpeta de imágenes de esa nota (filesDir/images/<id>/: fotos, stickers pegados e imágenes de fondo).
 * Faltan layers.json, strokes.bin e images/ en una nota sin dibujos ni imágenes; note.json es obligatorio.
 *
 * Duplicar una nota usa la misma maquinaria (ver [duplicate]): copia sus archivos con nombres e ids nuevos y corrige los enlaces a sí misma.
 *
 * Al importar, la nota recibe un id NUEVO y todos sus archivos de imagen y los ids de sus imágenes y textos también, y se corrigen los
 * enlaces internos de la nota a sí misma: así nunca sobrescribe una nota que ya exista (aunque venga de una copia de seguridad o de otra
 * tablet). Todo se prepara primero; si algo falla se deshace lo hecho y la lista de notas no cambia.
 */
internal object ProjectIO {
    const val EXT = ".alont"
    private const val FORMAT = "alont"
    private const val VERSION = 1
    private const val MAX_BYTES = 1_500_000_000L // límite de lo descomprimido (contra archivos .zip maliciosos)
    private const val MAX_ENTRIES = 20000

    /** Nombre de archivo para exportar: el de la nota, sin caracteres que el explorador no admite, y con la extensión .alont. */
    fun fileName(note: String): String {
        val base = note.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").ifEmpty { "Nota" }
        return base + EXT
    }

    // ---------- Exportar ----------

    /** Escribe la nota [item] como proyecto .alont en [out] (que se cierra al terminar). Lanza una excepción si falla. */
    fun export(c: Context, item: NoteStore.Item, out: OutputStream) {
        if (NoteStore.isTrashed(c, item.id)) throw IllegalStateException("la nota está en la Papelera") // lo eliminado no se exporta
        StrokeStore.flush() // lo que aún se esté escribiendo, a disco
        LayerRepository.flush()
        ZipOutputStream(BufferedOutputStream(out)).use { z ->
            val manifest = JSONObject()
            manifest.put("format", FORMAT)
            manifest.put("version", VERSION)
            manifest.put("created", System.currentTimeMillis())
            putBytes(z, "manifest.json", manifest.toString().toByteArray(Charsets.UTF_8))

            val note = JSONObject()
            note.put("i", item.id)
            note.put("n", item.name)
            note.put("t", item.t)
            note.put("pg", item.pages)
            putBytes(z, "note.json", note.toString().toByteArray(Charsets.UTF_8))

            val layers = LayerRepository.pathOf(c, item.id)
            if (layers.isFile) putFile(z, "layers.json", layers)
            val bin = StrokeStore.pathOf(c, item.id)
            if (bin.isFile) putFile(z, "strokes.bin", bin)
            File(c.filesDir, "images/" + item.id).listFiles()?.forEach { f ->
                if (f.isFile) putFile(z, "images/" + f.name, f)
            }
        }
    }

    private fun putBytes(z: ZipOutputStream, name: String, data: ByteArray) {
        z.putNextEntry(ZipEntry(name))
        z.write(data)
        z.closeEntry()
    }

    private fun putFile(z: ZipOutputStream, name: String, f: File) {
        z.putNextEntry(ZipEntry(name))
        FileInputStream(f).use { it.copyTo(z) }
        z.closeEntry()
    }

    // ---------- Importar ----------

    /**
     * Importa el proyecto de [input] como una nota NUEVA dentro de [parent] (carpeta, "" = raíz) y [category]. Devuelve la nota creada.
     * Lanza [InvalidProject] si el archivo está corrupto, no es un proyecto o le falta el JSON principal; en ese caso no queda nada creado.
     */
    fun import(c: Context, input: InputStream, parent: String, category: String, favorite: Boolean): NoteStore.Item {
        val tmp = File(c.cacheDir, "import_" + UUID.randomUUID())
        var newId: String? = null
        try {
            unzip(input, tmp)
            val noteFile = File(tmp, "note.json")
            if (!noteFile.isFile) throw InvalidProject("falta note.json")
            val note = JSONObject(noteFile.readText(Charsets.UTF_8))
            val pages = note.optJSONArray("pg") ?: throw InvalidProject("la nota no tiene hojas")
            for (i in 0 until pages.length()) if (pages.optJSONObject(i) == null) throw InvalidProject("hoja no válida")
            val oldId = note.optString("i")
            val name = note.optString("n").trim().ifEmpty { "Nota importada" }
            val id = UUID.randomUUID().toString()
            newId = id

            // Imágenes: cada archivo con nombre nuevo, en la carpeta de imágenes de la nota nueva
            val names = HashMap<String, String>()
            val imgSrc = File(tmp, "images")
            if (imgSrc.isDirectory) {
                val dst = File(c.filesDir, "images/$id")
                dst.mkdirs()
                imgSrc.listFiles()?.forEach { f ->
                    if (!f.isFile) return@forEach
                    val ext = f.extension
                    val nn = UUID.randomUUID().toString() + if (ext.isEmpty()) "" else ".$ext"
                    f.copyTo(File(dst, nn), true)
                    names[f.name] = nn
                }
            }

            // Capas: con los nombres de imagen nuevos, ids nuevos para imágenes y textos y los enlaces a sí misma corregidos
            val layersFile = File(tmp, "layers.json")
            if (layersFile.isFile) {
                val text = remapLayers(layersFile.readText(Charsets.UTF_8), oldId, id, names)
                val dst = LayerRepository.pathOf(c, id)
                dst.parentFile?.mkdirs()
                dst.writeText(text, Charsets.UTF_8)
            }

            // Trazos: el archivo tal cual (se comprueba su cabecera) y los enlaces a sí misma corregidos
            val bin = File(tmp, "strokes.bin")
            if (bin.isFile) {
                if (!hasStrokeHeader(bin)) throw InvalidProject("trazos no válidos")
                val dst = StrokeStore.pathOf(c, id)
                dst.parentFile?.mkdirs()
                bin.copyTo(dst, true)
                remapStrokeLinks(c, oldId, id)
            }

            // Al final, la nota en la lista (nada se ve hasta que todo lo demás está en su sitio)
            val made = NoteStore.addImported(c, id, parent, name, category, favorite, pages)
            ThumbnailGenerator.request(c, id) // miniatura de la nota importada (en segundo plano; no puede fallar la importación)
            return made
        } catch (e: InvalidProject) {
            undo(c, newId)
            throw e
        } catch (e: Exception) {
            undo(c, newId) // zip corrupto, JSON dañado, disco lleno...
            throw InvalidProject(e.message ?: "archivo no válido")
        } finally {
            try {
                tmp.deleteRecursively()
            } catch (ignored: Exception) {
                // La carpeta temporal está en la caché: Android la limpia.
            }
        }
    }

    /**
     * Duplicar: crea una copia EXACTA e independiente de la nota [src] ("<nombre> (Copia)", en la misma carpeta y categoría). Id nuevo para la
     * nota; cada imagen (también las de fondo) copiada con nombre nuevo a images/<idNuevo>/; el JSON de capas reescrito (nombres de imagen nuevos,
     * ids nuevos para imágenes y textos); el archivo de trazos copiado; las hojas copiadas (otro JSON, no el mismo objeto) y los enlaces internos
     * de la nota a sus propias hojas ("idViejo|hoja"), en imágenes, textos y trazos, apuntando a las hojas de la copia. Así dibujar en la copia no
     * toca la original. Si algo falla se deshace lo creado y se lanza la excepción (la lista no cambia). La copia no es favorita.
     */
    fun duplicate(c: Context, src: NoteStore.Item): NoteStore.Item {
        if (NoteStore.isTrashed(c, src.id)) throw IllegalStateException("la nota está en la Papelera")
        StrokeStore.flush() // lo que aún se esté escribiendo, a disco, antes de copiar
        LayerRepository.flush()
        val id = UUID.randomUUID().toString()
        var ok = false
        try {
            val names = HashMap<String, String>()
            val imgSrc = File(c.filesDir, "images/" + src.id)
            if (imgSrc.isDirectory) {
                val dst = File(c.filesDir, "images/$id")
                dst.mkdirs()
                imgSrc.listFiles()?.forEach { f ->
                    if (!f.isFile) return@forEach
                    val ext = f.extension
                    val nn = UUID.randomUUID().toString() + if (ext.isEmpty()) "" else ".$ext"
                    f.copyTo(File(dst, nn), true)
                    names[f.name] = nn
                }
            }
            val layers = LayerRepository.pathOf(c, src.id)
            if (layers.isFile) {
                val dst = LayerRepository.pathOf(c, id)
                dst.parentFile?.mkdirs()
                dst.writeText(remapLayers(layers.readText(Charsets.UTF_8), src.id, id, names), Charsets.UTF_8)
            }
            val bin = StrokeStore.pathOf(c, src.id)
            if (bin.isFile) {
                val dst = StrokeStore.pathOf(c, id)
                dst.parentFile?.mkdirs()
                bin.copyTo(dst, true)
                remapStrokeLinks(c, src.id, id)
            }
            val made = NoteStore.addImported(
                c, id, src.parent, src.name + " (Copia)", src.categoryId, false, JSONArray(src.pages.toString())
            )
            ok = true
            ThumbnailGenerator.copyOrRequest(c, src.id, id) // la copia tiene la misma primera hoja: se copia la miniatura (o se genera)
            return made
        } finally {
            if (!ok) undo(c, id)
        }
    }

    /** Deshace una importación a medias: borra lo que se haya creado para el id nuevo. */
    private fun undo(c: Context, id: String?) {
        if (id == null) return
        try {
            StrokeStore.delete(c, id)
            LayerRepository.delete(c, id)
            File(c.filesDir, "images/$id").deleteRecursively()
        } catch (ignored: Exception) {
            // Lo que quede suelto se limpia al abrir la nota o no estorba (el id es nuevo).
        }
    }

    /** Descomprime sin salirse de [dest] (rutas con ".." se rechazan) y con límites de cantidad y de tamaño. */
    private fun unzip(input: InputStream, dest: File) {
        dest.mkdirs()
        val root = dest.canonicalPath + File.separator
        var count = 0
        var total = 0L
        ZipInputStream(BufferedInputStream(input)).use { z ->
            var e = z.nextEntry
            while (e != null) {
                val out = File(dest, e.name)
                if (!out.canonicalPath.startsWith(root)) throw InvalidProject("ruta no válida")
                if (++count > MAX_ENTRIES) throw InvalidProject("demasiados archivos")
                if (e.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fo ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = z.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_BYTES) throw InvalidProject("archivo demasiado grande")
                            fo.write(buf, 0, n)
                        }
                    }
                }
                z.closeEntry()
                e = z.nextEntry
            }
        }
        if (count == 0) throw InvalidProject("no es un archivo .zip")
    }

    private fun hasStrokeHeader(f: File): Boolean {
        return try {
            FileInputStream(f).use { s ->
                val b = ByteArray(4)
                if (s.read(b) != 4) return false
                val magic = ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or
                    ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
                magic == 0x414C4E31 || magic == 0x414C4E32 // "ALN1" o "ALN2"
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Reescribe el JSON de capas para la nota nueva: nombre nuevo de cada archivo de imagen ([names]) y de la imagen de fondo de cada hoja,
     * ids nuevos para las imágenes y los textos, y los enlaces internos que apuntaban a la propia nota ("idViejo|hoja") ahora a la nueva.
     */
    private fun remapLayers(text: String, oldId: String, newId: String, names: Map<String, String>): String {
        val root = JSONObject(text)
        val pages = root.optJSONArray("pages") ?: throw InvalidProject("capas no válidas")
        for (p in 0 until pages.length()) {
            val page = pages.getJSONObject(p)
            remapEach(page.optJSONArray("images")) { o ->
                o.put("id", UUID.randomUUID().toString())
                val f = o.optString("file")
                o.put("file", names[f] ?: f)
                remapLink(o, oldId, newId)
            }
            remapEach(page.optJSONArray("texts")) { o ->
                o.put("id", UUID.randomUUID().toString())
                remapLink(o, oldId, newId)
            }
            val bg = page.optString("backgroundImagePath")
            if (bg.isNotEmpty() && !page.isNull("backgroundImagePath")) page.put("backgroundImagePath", names[bg] ?: bg)
        }
        return root.toString()
    }

    /** Recorre una lista de listas de objetos JSON (una lista por capa). */
    private fun remapEach(perLayer: JSONArray?, run: (JSONObject) -> Unit) {
        if (perLayer == null) return
        for (i in 0 until perLayer.length()) {
            val arr = perLayer.optJSONArray(i) ?: continue
            for (k in 0 until arr.length()) arr.optJSONObject(k)?.let(run)
        }
    }

    private fun remapLink(o: JSONObject, oldId: String, newId: String) {
        val ld = o.optString("ld")
        if (o.optInt("lt") == ImageItem.LINK_INTERNAL && oldId.isNotEmpty() && ld.startsWith("$oldId|")) {
            o.put("ld", newId + ld.substring(oldId.length))
        }
    }

    /** Los trazos con enlace interno a la propia nota ("idViejo|hoja") pasan a apuntar a la nota nueva. Solo reescribe el archivo si hay alguno. */
    private fun remapStrokeLinks(c: Context, oldId: String, newId: String) {
        if (oldId.isEmpty()) return
        val doc = StrokeStore.load(c, newId)
        LayerRepository.applyTo(c, newId, doc) // los trazos vuelven a su capa (el orden se conserva al guardar)
        var changed = false
        for (pl in doc.pages) for (ly in pl.layers) {
            for (i in ly.canvas.indices) {
                val s = ly.canvas[i]
                if (s.linkType == ImageItem.LINK_INTERNAL && s.linkData.startsWith("$oldId|")) {
                    ly.canvas[i] = s.copyWith(linkData = newId + s.linkData.substring(oldId.length))
                    changed = true
                }
            }
        }
        if (changed) {
            StrokeStore.saveAsync(c, newId, doc)
            StrokeStore.flush()
        }
    }
}
