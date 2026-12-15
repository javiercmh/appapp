package com.wynh.appapp.ai

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePaddingRelative
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.wynh.appapp.R
import com.wynh.appapp.ai.network.ModelChoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Per-provider model allowlist picker: the picked models in the order subapps see them, above the
 * whole catalog in folding families. Picked models stay in the catalog, marked as added.
 */
object AiModelPickerSheet {
    private const val SHEET_HEIGHT = 0.88

    fun show(
        activity: ComponentActivity,
        ai: SubappAiScope,
        providerId: String,
        providerName: String,
        uiContext: android.content.Context = activity,
        onSaved: () -> Unit = {}
    ) {
        val sheet = BottomSheetDialog(uiContext, R.style.ThemeOverlay_AppApp_BottomSheetDialog)
        val view = android.view.LayoutInflater.from(uiContext).inflate(R.layout.dialog_ai_model_picker, null)
        sheet.setContentView(view)

        val reset = view.findViewById<MaterialButton>(R.id.model_picker_reset)
        val search = view.findViewById<TextInputEditText>(R.id.model_picker_search)
        val loading = view.findViewById<View>(R.id.model_picker_loading)
        val errorGroup = view.findViewById<View>(R.id.model_picker_error_group)
        val errorText = view.findViewById<TextView>(R.id.model_picker_error)
        val empty = view.findViewById<TextView>(R.id.model_picker_empty)
        val list = view.findViewById<RecyclerView>(R.id.model_picker_list)
        val save = view.findViewById<MaterialButton>(R.id.model_picker_save)

        view.findViewById<TextView>(R.id.model_picker_title).text = "$providerName models"

        val selectedOrder = (ai.allowedModels(providerId) ?: emptyList()).toMutableList()
        val expanded = mutableSetOf<String>()
        var catalog = emptyList<ModelChoice>()
        var query = ""
        var loaded = false
        var loadJob: Job? = null
        val layout = LinearLayoutManager(uiContext)
        lateinit var touchHelper: ItemTouchHelper
        lateinit var adapter: Adapter

        fun rows(): List<Row> = buildList {
            val bySlug = catalog.associateBy { it.slug }
            val picked = selectedOrder.mapNotNull { bySlug[it] }
            val pickedSlugs = picked.mapTo(mutableSetOf()) { it.slug }
            val q = query.trim()
            val searching = q.isNotEmpty()
            // With nothing picked, this app sees every model and the catalog stands alone.
            if (!searching && picked.isNotEmpty()) {
                add(Row.Label("Shown in this app"))
                picked.forEach { add(Row.Picked(it)) }
                add(Row.Label("All models"))
            }
            val families = AiModelFamilies.group(catalog)
            families.forEach { (name, all) ->
                val models = all.filter { it.displayName.contains(q, true) || it.slug.contains(q, true) }
                if (models.isEmpty()) return@forEach
                val grouped = families.size > 1
                val open = searching || name in expanded
                if (grouped) add(Row.Family(name, models, models.count { it.slug in pickedSlugs }, open))
                if (!grouped || open) models.forEach { add(Row.Model(it, it.slug in pickedSlugs, grouped)) }
            }
        }

        /** Redraws the list. In a scrolled list, the catalog row [anchor] keeps its place on screen. */
        fun refreshUi(anchor: RecyclerView.ViewHolder? = null) {
            if (!loaded) return
            val key = anchor?.takeIf { list.canScrollVertically(-1) }?.bindingAdapterPosition?.let(adapter::rowAt)?.key
            val top = anchor?.itemView?.top ?: 0
            val rows = rows()
            adapter.submit(rows)
            if (key != null) {
                val position = rows.indexOfFirst { it.key == key }
                if (position >= 0) layout.scrollToPositionWithOffset(position, top - list.paddingTop)
            }
            val slugs = catalog.mapTo(mutableSetOf()) { it.slug }
            val anyPicked = selectedOrder.any { it in slugs }
            // Invisible rather than gone, so the header keeps its height.
            reset.visibility = if (anyPicked) View.VISIBLE else View.INVISIBLE
            save.text = if (anyPicked) "Save" else "Show all"
            list.isVisible = rows.isNotEmpty()
            empty.isVisible = rows.isEmpty()
        }

        adapter = Adapter(
            onClick = { row, holder ->
                when (row) {
                    is Row.Model -> {
                        if (!selectedOrder.remove(row.model.slug)) selectedOrder.add(row.model.slug)
                        refreshUi(holder)
                    }
                    is Row.Family -> {
                        if (!expanded.remove(row.name)) expanded.add(row.name)
                        refreshUi(holder)
                    }
                    else -> Unit
                }
            },
            onAction = { row, holder ->
                when (row) {
                    is Row.Picked -> {
                        selectedOrder.remove(row.model.slug)
                        refreshUi()
                    }
                    is Row.Family -> {
                        val slugs = row.models.map { it.slug }
                        if (row.allAdded) selectedOrder.removeAll(slugs.toSet())
                        else selectedOrder.addAll(slugs - selectedOrder.toSet())
                        refreshUi(holder)
                    }
                    else -> Unit
                }
            },
            onStartDrag = { touchHelper.startDrag(it) }
        )
        touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                val moving = (adapter.rowAt(from) as? Row.Picked)?.model?.slug ?: return false
                val over = (adapter.rowAt(to) as? Row.Picked)?.model?.slug ?: return false
                val index = selectedOrder.indexOf(over)
                selectedOrder.remove(moving)
                selectedOrder.add(index, moving)
                adapter.moveItem(from, to)
                return true
            }

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                viewHolder?.itemView?.setBackgroundResource(R.drawable.bg_settings_inset_row)
            }

            override fun clearView(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(rv, viewHolder)
                viewHolder.itemView.background = null
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
        })
        list.layoutManager = layout
        list.adapter = adapter
        list.addItemDecoration(PickedCard(uiContext, adapter))
        touchHelper.attachToRecyclerView(list)

        fun load() {
            loadJob?.cancel()
            loaded = false
            loading.isVisible = true
            errorGroup.isVisible = false
            list.isVisible = false
            empty.isVisible = false
            save.isEnabled = false
            loadJob = activity.lifecycleScope.launch {
                try {
                    catalog = ai.providerModels(providerId).distinctBy { it.slug }
                    loaded = true
                    loading.isVisible = false
                    save.isEnabled = true
                    refreshUi()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    loading.isVisible = false
                    errorGroup.isVisible = true
                    errorText.text = e.message ?: "Could not load models from $providerName."
                }
            }
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                refreshUi()
                list.scrollToPosition(0)
            }
        })
        reset.setOnClickListener {
            selectedOrder.clear()
            refreshUi()
        }
        view.findViewById<View>(R.id.model_picker_retry).setOnClickListener { load() }
        view.findViewById<View>(R.id.model_picker_cancel).setOnClickListener { sheet.dismiss() }
        save.setOnClickListener {
            val availableSlugs = catalog.map { it.slug }.toSet()
            val cleaned = selectedOrder.filter { it in availableSlugs }.distinct()
            ai.setAllowedModels(providerId, cleaned.ifEmpty { null })
            onSaved()
            sheet.dismiss()
        }
        sheet.setOnDismissListener { loadJob?.cancel() }
        @Suppress("DEPRECATION")
        sheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { bottom ->
            bottom.layoutParams = bottom.layoutParams.apply { height = ViewGroup.LayoutParams.MATCH_PARENT }
        }
        sheet.behavior.apply {
            maxHeight = (activity.window.decorView.height * SHEET_HEIGHT).toInt()
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }

        load()
        sheet.show()
    }

    private sealed interface Row {
        val key: String

        data class Label(val text: String) : Row {
            override val key get() = "label:$text"
        }
        data class Picked(val model: ModelChoice) : Row {
            override val key get() = "picked:${model.slug}"
        }
        data class Family(val name: String, val models: List<ModelChoice>, val added: Int, val open: Boolean) : Row {
            override val key get() = "family:$name"
            val allAdded get() = added == models.size
        }
        data class Model(val model: ModelChoice, val added: Boolean, val indented: Boolean) : Row {
            override val key get() = "model:${model.slug}"
        }
    }

    /** Draws one rounded card behind all picked models. */
    private class PickedCard(uiContext: android.content.Context, private val adapter: Adapter) : RecyclerView.ItemDecoration() {
        private val radius = 14 * uiContext.resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(uiContext, R.color.surface_trust) }

        override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            val picked = (0 until parent.childCount).map(parent::getChildAt)
                .filter { adapter.rowAt(parent.getChildAdapterPosition(it)) is Row.Picked }
                .sortedBy { it.top }
            if (picked.isEmpty()) return
            val left = parent.paddingLeft.toFloat()
            val right = (parent.width - parent.paddingRight).toFloat()
            // Rows scrolled out of view continue the card past the edge.
            val before = adapter.rowAt(parent.getChildAdapterPosition(picked.first()) - 1) is Row.Picked
            val after = adapter.rowAt(parent.getChildAdapterPosition(picked.last()) + 1) is Row.Picked
            val top = picked.first().top - if (before) radius * 2 else 0f
            val bottom = picked.last().bottom + if (after) radius * 2 else 0f
            c.drawRoundRect(left, top, right, bottom, radius, radius, fill)
        }
    }

    private class Adapter(
        private val onClick: (Row, RecyclerView.ViewHolder) -> Unit,
        private val onAction: (Row, RecyclerView.ViewHolder) -> Unit,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val rows = mutableListOf<Row>()

        fun submit(newRows: List<Row>) {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
        }

        fun rowAt(position: Int): Row? = rows.getOrNull(position)

        fun moveItem(from: Int, to: Int) {
            rows.add(to, rows.removeAt(from))
            notifyItemMoved(from, to)
        }

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int =
            if (rows[position] is Row.Label) R.layout.item_ai_model_label else R.layout.item_ai_model_choice

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(viewType, parent, false)
            return if (viewType == R.layout.item_ai_model_label) object : RecyclerView.ViewHolder(view) {} else Holder(view)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            if (row is Row.Label) (holder.itemView as TextView).text = row.text
            if (holder !is Holder) return
            val model = (row as? Row.Picked)?.model ?: (row as? Row.Model)?.model
            val family = row as? Row.Family
            val picked = row as? Row.Picked
            val density = holder.itemView.resources.displayMetrics.density

            holder.chevron.isVisible = family != null
            holder.chevron.rotation = if (family?.open == true) 90f else 0f
            holder.name.text = family?.name ?: model?.displayName
            holder.name.typeface = if (family != null) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
            holder.slug.isVisible = model != null && model.slug != model.displayName
            holder.slug.text = model?.slug?.takeIf { it != model.displayName }
            val indent = if ((row as? Row.Model)?.indented == true) 28 else 0
            holder.text.updatePaddingRelative(start = (indent * density).toInt())
            holder.count.isVisible = family != null
            holder.count.text = family?.run { if (added in 1 until models.size) "$added of ${models.size}" else "${models.size}" }
            holder.handle.isVisible = picked != null
            holder.handle.contentDescription = picked?.let { "Drag to reorder ${it.model.displayName}" }
            holder.handle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) onStartDrag(holder)
                event.actionMasked == MotionEvent.ACTION_DOWN
            }

            val added = family?.allAdded ?: (row as? Row.Model)?.added ?: false
            holder.action.setImageResource(
                if (picked != null) R.drawable.ic_close else if (added) R.drawable.ic_check else R.drawable.ic_add
            )
            holder.action.setColorFilter(
                ContextCompat.getColor(holder.itemView.context, if (picked != null) R.color.on_surface_muted else R.color.nav_active_icon)
            )
            holder.action.contentDescription = when (row) {
                is Row.Picked -> "Remove ${row.model.displayName}"
                is Row.Family -> if (added) "Remove all ${row.name}" else "Add all ${row.name}"
                else -> if (added) "Added" else "Not added"
            }
            // A model toggles anywhere on its row; a family row folds, and only its icon adds.
            if (row is Row.Model) {
                holder.action.setOnClickListener(null)
                holder.action.isClickable = false
            } else holder.action.setOnClickListener { onAction(row, holder) }
            if (picked != null) {
                holder.itemView.setOnClickListener(null)
                holder.itemView.isClickable = false
                holder.itemView.background = null
            } else {
                holder.itemView.setOnClickListener { onClick(row, holder) }
                val ripple = android.util.TypedValue()
                holder.itemView.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                holder.itemView.setBackgroundResource(ripple.resourceId)
            }
            androidx.core.view.ViewCompat.setStateDescription(
                holder.itemView, family?.let { if (it.open) "Expanded" else "Collapsed" }
            )
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val chevron: ImageView = view.findViewById(R.id.item_model_chevron)
            val text: View = view.findViewById(R.id.item_model_text)
            val name: TextView = view.findViewById(R.id.item_model_name)
            val slug: TextView = view.findViewById(R.id.item_model_slug)
            val count: TextView = view.findViewById(R.id.item_model_count)
            val action: ImageView = view.findViewById(R.id.item_model_action)
            val handle: ImageView = view.findViewById(R.id.item_model_drag_handle)
        }
    }
}
