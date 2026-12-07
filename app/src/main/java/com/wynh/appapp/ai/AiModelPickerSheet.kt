package com.wynh.appapp.ai

import android.annotation.SuppressLint
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.wynh.appapp.R
import com.wynh.appapp.ai.network.ModelChoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Collections

/** Searchable per-provider model allowlist picker with drag-to-reorder for selected models. */
object AiModelPickerSheet {
    fun show(activity: ComponentActivity, ai: AppAiManager, providerId: String, providerName: String, onSaved: () -> Unit = {}) {
        val sheet = BottomSheetDialog(activity, R.style.ThemeOverlay_AppApp_BottomSheetDialog)
        val view = activity.layoutInflater.inflate(R.layout.dialog_ai_model_picker, null)
        sheet.setContentView(view)

        val title = view.findViewById<TextView>(R.id.model_picker_title)
        val subtitle = view.findViewById<TextView>(R.id.model_picker_subtitle)
        val reset = view.findViewById<MaterialButton>(R.id.model_picker_reset)
        val search = view.findViewById<TextInputEditText>(R.id.model_picker_search)
        val chips = view.findViewById<ChipGroup>(R.id.model_picker_chips)
        val chipAll = view.findViewById<Chip>(R.id.model_picker_chip_all)
        val chipSelected = view.findViewById<Chip>(R.id.model_picker_chip_selected)
        val loading = view.findViewById<View>(R.id.model_picker_loading)
        val errorGroup = view.findViewById<View>(R.id.model_picker_error_group)
        val errorText = view.findViewById<TextView>(R.id.model_picker_error)
        val retry = view.findViewById<MaterialButton>(R.id.model_picker_retry)
        val empty = view.findViewById<TextView>(R.id.model_picker_empty)
        val list = view.findViewById<RecyclerView>(R.id.model_picker_list)
        val hint = view.findViewById<TextView>(R.id.model_picker_hint)
        val cancel = view.findViewById<MaterialButton>(R.id.model_picker_cancel)
        val save = view.findViewById<MaterialButton>(R.id.model_picker_save)

        title.text = "$providerName models"

        val selectedOrder = (ai.allowedModels(providerId) ?: emptyList()).toMutableList()
        var catalog = emptyList<ModelChoice>()
        var query = ""
        var selectedOnly = false
        var loaded = false
        var loadJob: Job? = null

        lateinit var adapter: Adapter
        lateinit var touchHelper: ItemTouchHelper

        fun activeSelectedCount(): Int {
            val bySlug = catalog.associateBy { it.slug }
            return selectedOrder.count { it in bySlug }
        }

        fun refreshUi() {
            if (!loaded) return
            val bySlug = catalog.associateBy { it.slug }
            val activeSelected = selectedOrder.mapNotNull { bySlug[it] }
            val selectedSet = activeSelected.map { it.slug }.toSet()
            val activeCount = activeSelected.size

            subtitle.text = if (activeCount == 0) {
                "All ${catalog.size} models visible to subapps"
            } else {
                "$activeCount of ${catalog.size} models selected"
            }
            reset.visibility = if (activeCount > 0) View.VISIBLE else View.GONE
            chips.visibility = if (activeCount > 0) View.VISIBLE else View.GONE
            if (activeCount == 0 && selectedOnly) {
                selectedOnly = false
                chipAll.isChecked = true
            }
            chipAll.text = "All (${catalog.size})"
            chipSelected.text = "Selected ($activeCount)"
            save.text = if (activeCount == 0) "Show all" else "Save ($activeCount)"

            val q = query.trim().lowercase()
            val canReorder = q.isEmpty()
            hint.text = when {
                activeCount == 0 -> "Leave all unchecked to expose every model from this service."
                activeCount == 1 -> "Subapps will only see this model."
                canReorder -> "Drag ⋮⋮ to set the order shown in subapps."
                else -> "Clear search to reorder selected models."
            }

            // Selected models stay pinned at the top in user-chosen order, followed by unselected ones.
            val ordered = if (selectedOnly) activeSelected
            else activeSelected + catalog.filterNot { it.slug in selectedSet }

            val visible = if (q.isEmpty()) ordered else ordered.filter { m ->
                m.displayName.lowercase().contains(q) || m.slug.lowercase().contains(q)
            }
            adapter.submit(visible, selectedSet, showHandles = canReorder)
            val hasItems = visible.isNotEmpty()
            list.visibility = if (hasItems) View.VISIBLE else View.GONE
            empty.visibility = if (hasItems) View.GONE else View.VISIBLE
        }

        adapter = Adapter(
            onToggle = { slug ->
                if (slug in selectedOrder) selectedOrder.remove(slug) else selectedOrder.add(slug)
                refreshUi()
            },
            onStartDrag = { holder -> touchHelper.startDrag(holder) }
        )
        touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                if (query.isNotBlank()) return false
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                val activeCount = activeSelectedCount()
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                if (from >= activeCount || to >= activeCount) return false
                val fromSlug = adapter.slugAt(from) ?: return false
                val toSlug = adapter.slugAt(to) ?: return false
                val idxFrom = selectedOrder.indexOf(fromSlug)
                val idxTo = selectedOrder.indexOf(toSlug)
                if (idxFrom < 0 || idxTo < 0) return false
                Collections.swap(selectedOrder, idxFrom, idxTo)
                adapter.moveItem(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
        })
        list.layoutManager = LinearLayoutManager(activity)
        list.adapter = adapter
        touchHelper.attachToRecyclerView(list)

