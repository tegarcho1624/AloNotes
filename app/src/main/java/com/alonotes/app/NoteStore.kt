package com.alonotes.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.io.File
import org.json.JSONObject
import java.util.UUID

/**
 * Biblioteca de notas y carpetas. SharedPreferences "notes", clave "items" (JSON):
 * [{"i":id,"p":idCarpetaPadre ("" = raíz),"n":nombre,"f":esCarpeta,"t":fecha ms,
 *   "c":idCategoria ("default" si falta),"fav":esFavorita,
 *   "tr":estáEnLaPapelera,"trr":idDeLoQueSeEliminóJuntoConEste,"td":fechaDeEliminación ms,
 *   "pg":[{"d":"A4","o":"L"|"P","bg":colorARGB}]}]
 * Las categorías están en CategoryStore. JSON corrupto => lista vacía, sin crash.
 *
 * Papelera (borrado suave): [trash] solo marca ("tr") el elemento y todo su contenido; no cambia carpeta, categoría ni archivos, y no
 * borra nada. Todas las consultas públicas ignoran lo marcado (y [get] devuelve null, así que para el resto de la app está "eliminado").
 * Solo [purge] y [emptyTrash] borran de verdad (datos, trazos, capas, imágenes y miniatura), y solo lo que ya está en la papelera.
 */
internal object NoteStore {
    class Item {
        var id = ""
        var parent = ""
        var name = ""
        var folder = false
        var t = 0L
        var pages = JSONArray()
        var categoryId = CategoryStore.DEFAULT_ID
        var isFavorite = false

        /** En la papelera: oculto en toda la app hasta que se restaure o se elimine definitivamente. */
        var isTrashed = false

        /** Id del elemento que el usuario eliminó (él mismo o la carpeta que lo contenía): al restaurar una carpeta vuelve solo lo que se eliminó con ella. */
        var trashRoot = ""

        /** Cuándo se envió a la papelera (ms). */
        var trashedAt = 0L
    }

    /** Resultado de [restore]. */
    enum class RestoreResult { NOT_FOUND, IN_PLACE, TO_ROOT }

    private fun sp(c: Context): SharedPreferences =
        c.getSharedPreferences("notes", Context.MODE_PRIVATE)

