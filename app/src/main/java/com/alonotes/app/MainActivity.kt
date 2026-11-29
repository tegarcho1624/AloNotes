package com.alonotes.app

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Outline
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.Toast
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Biblioteca "Mis notas": carpetas y notas en cuadrícula, menú flotante (+) y ajustes.
 * Toque largo + arrastre reordena (carpetas con carpetas, notas con notas); toque largo
 * sin mover sobre una carpeta abre su menú (icono, archivar). Fondo propio (BgScope.LIBRARY).
 */
class MainActivity : Activity() {
    private companion object {
        const val REQ_ICON = 21
        const val REQ_EXPORT = 22
        const val REQ_IMPORT = 23
    }

    private var folderId = ""
    private var categoryId = CategoryStore.DEFAULT_ID
    private var viewMode = ViewMode.MODO_CARPETAS
    private lateinit var drawerPanel: DrawerPanel
    private val items = ArrayList<NoteStore.Item>()
    private lateinit var rv: RecyclerView
    private lateinit var glm: GridLayoutManager
    private lateinit var adapter: Adapter
    private lateinit var crumb: LinearLayout
    private lateinit var scrim: View
    private lateinit var fabMenu: View
    private lateinit var fab: View
    private lateinit var bgLayer: BackgroundLayer
    private lateinit var drawer: SideDrawerLayout
    private lateinit var touch: ItemTouchHelper
    private var themeVer = 0
    private var pendingIconFolder: String? = null
    private var pendingExport: NoteStore.Item? = null // nota que se está exportando (mientras el usuario elige dónde guardarla)
    private var dragging = false
    private var moved = false
    private var dragged: NoteStore.Item? = null
    private val fmt = SimpleDateFormat("EEE dd MMM, HH:mm", Locale("es"))

    private fun dp(v: Number) = UiKit.dp(this, v)
    /** El botón "Atrás" de la cuadrícula solo existe dentro de una carpeta en el modo de carpetas. */
    private fun hasBack() = viewMode == ViewMode.MODO_CARPETAS && folderId.isNotEmpty()
    private fun off() = if (hasBack()) 1 else 0

    /** Lo que pide el menú lateral: cambiar de categoría o de modo de vista. */
    private val host = object : DrawerHost {
        override val currentCategoryId: String get() = categoryId
        override val mode: ViewMode get() = viewMode

        override fun onSelectCategory(id: String) {
            categoryId = id
            viewMode = ViewMode.MODO_CARPETAS
            folderId = ""
            refresh()
        }

        override fun onSelectAll() {
            viewMode = ViewMode.MODO_TODAS_LAS_NOTAS
            folderId = ""
            refresh()
        }

        override fun onSelectFavorites() {
            viewMode = ViewMode.MODO_FAVORITOS
            folderId = ""
            refresh()
        }

        override fun onCategoriesChanged() = refresh()
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        ThemeUtils.applyTo(this)
        themeVer = ThemeUtils.version()
        NoteStore.migrate(this)
        if (b != null) {
            folderId = b.getString("folder") ?: ""
            categoryId = b.getString("cat") ?: CategoryStore.DEFAULT_ID
            viewMode = try {
                ViewMode.valueOf(b.getString("mode") ?: "")
            } catch (e: Exception) {
                ViewMode.MODO_CARPETAS
            }
        }
        val ink = getColor(R.color.ink)
        val hi = ThemeUtils.accentHi(this)

        val root = FrameLayout(this)
        bgLayer = BackgroundLayer(this, BgScope.LIBRARY)
        root.addView(bgLayer, FrameLayout.LayoutParams(-1, -1))
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        root.addView(col, FrameLayout.LayoutParams(-1, -1))

        // Barra superior
        val bar = LinearLayout(this)
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(getColor(R.color.sf))
        bar.setPadding(dp(8), 0, dp(8), 0)
        bar.addView(UiKit.iconBtn(this, Icons.MENU, hi, 48, 24) { drawer.open() }, UiKit.box(this, 48))
        crumb = LinearLayout(this)
        crumb.gravity = Gravity.CENTER_VERTICAL
        crumb.setPadding(dp(8), 0, 0, 0)
        bar.addView(crumb, LinearLayout.LayoutParams(0, -2, 1f))
        for (t in intArrayOf(Icons.SORT, Icons.SEARCH)) {
            bar.addView(UiKit.iconBtn(this, t, hi, 48, 24) { UiKit.soon(this) }, UiKit.box(this, 48))
        }
        bar.addView(
            UiKit.iconBtn(this, Icons.GEAR, hi, 48, 24) { startActivity(Intent(this, SettingsActivity::class.java)) },
            UiKit.box(this, 48)
        )
        col.addView(bar, LinearLayout.LayoutParams(-1, dp(56)))
        val line = View(this)
        line.setBackgroundColor(getColor(R.color.ln))
        col.addView(line, LinearLayout.LayoutParams(-1, dp(1)))

        // Cuadrícula
        rv = RecyclerView(this)
        rv.clipToPadding = false
        rv.setPadding(dp(16), dp(12), dp(16), dp(110))
        glm = GridLayoutManager(this, spanCount())
        glm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (hasBack() && position == 0) glm.spanCount else 1
        }
        rv.layoutManager = glm
        adapter = Adapter()
        rv.adapter = adapter
        touch = ItemTouchHelper(dragCallback)
        touch.attachToRecyclerView(rv)
        col.addView(rv, LinearLayout.LayoutParams(-1, 0, 1f))