        fun load() {
            loadJob?.cancel()
            loaded = false
            loading.visibility = View.VISIBLE
            errorGroup.visibility = View.GONE
            list.visibility = View.GONE
            empty.visibility = View.GONE
            chips.visibility = View.GONE
            save.isEnabled = false
            subtitle.text = "Loading models…"
            loadJob = activity.lifecycleScope.launch {
                try {
                    catalog = ai.providerModels(providerId)
                    loaded = true
                    loading.visibility = View.GONE
                    save.isEnabled = true
                    refreshUi()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    loading.visibility = View.GONE
                    errorGroup.visibility = View.VISIBLE
                    subtitle.text = "Could not load models"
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
            }
        })
        chipAll.setOnClickListener { selectedOnly = false; refreshUi() }
        chipSelected.setOnClickListener { selectedOnly = true; refreshUi() }
        reset.setOnClickListener {
            selectedOrder.clear()
            selectedOnly = false
            chipAll.isChecked = true
            refreshUi()
        }
        retry.setOnClickListener { load() }
        cancel.setOnClickListener { sheet.dismiss() }
        save.setOnClickListener {
            val availableSlugs = catalog.map { it.slug }.toSet()
            val cleaned = selectedOrder.filter { it in availableSlugs }.distinct()
            ai.setAllowedModels(providerId, cleaned.ifEmpty { null })
            onSaved()
            sheet.dismiss()
        }
        sheet.setOnDismissListener { loadJob?.cancel() }
        sheet.setOnShowListener {
            sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { bottom ->
                BottomSheetBehavior.from(bottom).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                }
            }
        }

        load()
        sheet.show()
    }

    private class Adapter(
        private val onToggle: (String) -> Unit,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit
    ) : RecyclerView.Adapter<Adapter.Holder>() {
        private val items = mutableListOf<ModelChoice>()
        private var checked: Set<String> = emptySet()
        private var showHandles: Boolean = true

        fun submit(newItems: List<ModelChoice>, newChecked: Set<String>, showHandles: Boolean) {
            items.clear()
            items.addAll(newItems)
            checked = newChecked.toSet()
            this.showHandles = showHandles
            notifyDataSetChanged()
        }

        fun slugAt(position: Int): String? = items.getOrNull(position)?.slug

        fun moveItem(from: Int, to: Int) {
            Collections.swap(items, from, to)
            notifyItemMoved(from, to)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LayoutInflater.from(parent.context).inflate(R.layout.item_ai_model_choice, parent, false)
            return Holder(row)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val isChecked = item.slug in checked
            holder.name.text = item.displayName
            val showSlug = item.slug != item.displayName
            holder.slug.visibility = if (showSlug) View.VISIBLE else View.GONE
            if (showSlug) holder.slug.text = item.slug
            holder.check.isChecked = isChecked
            holder.handle.visibility = if (isChecked && showHandles) View.VISIBLE else View.GONE
            holder.handle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN && isChecked && showHandles) {
                    onStartDrag(holder)
                    true
                } else false
            }
            holder.itemView.setOnClickListener { onToggle(item.slug) }
        }

        override fun getItemCount(): Int = items.size

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val handle: ImageView = view.findViewById(R.id.item_model_drag_handle)
            val name: TextView = view.findViewById(R.id.item_model_name)
            val slug: TextView = view.findViewById(R.id.item_model_slug)
            val check: MaterialCheckBox = view.findViewById(R.id.item_model_checkbox)
        }
    }
}