    @Synchronized
    private fun load(c: Context): MutableList<Item> {
        val out = ArrayList<Item>()
        try {
            val a = JSONArray(sp(c).getString("items", "[]"))
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val it = Item()
                it.id = o.optString("i")
                it.parent = o.optString("p", "")
                it.name = o.optString("n")
                it.folder = o.optBoolean("f")
                it.t = o.optLong("t")
                it.categoryId = o.optString("c", CategoryStore.DEFAULT_ID).ifEmpty { CategoryStore.DEFAULT_ID }
                it.isFavorite = o.optBoolean("fav", false)
                it.isTrashed = o.optBoolean("tr", false)
                it.trashRoot = o.optString("trr", "")
                it.trashedAt = o.optLong("td", 0L)
                o.optJSONArray("pg")?.let { pg -> it.pages = pg }
                out.add(it)
            }
        } catch (ignored: Exception) {
            // JSON dañado: se parte de una lista vacía y la app sigue funcionando.
        }
        return out
    }

    @Synchronized
    private fun save(c: Context, l: List<Item>, sync: Boolean = false): Boolean {
        try {
            val a = JSONArray()
            for (it in l) {
                val o = JSONObject()
                o.put("i", it.id)
                o.put("p", it.parent)
                o.put("n", it.name)
                o.put("f", it.folder)
                o.put("t", it.t)
                o.put("c", it.categoryId)
                o.put("fav", it.isFavorite)
                if (it.isTrashed) {
                    o.put("tr", true)
                    o.put("trr", it.trashRoot)
                    o.put("td", it.trashedAt)
                }
                o.put("pg", it.pages)
                a.put(o)
            }
            val e = sp(c).edit().putString("items", a.toString())
            if (sync) return e.commit()
            e.apply()
            return true
        } catch (ignored: Exception) {
            // Si no se puede guardar, se conserva el estado anterior.
            return false
        }
    }

    /**
     * Primera vez con categorías: crea "Mis notas" y escribe la categoría "default" en todo lo existente
     * (así los datos viejos no se rompen). Se ejecuta una sola vez.
     */
    @Synchronized
    fun migrate(c: Context) {
        CategoryStore.all(c)
        if (sp(c).getBoolean("cat_migrated", false)) return
        val l = load(c)
        if (l.isNotEmpty()) save(c, l)
        sp(c).edit().putBoolean("cat_migrated", true).apply()
    }

    /** Categoría efectiva: si la guardada ya no existe, cuenta como "default". */
    private fun catOf(x: Item, known: Set<String>): String =
        if (known.contains(x.categoryId)) x.categoryId else CategoryStore.DEFAULT_ID

    /** Clave del orden manual: la carpeta padre o, en la raíz, la categoría ("" para "default", como antes). */
    fun orderKey(parent: String, category: String): String =
        if (parent.isNotEmpty()) parent else if (category == CategoryStore.DEFAULT_ID) "" else "@" + category

    /** ¿Está x dentro de una carpeta archivada (a cualquier nivel)? */
    private fun underArchived(x: Item, byId: Map<String, Item>, arch: Collection<String>): Boolean {
        var p = x.parent
        var guard = 0
        while (p.isNotEmpty() && guard++ < 64) {
            if (arch.contains(p)) return true
            p = byId[p]?.parent ?: return false
        }
        return false
    }

    /** Todas las notas (sin carpetas, a cualquier nivel) de una categoría, las más recientes primero. */
    fun allNotes(c: Context, category: String): List<Item> {
        val known = CategoryStore.ids(c)
        val items = load(c)
        val byId = items.associateBy { it.id }
        val arch = ArchiveStore.ids(c)
        return items.filter { !it.folder && !it.isTrashed && catOf(it, known) == category && !underArchived(it, byId, arch) }
            .sortedByDescending { it.t }
    }

    /**
     * TODAS las notas de la app para la vista "Todas las notas": sin carpetas y de cualquier categoría y carpeta (la jerarquía no cuenta),
     * las más recientes primero. Quedan fuera las de la papelera y las que están dentro de una carpeta archivada (que está oculta de la
     * biblioteca, igual que en Favoritos y en la búsqueda). Las vistas de cada categoría NO usan esto: siguen con [allNotes] y [children].
     */
    fun everyNote(c: Context): List<Item> {
        val items = load(c)
        val byId = items.associateBy { it.id }
        val arch = ArchiveStore.ids(c)
        return items.filter { !it.folder && !it.isTrashed && !underArchived(it, byId, arch) }
            .sortedByDescending { it.t }
    }

    /** Todas las notas (sin carpetas) de cualquier categoría, por nombre: destinos de los enlaces internos. */
    fun notesForLinks(c: Context): List<Item> = load(c).filter { !it.folder && !it.isTrashed }.sortedBy { it.name.lowercase() }

    /** Notas favoritas de todas las categorías, las más recientes primero. */
    fun favorites(c: Context): List<Item> {
        val items = load(c)
        val byId = items.associateBy { it.id }
        val arch = ArchiveStore.ids(c)
        return items.filter { !it.folder && !it.isTrashed && it.isFavorite && !underArchived(it, byId, arch) }
            .sortedByDescending { it.t }
    }

    @Synchronized
    fun setFavorite(c: Context, id: String, value: Boolean) {
        val all = load(c)
        var changed = false
        for (x in all) if (x.id == id && !x.folder && x.isFavorite != value) {
            x.isFavorite = value
            changed = true
        }
        if (changed) save(c, all)
    }

    /** Pasa todo lo de la categoría [from] a [to] (al eliminar una categoría). */
    @Synchronized
    fun reassignCategory(c: Context, from: String, to: String) {
        val all = load(c)
        var changed = false
        for (x in all) if (x.categoryId == from) {
            x.categoryId = to
            changed = true
        }
        if (changed) save(c, all)
    }

    /** Carpetas primero (sin las archivadas), luego notas; orden manual guardado y lo nuevo al final. En la raíz solo la categoría dada. */
    fun children(c: Context, parent: String, category: String = CategoryStore.DEFAULT_ID): List<Item> {
        val known = CategoryStore.ids(c)
        val all = load(c).filter { it.parent == parent && !it.isTrashed && (parent.isNotEmpty() || catOf(it, known) == category) }
        val arch = ArchiveStore.ids(c)
        val saved = OrderStore.get(c, orderKey(parent, category))
        val folders = all.filter { it.folder && !arch.contains(it.id) }.sortedByDescending { it.t }
        val docs = all.filter { !it.folder }.sortedByDescending { it.t }
        return OrderStore.applyOrder(folders, saved) { it.id } + OrderStore.applyOrder(docs, saved) { it.id }
    }

    /** Carpetas archivadas (de cualquier nivel). */
    fun archivedFolders(c: Context): List<Item> {
        val arch = ArchiveStore.ids(c)
        return load(c).filter { it.folder && !it.isTrashed && arch.contains(it.id) }.sortedBy { it.name.lowercase() }
    }

    /** Contenido de una carpeta sin filtrar archivadas (para Archivados). */
    fun contentsOf(c: Context, parent: String): List<Item> =
        load(c).filter { it.parent == parent && !it.isTrashed }.sortedWith(Comparator { x, y ->
            if (x.folder != y.folder) (if (x.folder) -1 else 1) else y.t.compareTo(x.t)
        })

    /** La nota o carpeta [id]; null si no existe o está en la papelera (para el resto de la app, la papelera es "eliminado"). */
    fun get(c: Context, id: String): Item? = load(c).firstOrNull { it.id == id && !it.isTrashed }

    @Synchronized
    fun add(
        c: Context, parent: String, folder: Boolean, name: String?,
        category: String = CategoryStore.DEFAULT_ID, favorite: Boolean = false
    ): Item {
        val all = load(c)
        var nm = name?.trim().orEmpty()
        if (nm.isEmpty()) {
            val n = all.count { it.folder == folder } + 1
            nm = (if (folder) "Carpeta " else "Nota ") + n
        }
        val it = Item()
        it.id = UUID.randomUUID().toString()
        it.parent = parent
        it.name = nm
        it.folder = folder
        it.t = System.currentTimeMillis()
        it.categoryId = category
        it.isFavorite = favorite && !folder
        all.add(it)
        save(c, all)
        return it
    }

    /**
     * Crea una nota con un id ya decidido y sus hojas (importar un proyecto .alont): el id es nuevo, así que nunca pisa otra nota. Sus
     * archivos (trazos, capas, imágenes) ya están en su sitio. [pages] es la lista de hojas del proyecto (tamaño y color de cada una).
     */
    @Synchronized
    fun addImported(
        c: Context, id: String, parent: String, name: String, category: String, favorite: Boolean, pages: JSONArray
    ): Item {
        val all = load(c)
        val it = Item()
        it.id = id
        it.parent = parent
        it.name = name
        it.folder = false
        it.t = System.currentTimeMillis()
        it.categoryId = if (CategoryStore.get(c, category) == null) CategoryStore.DEFAULT_ID else category
        it.isFavorite = favorite
        it.pages = pages
        all.add(it)
        save(c, all)
        return it
    }

    /** Categoría efectiva de un elemento (si la guardada ya no existe, la por defecto). */
    fun effectiveCategory(c: Context, x: Item): String = catOf(x, CategoryStore.ids(c))

    /** Carpetas a las que se puede mover una nota: todas, de cualquier categoría y nivel, menos las archivadas y las que están dentro de una. */
    fun foldersForMove(c: Context): List<Item> {
        val items = load(c)
        val byId = items.associateBy { it.id }
        val arch = ArchiveStore.ids(c)
        return items.filter { it.folder && !it.isTrashed && !arch.contains(it.id) && !underArchived(it, byId, arch) }
    }

    /**
     * Mueve la nota [id] a la carpeta [parent] ("" = raíz de la categoría) de la categoría [category]: cambia su carpeta (parent) y su
     * categoría (categoryId) y guarda. No toca la fecha, el nombre, las hojas ni los archivos de la nota. false si no es una nota.
     */
    @Synchronized
    fun move(c: Context, id: String, parent: String, category: String): Boolean {
        val all = load(c)
        val x = all.firstOrNull { it.id == id && !it.folder && !it.isTrashed } ?: return false
        x.parent = parent
        x.categoryId = category
        save(c, all)
        return true
    }

    @Synchronized
    fun rename(c: Context, id: String, name: String) {
        val all = load(c)
        for (it in all) if (it.id == id) {
            it.name = name.trim()
            it.t = System.currentTimeMillis()
        }
        save(c, all)
    }

    /** [start] y todo lo que cuelga de ellos (a cualquier nivel). */
    private fun subtreeOf(all: List<Item>, start: Set<String>): HashSet<String> {
        val out = HashSet<String>(start)
        var grew = true
        while (grew) {
            grew = false
            for (x in all) if (out.contains(x.parent) && out.add(x.id)) grew = true
        }
        return out
    }

    /** ¿Es [x] (ya en la papelera) lo que el usuario eliminó, y no algo que se fue con una carpeta? Si su origen ya no está en la papelera, también cuenta. */
    private fun isTrashRoot(x: Item, byId: Map<String, Item>): Boolean =
        x.trashRoot.isEmpty() || x.trashRoot == x.id || byId[x.trashRoot]?.isTrashed != true

    /**
     * Eliminar = enviar a la papelera: marca el elemento y, si es carpeta, todo su contenido. NO borra nada ni cambia su carpeta o categoría
     * (así [restore] lo devuelve a su sitio). Lo que ya estaba en la papelera de antes conserva su propio origen.
     */
    @Synchronized
    fun trash(c: Context, id: String) {
        val all = load(c)
        val root = all.firstOrNull { it.id == id } ?: return
        if (root.isTrashed) return
        val sub = subtreeOf(all, setOf(id))
        val now = System.currentTimeMillis()
        for (x in all) if (sub.contains(x.id) && !x.isTrashed) {
            x.isTrashed = true
            x.trashRoot = id
            x.trashedAt = now
        }
        save(c, all)
    }

    /**
     * Saca de la papelera [id] y lo que se eliminó junto con él. Vuelve a su carpeta; si esa carpeta ya no está (sigue en la papelera o se
     * eliminó para siempre) pasa a la raíz de su categoría, para que nunca quede escondido en un lugar inaccesible.
     */
    @Synchronized
    fun restore(c: Context, id: String): RestoreResult {
        val all = load(c)
        val x = all.firstOrNull { it.id == id && it.isTrashed } ?: return RestoreResult.NOT_FOUND
        var toRoot = false
        if (x.parent.isNotEmpty()) {
            val p = all.firstOrNull { it.id == x.parent }
            if (p == null || p.isTrashed) {
                x.parent = ""
                toRoot = true
            }
        }
        for (y in all) if (y.isTrashed && (y.id == x.id || y.trashRoot == x.id)) {
            y.isTrashed = false
            y.trashRoot = ""
            y.trashedAt = 0L
        }
        save(c, all)
        return if (toRoot) RestoreResult.TO_ROOT else RestoreResult.IN_PLACE
    }

    /** Lo que hay en la papelera: lo eliminado por el usuario (no lo que se fue dentro de una carpeta), lo último eliminado primero. */
    fun trashed(c: Context): List<Item> {
        val all = load(c)
        val byId = all.associateBy { it.id }
        return all.filter { it.isTrashed && isTrashRoot(it, byId) }.sortedByDescending { it.trashedAt }
    }

    /** ¿Está [id] en la papelera? */
    fun isTrashed(c: Context, id: String): Boolean = load(c).firstOrNull { it.id == id }?.isTrashed == true

    /** Eliminar definitivamente [id] (debe estar en la papelera) y, si es carpeta, todo su contenido. false si no estaba o no se pudo guardar. */
    @Synchronized
    fun purge(c: Context, id: String): Boolean {
        val all = load(c)
        val root = all.firstOrNull { it.id == id } ?: return false
        if (!root.isTrashed) return false // lo que no está en la papelera nunca se borra de verdad
        return removeForever(c, all, setOf(id))
    }

    /** Vacía la papelera: borra de verdad todo lo que está en ella (y lo que cuelga de ello). true si no había nada o se pudo. */
    @Synchronized
    fun emptyTrash(c: Context): Boolean {
        val all = load(c)
        val start = all.filter { it.isTrashed }.map { it.id }.toSet()
        if (start.isEmpty()) return true
        return removeForever(c, all, start)
    }

    /**
     * El borrado físico (la lógica de siempre): por cada elemento, su ícono, trazos, capas, miniatura, imágenes y marca de archivado.
     * Primero se guarda la lista ya sin ellos (con commit); solo si eso salió bien se borran los archivos, así nunca queda una nota
     * en la lista con sus archivos ya borrados.
     */
    private fun removeForever(c: Context, all: List<Item>, start: Set<String>): Boolean {
        val gone = subtreeOf(all, start)
        if (!save(c, all.filter { !gone.contains(it.id) }, true)) return false
        StrokeStore.flush() // que ninguna escritura pendiente vuelva a crear un archivo ya borrado
        LayerRepository.flush()
        for (g in gone) {
            FolderIconStore.remove(c, g)
            StrokeStore.delete(c, g)
            LayerRepository.delete(c, g)
            ThumbnailGenerator.delete(c, g)
            BackgroundStore.forget(c, BgScope.note(g)) // el fondo de interfaz que tuviera esa nota en el editor
            try {
                File(c.filesDir, "images/" + g).deleteRecursively()
            } catch (ignored: Exception) {
                // Nada que borrar.
            }
            ArchiveStore.set(c, g, false)
        }
        return true
    }

    /** Reemplaza la lista de hojas de la nota (orden y datos de cada hoja). Trazos y capas se guardan aparte, en el mismo orden. */
    @Synchronized
    fun setPages(c: Context, id: String, list: List<JSONObject>) {
        val all = load(c)
        val doc = all.firstOrNull { it.id == id } ?: return
        val arr = JSONArray()
        for (o in list) arr.put(o)
        doc.pages = arr
        doc.t = System.currentTimeMillis()
        save(c, all)
    }

    /** Mueve una hoja de la posición [from] a [to] (0 = la primera). Los trazos y capas se reordenan aparte. */
    @Synchronized
    fun movePage(c: Context, id: String, from: Int, to: Int) {
        val all = load(c)
        val doc = all.firstOrNull { it.id == id } ?: return
        val n = doc.pages.length()
        if (from !in 0 until n || to !in 0 until n || from == to) return
        val l = ArrayList<Any?>()
        for (i in 0 until n) l.add(doc.pages.opt(i))
        l.add(to, l.removeAt(from))
        val arr = JSONArray()
        for (x in l) arr.put(x)
        doc.pages = arr
        doc.t = System.currentTimeMillis()
        save(c, all)
    }

    // Tamaños de las hojas (mm: ancho corto x alto largo) y límites de las medidas personalizadas. Los trazos se guardan con coordenadas
    // de 0 a 655 mm, por eso una hoja no puede medir más de 650.
    private val PRESET_DIMS = arrayOf("A5", "A4", "A3", "A2")
    private val PRESET_MM = arrayOf(
        floatArrayOf(148f, 210f), floatArrayOf(210f, 297f), floatArrayOf(297f, 420f), floatArrayOf(420f, 594f)
    )
    const val CUSTOM_MIN_MM = 50f
    const val CUSTOM_MAX_MM = 650f

    /**
     * [ancho, alto] en mm de la hoja con ese JSON de página. "d": A5, A4, A3 o A2 con "o" (L horizontal, P vertical), o "C"
     * (personalizada) con "w" y "h" exactos en mm (entre [CUSTOM_MIN_MM] y [CUSTOM_MAX_MM]).
     */
    fun pageSize(pg: JSONObject): FloatArray {
        if (pg.optString("d") == "C") {
            val w = pg.optDouble("w", 210.0).toFloat().coerceIn(CUSTOM_MIN_MM, CUSTOM_MAX_MM)
            val h = pg.optDouble("h", 297.0).toFloat().coerceIn(CUSTOM_MIN_MM, CUSTOM_MAX_MM)
            return floatArrayOf(w, h)
        }
        var di = 1
        for (k in PRESET_DIMS.indices) if (PRESET_DIMS[k] == pg.optString("d")) di = k
        val a = PRESET_MM[di][0]
        val b = PRESET_MM[di][1]
        return if (pg.optString("o") != "P") floatArrayOf(maxOf(a, b), minOf(a, b)) else floatArrayOf(minOf(a, b), maxOf(a, b))
    }

    /** Patrón de fondo de la hoja ("bp": 0 ninguno, 1 cuadrícula, 2 puntos, 3 rayas; ver PagePattern). */
    fun pagePattern(pg: JSONObject): Int = pg.optInt("bp", 0).coerceIn(0, 3)

    /**
     * Añade [n] hojas idénticas al final de la nota (mismo tamaño, color y patrón). [dim] = "C" (personalizada) usa [customW] x [customH] mm
     * tal cual; si no, A5, A4, A3 o A2 con [landscape]. [pattern]: 0 ninguno, 1 cuadrícula, 2 puntos, 3 rayas.
     */
    @Synchronized
    fun addPages(
        c: Context, id: String, n: Int, dim: String, landscape: Boolean, bg: Int,
        pattern: Int = 0, customW: Float = 0f, customH: Float = 0f
    ) {
        val all = load(c)
        for (item in all) {
            if (item.id != id) continue
            try {
                for (k in 0 until n) {
                    val o = JSONObject()
                    o.put("d", dim)
                    if (dim == "C") {
                        o.put("w", customW.toDouble())
                        o.put("h", customH.toDouble())
                        o.put("o", if (customW >= customH) "L" else "P") // para quien solo mire la orientación (miniaturas)
                    } else {
                        o.put("o", if (landscape) "L" else "P")
                    }
                    o.put("bg", bg)
                    if (pattern in 1..3) o.put("bp", pattern)
                    item.pages.put(o)
                }
            } catch (ignored: Exception) {
                // No debería ocurrir: son tipos simples.
            }
            item.t = System.currentTimeMillis()
        }
        save(c, all)
    }
}