        // Menú flotante (+)
        scrim = View(this)
        scrim.setBackgroundColor(getColor(R.color.scrim))
        scrim.visibility = View.GONE
        scrim.setOnClickListener { toggleMenu(false) }
        root.addView(scrim, FrameLayout.LayoutParams(-1, -1))

        val menu = LinearLayout(this)
        menu.orientation = LinearLayout.VERTICAL
        menu.gravity = Gravity.END
        menu.addView(fabRow("Nuevo documento", Icons.DOC) { newDocument() })
        menu.addView(fabRow("Importar documento", Icons.PDF) {
            toggleMenu(false)
            startImport()
        })
        menu.addView(fabRow("Crear carpeta", Icons.FOLDER) { newFolder() })
        menu.addView(fabRow("Cerrar menú", Icons.CLOSE) { toggleMenu(false) })
        menu.visibility = View.GONE
        fabMenu = menu
        val mp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END)
        mp.setMargins(0, 0, dp(20), dp(20))
        root.addView(menu, mp)

        fab = circle(Icons.PLUS)
        fab.setOnClickListener {
            // Carpetas: menú (documento/carpeta). Listas planas: crea una nota directamente.
            if (viewMode == ViewMode.MODO_CARPETAS) toggleMenu(true) else newDocument()
        }
        val fp = FrameLayout.LayoutParams(dp(60), dp(60), Gravity.BOTTOM or Gravity.END)
        fp.setMargins(0, 0, dp(20), dp(20))
        root.addView(fab, fp)

        // Menú lateral: botón de tres rayas o deslizar desde la izquierda
        val panelW = minOf(dp(320), (resources.displayMetrics.widthPixels * 0.85f).toInt())
        drawer = SideDrawerLayout(this, panelW)
        drawerPanel = DrawerPanel(this, drawer, host)
        drawer.setup(root, drawerPanel.view)
        setContentView(drawer)
    }

    private fun spanCount(): Int =
        maxOf(2, resources.displayMetrics.widthPixels / dp(180))

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        glm.spanCount = spanCount()
    }

    override fun onSaveInstanceState(o: Bundle) {
        super.onSaveInstanceState(o)
        o.putString("folder", folderId)
        o.putString("cat", categoryId)
        o.putString("mode", viewMode.name)
    }

    override fun onResume() {
        super.onResume()
        if (themeVer != ThemeUtils.version()) {
            recreate()
            return
        }
        bgLayer.refresh()
        // Antes de refresh(): si una miniatura termina justo ahora, o ya está en disco o llega este aviso (nunca se pierde).
        ThumbnailGenerator.onUpdated = { id ->
            if (!isFinishing && ::adapter.isInitialized) {
                val pos = items.indexOfFirst { it.id == id }
                if (pos >= 0) adapter.notifyItemChanged(pos + off())
            }
        }
        refresh()
    }

    override fun onPause() {
        ThumbnailGenerator.onUpdated = null
        bgLayer.pause()
        super.onPause()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (drawer.isOpen) drawer.close()
        else if (fabMenu.visibility == View.VISIBLE) toggleMenu(false)
        else if (hasBack()) goUp()
        else if (viewMode != ViewMode.MODO_CARPETAS) {
            viewMode = ViewMode.MODO_CARPETAS
            refresh()
        }
        else super.onBackPressed()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val uri = data?.data
        if (req == REQ_EXPORT) {
            val note = pendingExport
            pendingExport = null
            if (res == RESULT_OK && uri != null && note != null) doExport(note, uri)
            return
        }
        if (req == REQ_IMPORT) {
            if (res == RESULT_OK && uri != null) doImport(uri)
            return
        }
        val id = pendingIconFolder
        if (req == REQ_ICON && res == RESULT_OK && uri != null && id != null) {
            FolderMenu.applyIcon(this, id, uri) { refresh() }
        }
        pendingIconFolder = null
    }

    // ---------- Mover y duplicar notas ----------

    /**
     * Mover: lista de destinos (cada categoría y cada carpeta, de cualquier categoría y nivel, con sangría según la carpeta madre) sin la
     * ubicación actual de la nota. Al elegir uno se cambia la carpeta y la categoría de la nota, se guarda y se refresca la pantalla.
     */
    private fun showMoveDialog(note: NoteStore.Item) {
        val ink = getColor(R.color.ink)
        val curParent = note.parent
        val curCat = NoteStore.effectiveCategory(this, note)
        val folders = NoteStore.foldersForMove(this)
        val byParent = HashMap<String, MutableList<NoteStore.Item>>()
        for (f in folders) byParent.getOrPut(f.parent) { ArrayList() }.add(f)
        for (v in byParent.values) v.sortBy { it.name.lowercase() }
        val ref = DlgRef()
        val rows = LinearLayout(this)
        rows.orientation = LinearLayout.VERTICAL
        var count = 0

        fun addRow(icon: Int, label: String, depth: Int, color: Int, category: String, parent: String) {
            val r = UiKit.sheetRow(this, icon, label, color, ref) {
                if (NoteStore.move(this, note.id, parent, category)) {
                    refresh()
                    Toast.makeText(this, "Nota movida a «" + label + "»", Toast.LENGTH_SHORT).show()
                }
            }
            r.setPadding(r.paddingLeft + dp(18 * depth), r.paddingTop, r.paddingRight, r.paddingBottom)
            rows.addView(r)
            count++
        }

        fun addFolders(parent: String, category: String, depth: Int) {
            for (f in byParent[parent].orEmpty()) {
                if (parent.isEmpty() && NoteStore.effectiveCategory(this, f) != category) continue
                if (f.id != curParent) addRow(Icons.FOLDER, f.name, depth, ink, category, f.id) // la ubicación actual no se muestra
                addFolders(f.id, category, depth + 1)
            }
        }

        for (cat in CategoryStore.all(this)) {
            if (!(curParent.isEmpty() && curCat == cat.id)) addRow(Icons.FOLDER, cat.nombre, 0, ThemeUtils.accentHi(this), cat.id, "")
            addFolders("", cat.id, 1)
        }
        if (count == 0) {
            Toast.makeText(this, "No hay otro destino", Toast.LENGTH_SHORT).show()
            return
        }
        val l = UiKit.vbox(this, 12)
        val title = UiKit.text(this, "Mover «" + note.name + "» a…", 17, ink)
        title.setSingleLine(true)
        title.ellipsize = TextUtils.TruncateAt.END
        title.setPadding(dp(14), dp(8), dp(14), dp(8))
        l.addView(title)
        val scroll = ScrollView(this)
        scroll.addView(rows)
        val h = minOf(count * dp(52) + dp(8), (resources.displayMetrics.heightPixels * 0.6f).toInt())
        l.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h))
        ref.d = UiKit.show(this, l, true)
    }

    /**
     * Duplicar: copia exacta e independiente de la nota ("<nombre> (Copia)"), con la misma maquinaria del importador de proyectos
     * ([ProjectIO.duplicate]): id nuevo, archivos copiados con nombres nuevos y enlaces a sus propias hojas corregidos.
     */
    private fun duplicateNote(note: NoteStore.Item) {
        Toast.makeText(this, "Duplicando…", Toast.LENGTH_SHORT).show()
        Thread {
            var ok = false
            try {
                ProjectIO.duplicate(this, note)
                ok = true
            } catch (e: Exception) {
                ok = false
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (ok) refresh()
                Toast.makeText(this, if (ok) "Nota duplicada" else "No se pudo duplicar la nota", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    // ---------- Exportar e importar proyectos (.alont) ----------

    /**
     * Exportar proyecto: abre el explorador de archivos del sistema para elegir dónde guardar "<nota>.alont". (La app usa Activity simple,
     * sin androidx.activity, así que no hay ActivityResultContracts: es el mismo selector del sistema, ACTION_CREATE_DOCUMENT, con
     * startActivityForResult. El tipo es "octet-stream" para que el sistema no le añada otra extensión.)
     */
    private fun startExport(note: NoteStore.Item) {
        pendingExport = note
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "application/octet-stream"
        i.putExtra(Intent.EXTRA_TITLE, ProjectIO.fileName(note.name))
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_EXPORT)
    }

    /** Empaqueta la nota en el archivo elegido (en segundo plano) y avisa del resultado. */
    private fun doExport(note: NoteStore.Item, uri: android.net.Uri) {
        Toast.makeText(this, "Exportando…", Toast.LENGTH_SHORT).show()
        Thread {
            var ok = false
            try {
                val out = contentResolver.openOutputStream(uri, "w")
                if (out != null) {
                    ProjectIO.export(this, note, out)
                    ok = true
                }
            } catch (e: Exception) {
                ok = false
            }
            if (!ok) {
                try {
                    android.provider.DocumentsContract.deleteDocument(contentResolver, uri) // no deja un archivo a medias
                } catch (ignored: Exception) {
                    // Si no se puede borrar, el usuario lo verá en el explorador.
                }
            }
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (ok) "Proyecto exportado" else "No se pudo exportar el proyecto",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }.start()
    }

    /**
     * Importar documento: abre el explorador de archivos para elegir un .alont (o un .zip). El sistema no puede filtrar por una extensión
     * propia, así que se muestran los archivos en general y el contenido decide si es un proyecto válido.
     */
    private fun startImport() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        i.putExtra(
            Intent.EXTRA_MIME_TYPES,
            arrayOf("application/octet-stream", "application/zip", "application/x-zip-compressed")
        )
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_IMPORT)
    }

    /**
     * Importa el proyecto elegido como una nota NUEVA (id nuevo para la nota y para sus archivos, ver ProjectIO) en la carpeta y la
     * categoría que se están viendo. Archivo corrupto o sin el JSON principal: "Error al importar: archivo no válido" y sin cambios.
     */
    private fun doImport(uri: android.net.Uri) {
        val parent = folderId
        val category = categoryId
        val favorite = viewMode == ViewMode.MODO_FAVORITOS
        Toast.makeText(this, "Importando…", Toast.LENGTH_SHORT).show()
        Thread {
            var made: NoteStore.Item? = null
            try {
                val input = contentResolver.openInputStream(uri)
                if (input != null) made = ProjectIO.import(this, input, parent, category, favorite)
            } catch (e: Exception) {
                made = null
            }
            val n = made
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (n != null) {
                    refresh() // la nota nueva aparece en la lista
                    Toast.makeText(this, "Proyecto importado: " + n.name, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Error al importar: archivo no válido", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // ---------- Datos ----------

    private fun refresh() {
        // Si la categoría ya no existe (se eliminó), se vuelve a la por defecto.
        if (CategoryStore.get(this, categoryId) == null) {
            categoryId = CategoryStore.DEFAULT_ID
            folderId = ""
        }
        if (viewMode != ViewMode.MODO_CARPETAS) folderId = ""
        if (folderId.isNotEmpty() && NoteStore.get(this, folderId) == null) folderId = ""
        items.clear()
        items.addAll(
            when (viewMode) {
                ViewMode.MODO_CARPETAS -> NoteStore.children(this, folderId, categoryId)
                ViewMode.MODO_TODAS_LAS_NOTAS -> NoteStore.allNotes(this, categoryId)
                ViewMode.MODO_FAVORITOS -> NoteStore.favorites(this)
            }
        )
        adapter.notifyDataSetChanged()
        buildCrumb()
        drawerPanel.refresh()
    }

    private fun goUp() {
        val f = NoteStore.get(this, folderId)
        folderId = f?.parent ?: ""
        refresh()
    }

    private fun buildCrumb() {
        crumb.removeAllViews()
        val ink = getColor(R.color.ink)
        if (viewMode != ViewMode.MODO_CARPETAS) {
            // Listas planas: solo el título del modo.
            val t = if (viewMode == ViewMode.MODO_FAVORITOS) "Favoritos" else "Todas las notas"
            crumb.addView(UiKit.text(this, t, 20, ink))
            return
        }
        val catName = CategoryStore.get(this, categoryId)?.nombre ?: CategoryStore.DEFAULT_NAME
        val r = UiKit.text(this, catName, 20, ink)
        r.setOnClickListener {
            folderId = ""
            refresh()
        }
        crumb.addView(r)
        val f = if (folderId.isEmpty()) null else NoteStore.get(this, folderId)
        if (f != null) {
            val ch = ImageView(this)
            ch.setImageDrawable(Icons(Icons.CHEV, getColor(R.color.mut), false))
            ch.rotation = -90f
            val cp = UiKit.box(this, 22)
            cp.setMargins(dp(6), 0, dp(6), 0)
            crumb.addView(ch, cp)
            val n = UiKit.text(this, f.name, 20, ink)
            n.setSingleLine(true)
            n.ellipsize = TextUtils.TruncateAt.END
            crumb.addView(n)
        }
    }

    // ---------- Arrastrar y soltar ----------

    private fun itemAt(vh: RecyclerView.ViewHolder): NoteStore.Item? =
        items.getOrNull(vh.bindingAdapterPosition - off())

    private val dragCallback = object : ItemTouchHelper.Callback() {
        override fun isLongPressDragEnabled(): Boolean = false
        override fun isItemViewSwipeEnabled(): Boolean = false

        override fun getMovementFlags(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int =
            if (vh.itemViewType == 0 || viewMode != ViewMode.MODO_CARPETAS) 0
            else makeMovementFlags(
                ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0
            )

        override fun canDropOver(
            rv: RecyclerView, current: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder
        ): Boolean {
            val a = itemAt(current)
            val b = itemAt(target)
            return a != null && b != null && a.folder == b.folder
        }

        override fun onMove(
            rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder
        ): Boolean {
            val from = vh.bindingAdapterPosition - off()
            val to = target.bindingAdapterPosition - off()
            if (from < 0 || to < 0 || from >= items.size || to >= items.size) return false
            items.add(to, items.removeAt(from))
            adapter.notifyItemMoved(vh.bindingAdapterPosition, target.bindingAdapterPosition)
            moved = true
            return true
        }

        override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {}

        override fun onSelectedChanged(vh: RecyclerView.ViewHolder?, state: Int) {
            super.onSelectedChanged(vh, state)
            if (state == ItemTouchHelper.ACTION_STATE_DRAG) {
                vh?.itemView?.alpha = 0.85f
                vh?.itemView?.scaleX = 1.05f
                vh?.itemView?.scaleY = 1.05f
            }
        }

        override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
            super.clearView(rv, vh)
            vh.itemView.alpha = 1f
            vh.itemView.scaleX = 1f
            vh.itemView.scaleY = 1f
            if (!dragging) return
            dragging = false
            val d = dragged
            dragged = null
            if (moved) {
                OrderStore.set(this@MainActivity, NoteStore.orderKey(folderId, categoryId), items.map { it.id })
            } else if (d != null && d.folder) {
                FolderMenu.show(this@MainActivity, d, { pickIcon(d.id) }) { refresh() }
            } else if (d != null) {
                // Toque largo sin mover sobre una nota: sus opciones (favoritos, renombrar, eliminar).
                options(d)
            }
        }
    }

    private fun pickIcon(id: String) {
        pendingIconFolder = id
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "image/*"
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_ICON)
    }

    // ---------- Menú flotante ----------

    private fun circle(icon: Int): View {
        val f = FrameLayout(this)
        val iv = ImageView(this)
        iv.setImageDrawable(Icons(icon, getColor(R.color.bg), false))
        f.addView(iv, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        UiKit.ripple(this, f, 999, ThemeUtils.accent(this))
        f.elevation = dp(6).toFloat()
        return f
    }

    private fun fabRow(label: String, icon: Int, action: () -> Unit): View {
        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER_VERTICAL
        val t = UiKit.text(this, label, 14, getColor(R.color.ink))
        t.setPadding(dp(14), dp(8), dp(14), dp(8))
        t.background = UiKit.rect(this, getColor(R.color.sf3), 8)
        val tp = LinearLayout.LayoutParams(-2, -2)
        tp.rightMargin = dp(12)
        row.addView(t, tp)
        row.addView(circle(icon), UiKit.box(this, 52))
        val rp = LinearLayout.LayoutParams(-2, -2)
        rp.bottomMargin = dp(14)
        row.layoutParams = rp
        row.setOnClickListener {
            toggleMenu(false)
            action()
        }
        return row
    }

    private fun toggleMenu(open: Boolean) {
        scrim.visibility = if (open) View.VISIBLE else View.GONE
        fabMenu.visibility = if (open) View.VISIBLE else View.GONE
        fab.visibility = if (open) View.GONE else View.VISIBLE
    }

    private fun newDocument() {
        // En Favoritos la nota nueva nace favorita, para que aparezca en la lista.
        val d = NoteStore.add(this, folderId, false, null, categoryId, viewMode == ViewMode.MODO_FAVORITOS)
        val i = Intent(this, EditorActivity::class.java)
        i.putExtra("id", d.id)
        i.putExtra("new", true)
        startActivity(i)
    }

    private fun newFolder() {
        UiKit.askName(this, "Escribe un nombre de carpeta", "") { n ->
            NoteStore.add(this, folderId, true, n, categoryId)
            refresh()
        }
    }

    // ---------- Opciones de un elemento ----------

    private fun options(it: NoteStore.Item) {
        val ink = getColor(R.color.ink)
        val l = UiKit.vbox(this, 12)
        val title = UiKit.text(this, it.name, 17, ink)
        title.setSingleLine(true)
        title.ellipsize = TextUtils.TruncateAt.END
        title.setPadding(dp(14), dp(8), dp(14), dp(8))
        l.addView(title)
        val ref = DlgRef()
        if (!it.folder) {
            val fav = it.isFavorite
            l.addView(
                UiKit.sheetRow(
                    this, if (fav) Icons.STAR_FILL else Icons.STAR5,
                    if (fav) "Quitar de Favoritos" else "Añadir a Favoritos", ink, ref
                ) {
                    NoteStore.setFavorite(this, it.id, !fav)
                    refresh()
                }
            )
        }
        l.addView(UiKit.sheetRow(this, Icons.PENCIL, "Renombrar", ink, ref) {
            UiKit.askName(this, "Renombrar", it.name) { n ->
                NoteStore.rename(this, it.id, n)
                refresh()
            }
        })
        l.addView(UiKit.sheetRow(this, Icons.FOLDER, "Mover", ink, ref) { if (it.folder) UiKit.soon(this) else showMoveDialog(it) })
        l.addView(UiKit.sheetRow(this, Icons.DOC, "Duplicar", ink, ref) { if (it.folder) UiKit.soon(this) else duplicateNote(it) })
        if (!it.folder) l.addView(UiKit.sheetRow(this, Icons.ARROW_UP, "Exportar proyecto", ink, ref) { startExport(it) })
        l.addView(UiKit.sheetRow(this, Icons.CLOSE, "Eliminar", getColor(R.color.danger), ref) {
            val extra = if (it.folder) " Se borrará todo su contenido." else ""
            UiKit.confirm(this, "¿Eliminar «" + it.name + "»?" + extra, "Eliminar") {
                NoteStore.delete(this, it.id)
                refresh()
            }
        })
        ref.d = UiKit.show(this, l, true)
    }

    // ---------- Adaptador ----------

    private class Views {
        lateinit var thumb: FrameLayout
        lateinit var name: TextView
        lateinit var date: TextView
        lateinit var more: View
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = items.size + off()

        override fun getItemViewType(position: Int): Int =
            if (hasBack() && position == 0) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = if (viewType == 0) buildBack() else buildItem()
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            if (getItemViewType(position) == 0) return
            val it = items[position - off()]
            val v = h.itemView.tag as Views
            v.name.text = it.name
            v.date.text = fmt.format(Date(it.t))
            v.thumb.removeAllViews()
            val iconPath = if (it.folder) FolderIconStore.get(this@MainActivity, it.id) else null
            if (it.folder && iconPath != null) {
                // Con ícono propio se dibuja solo la imagen (FillBounds, esquinas redondeadas).
                val iv = ImageView(this@MainActivity)
                iv.scaleType = ImageView.ScaleType.FIT_XY
                iv.setImageBitmap(ImageUtil.decodeFile(iconPath, 512))
                iv.clipToOutline = true
                iv.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, o: Outline) {
                        o.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                    }
                }
                v.thumb.addView(iv, FrameLayout.LayoutParams(dp(150), dp(100), Gravity.CENTER))
            } else if (it.folder) {
                val iv = ImageView(this@MainActivity)
                iv.setImageDrawable(Icons(Icons.FOLDER, ThemeUtils.accent(this@MainActivity), true))
                v.thumb.addView(iv, FrameLayout.LayoutParams(dp(84), dp(84), Gravity.CENTER))
            } else {
                var bg = 0xFFFFFFFF.toInt()
                var land = true
                val first = it.pages.optJSONObject(0)
                if (first != null) {
                    bg = first.optInt("bg", bg)
                    land = first.optString("o") != "P"
                }
                val page = FrameLayout(this@MainActivity)
                page.background = UiKit.rect(this@MainActivity, bg, 4, getColor(R.color.ln2))
                val tbm = ThumbnailGenerator.load(this@MainActivity, it.id)
                if (tbm != null) {
                    // Miniatura real de la primera hoja: la tarjeta toma su proporción (máx. 150 x 112 dp), así centerCrop no recorta nada.
                    val ar = tbm.width.toFloat() / tbm.height.toFloat()
                    var wDp = 150f
                    var hDp = wDp / ar
                    if (hDp > 112f) {
                        hDp = 112f
                        wDp = hDp * ar
                    }
                    page.setPadding(dp(1), dp(1), dp(1), dp(1))
                    val iv = ImageView(this@MainActivity)
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.setImageBitmap(tbm)
                    iv.clipToOutline = true
                    iv.outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, o: Outline) {
                            o.setRoundRect(0, 0, view.width, view.height, dp(3).toFloat())
                        }
                    }
                    page.addView(iv, FrameLayout.LayoutParams(-1, -1))
                    v.thumb.addView(page, FrameLayout.LayoutParams(dp(wDp), dp(hDp), Gravity.CENTER))
                } else {
                    val n = UiKit.text(this@MainActivity, it.pages.length().toString() + " pág.", 11, 0xFF777777.toInt())
                    page.addView(n, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                    v.thumb.addView(
                        page,
                        FrameLayout.LayoutParams(dp(if (land) 150 else 82), dp(if (land) 100 else 112), Gravity.CENTER)
                    )
                }
            }
            h.itemView.setOnClickListener { _ ->
                if (it.folder) {
                    folderId = it.id
                    refresh()
                } else {
                    val i = Intent(this@MainActivity, EditorActivity::class.java)
                    i.putExtra("id", it.id)
                    startActivity(i)
                }
            }
            h.itemView.setOnLongClickListener { _ ->
                if (viewMode != ViewMode.MODO_CARPETAS) {
                    // Listas planas: no se reordena; el toque largo abre las opciones de la nota.
                    options(it)
                    return@setOnLongClickListener true
                }
                moved = false
                dragging = true
                dragged = it
                touch.startDrag(h)
                true
            }
            v.more.setOnClickListener { _ -> options(it) }
        }
    }

    private fun buildBack(): View {
        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(8), dp(10), dp(8), dp(14))
        val iv = ImageView(this)
        iv.setImageDrawable(Icons(Icons.BACK, getColor(R.color.ink), false))
        row.addView(iv, UiKit.box(this, 24))
        val t = UiKit.text(this, "Atrás", 17, getColor(R.color.ink))
        t.setPadding(dp(12), 0, 0, 0)
        row.addView(t)
        row.layoutParams = RecyclerView.LayoutParams(-1, -2)
        row.setOnClickListener { goUp() }
        return row
    }

    private fun buildItem(): View {
        val v = LinearLayout(this)
        v.orientation = LinearLayout.VERTICAL
        v.gravity = Gravity.CENTER_HORIZONTAL
        v.setPadding(dp(8), dp(8), dp(8), dp(8))
        v.layoutParams = RecyclerView.LayoutParams(-1, -2)
        val w = Views()
        w.thumb = FrameLayout(this)
        v.addView(w.thumb, LinearLayout.LayoutParams(-1, dp(120)))
        w.name = UiKit.text(this, "", 15, getColor(R.color.ink))
        w.name.setSingleLine(true)
        w.name.ellipsize = TextUtils.TruncateAt.END
        w.name.gravity = Gravity.CENTER
        val np = LinearLayout.LayoutParams(-1, -2)
        np.topMargin = dp(8)
        v.addView(w.name, np)
        val dr = LinearLayout(this)
        dr.gravity = Gravity.CENTER_VERTICAL
        w.date = UiKit.text(this, "", 11, getColor(R.color.mut))
        dr.addView(w.date)
        w.more = UiKit.iconBtn(this, Icons.CHEV, getColor(R.color.mut), 32, 20)
        dr.addView(w.more, UiKit.box(this, 32))
        v.addView(dr, LinearLayout.LayoutParams(-2, -2))
        v.tag = w
        return v
    }
}

/** Modos de vista de la pantalla principal. */
internal enum class ViewMode {
    /** Carpetas y notas de la categoría actual (por defecto). */
    MODO_CARPETAS,

    /** Lista plana de todas las notas de la categoría actual. */
    MODO_TODAS_LAS_NOTAS,

    /** Lista plana de las notas favoritas (de todas las categorías). */
    MODO_FAVORITOS
}
