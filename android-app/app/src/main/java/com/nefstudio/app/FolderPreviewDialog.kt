package com.nefstudio.app

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class FolderPreviewDialog(
    private val context: Context,
    private val folderName: String,
    private val allItems: List<FolderImageItem>,
    private val onImportSelected: (List<Uri>) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val loadSemaphore = Semaphore(3)
    private val thumbCache = object : LruCache<String, Bitmap>(20 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private var filterMode = "all" // all | raw | img
    private var visibleItems: List<FolderImageItem> = allItems
    private lateinit var dialog: Dialog
    private lateinit var tvFolderStats: TextView
    private lateinit var btnFilterAll: MaterialButton
    private lateinit var btnFilterRaw: MaterialButton
    private lateinit var btnFilterImg: MaterialButton
    private lateinit var btnSelectAllRaw: MaterialButton
    private lateinit var btnImportSelected: MaterialButton
    private lateinit var adapter: ThumbAdapter

    fun show() {
        dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_folder_preview, null)
        dialog.setContentView(view)
        dialog.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT
        )

        val tvFolderTitle = view.findViewById<TextView>(R.id.tvFolderTitle)
        tvFolderStats = view.findViewById(R.id.tvFolderStats)
        val btnClose = view.findViewById<MaterialButton>(R.id.btnCloseFolderDialog)
        btnFilterAll = view.findViewById(R.id.btnFilterAll)
        btnFilterRaw = view.findViewById(R.id.btnFilterRaw)
        btnFilterImg = view.findViewById(R.id.btnFilterImg)
        btnSelectAllRaw = view.findViewById(R.id.btnSelectAllRaw)
        btnImportSelected = view.findViewById(R.id.btnImportSelected)
        val rvGrid = view.findViewById<RecyclerView>(R.id.rvFolderGrid)

        tvFolderTitle.text = folderName
        adapter = ThumbAdapter()
        rvGrid.layoutManager = GridLayoutManager(context, 3)
        rvGrid.adapter = adapter
        rvGrid.setHasFixedSize(true)

        btnClose.setOnClickListener { dialog.dismiss() }
        btnFilterAll.setOnClickListener { applyFilter("all") }
        btnFilterRaw.setOnClickListener { applyFilter("raw") }
        btnFilterImg.setOnClickListener { applyFilter("img") }

        btnSelectAllRaw.setOnClickListener {
            val raws = allItems.filter { it.isRaw }
            val allChecked = raws.isNotEmpty() && raws.all { it.selected }
            for (r in raws) r.selected = !allChecked
            adapter.notifyDataSetChanged()
            updateHeader()
        }

        btnImportSelected.setOnClickListener {
            val chosen = allItems.filter { it.isRaw && it.selected }.map { it.uri }
            if (chosen.isNotEmpty()) {
                onImportSelected(chosen)
                dialog.dismiss()
            }
        }

        dialog.setOnDismissListener {
            scope.cancel()
            thumbCache.evictAll()
        }

        applyFilter("all")
        dialog.show()
    }

    private fun applyFilter(mode: String) {
        filterMode = mode
        visibleItems = when (mode) {
            "raw" -> allItems.filter { it.isRaw }
            "img" -> allItems.filter { !it.isRaw }
            else -> allItems
        }
        styleChip(btnFilterAll, mode == "all")
        styleChip(btnFilterRaw, mode == "raw")
        styleChip(btnFilterImg, mode == "img")
        adapter.notifyDataSetChanged()
        updateHeader()
    }

    private fun updateHeader() {
        val rawCount = allItems.count { it.isRaw }
        val selCount = allItems.count { it.isRaw && it.selected }
        tvFolderStats.text = "共 ${allItems.size} 张 · RAW $rawCount 张 · 已选 $selCount 张"
        btnImportSelected.text = "导入已选 RAW 到转换列表 ($selCount)"
        btnImportSelected.isEnabled = selCount > 0
        btnSelectAllRaw.isEnabled = rawCount > 0
        btnSelectAllRaw.text = if (rawCount > 0 && selCount == rawCount) "取消全选" else "全选 RAW"
    }

    private fun styleChip(btn: MaterialButton, active: Boolean) {
        val color = ContextCompat.getColor(context, if (active) R.color.accent else R.color.text_secondary)
        val stroke = ContextCompat.getColor(context, if (active) R.color.accent else R.color.border_subtle)
        btn.setTextColor(color)
        btn.strokeColor = android.content.res.ColorStateList.valueOf(stroke)
    }

    private fun openImageViewer(startIndex: Int) {
        if (visibleItems.isEmpty() || startIndex !in visibleItems.indices) return
        val viewerDialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val v = LayoutInflater.from(context).inflate(R.layout.dialog_image_viewer, null)
        viewerDialog.setContentView(v)
        viewerDialog.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT
        )

        val tvName = v.findViewById<TextView>(R.id.tvViewerName)
        val tvMeta = v.findViewById<TextView>(R.id.tvViewerMeta)
        val ivFull = v.findViewById<ImageView>(R.id.ivViewerFull)
        val pbLoading = v.findViewById<ProgressBar>(R.id.pbViewerLoading)
        val btnClose = v.findViewById<MaterialButton>(R.id.btnViewerClose)
        val btnPrev = v.findViewById<MaterialButton>(R.id.btnViewerPrev)
        val btnNext = v.findViewById<MaterialButton>(R.id.btnViewerNext)
        val btnToggle = v.findViewById<MaterialButton>(R.id.btnViewerToggleSelect)

        var currentIdx = startIndex
        var loadJob: Job? = null

        fun renderIndex(idx: Int) {
            if (idx !in visibleItems.indices) return
            currentIdx = idx
            val item = visibleItems[idx]
            tvName.text = item.name
            tvMeta.text = "第 ${idx + 1} / ${visibleItems.size} 张 · ${formatSize(item.size)} · ${item.ext}"
            btnPrev.isEnabled = idx > 0
            btnNext.isEnabled = idx < visibleItems.size - 1

            if (item.isRaw) {
                btnToggle.visibility = View.VISIBLE
                btnToggle.text = if (item.selected) "✓ 已勾选转换" else "勾选加入转换"
            } else {
                btnToggle.visibility = View.GONE
            }

            // Show cached thumbnail immediately while loading crisp 1440px preview
            val cached = thumbCache.get(item.uri.toString())
            ivFull.setImageBitmap(cached)
            pbLoading.visibility = View.VISIBLE

            loadJob?.cancel()
            loadJob = scope.launch {
                val fullBmp = withContext(Dispatchers.IO) {
                    runCatching {
                        NefConverter.loadFastPreviewBitmap(context, item.uri, item.isRaw, 1440)
                    }.getOrNull()
                }
                if (currentIdx == idx) {
                    if (fullBmp != null) {
                        ivFull.setImageBitmap(fullBmp)
                    }
                    pbLoading.visibility = View.GONE
                }
            }
        }

        btnPrev.setOnClickListener { renderIndex(currentIdx - 1) }
        btnNext.setOnClickListener { renderIndex(currentIdx + 1) }
        btnClose.setOnClickListener { viewerDialog.dismiss() }
        btnToggle.setOnClickListener {
            val item = visibleItems[currentIdx]
            if (!item.isRaw) return@setOnClickListener
            item.selected = !item.selected
            btnToggle.text = if (item.selected) "✓ 已勾选转换" else "勾选加入转换"
            adapter.notifyItemChanged(currentIdx)
            updateHeader()
        }

        viewerDialog.setOnDismissListener { loadJob?.cancel() }
        renderIndex(startIndex)
        viewerDialog.show()
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> String.format("%.1fKB", bytes / 1024.0)
        else -> String.format("%.2fMB", bytes / (1024.0 * 1024.0))
    }

    private inner class ThumbVH(view: View) : RecyclerView.ViewHolder(view) {
        val ivThumb: ImageView = view.findViewById(R.id.ivGridThumb)
        val tvLoading: TextView = view.findViewById(R.id.tvGridLoading)
        val tvBadge: TextView = view.findViewById(R.id.tvGridBadge)
        val tvCheck: TextView = view.findViewById(R.id.tvGridCheck)
        val tvName: TextView = view.findViewById(R.id.tvGridName)
        var loadJob: Job? = null
    }

    private inner class ThumbAdapter : RecyclerView.Adapter<ThumbVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ThumbVH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_folder_thumb, parent, false)
            return ThumbVH(v)
        }

        override fun getItemCount(): Int = visibleItems.size

        override fun onBindViewHolder(holder: ThumbVH, position: Int) {
            val item = visibleItems[position]
            val key = item.uri.toString()

            holder.tvName.text = item.name
            holder.tvBadge.text = item.ext
            holder.tvBadge.setTextColor(
                ContextCompat.getColor(context, if (item.isRaw) R.color.accent else R.color.text_primary)
            )

            if (item.isRaw) {
                holder.tvCheck.visibility = View.VISIBLE
                if (item.selected) {
                    holder.tvCheck.text = "✓"
                    holder.tvCheck.setBackgroundColor(ContextCompat.getColor(context, R.color.accent))
                    holder.tvCheck.setTextColor(ContextCompat.getColor(context, R.color.accent_ink))
                } else {
                    holder.tvCheck.text = ""
                    holder.tvCheck.setBackgroundColor(Color.parseColor("#AA101113"))
                    holder.tvCheck.setTextColor(Color.WHITE)
                }
                holder.tvCheck.setOnClickListener {
                    item.selected = !item.selected
                    notifyItemChanged(holder.adapterPosition)
                    updateHeader()
                }
            } else {
                holder.tvCheck.visibility = View.GONE
                holder.tvCheck.setOnClickListener(null)
            }

            holder.itemView.setOnClickListener {
                val pos = holder.adapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    openImageViewer(pos)
                }
            }

            holder.loadJob?.cancel()
            val cached = thumbCache.get(key)
            if (cached != null && !cached.isRecycled) {
                holder.ivThumb.setImageBitmap(cached)
                holder.tvLoading.visibility = View.GONE
            } else {
                holder.ivThumb.setImageDrawable(null)
                holder.tvLoading.visibility = View.VISIBLE
                holder.tvLoading.text = "..."
                holder.loadJob = scope.launch {
                    val bmp = loadSemaphore.withPermit {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                NefConverter.loadFastPreviewBitmap(context, item.uri, item.isRaw, 360)
                            }.getOrNull()
                        }
                    }
                    if (bmp != null) {
                        thumbCache.put(key, bmp)
                        holder.ivThumb.setImageBitmap(bmp)
                        holder.tvLoading.visibility = View.GONE
                    } else {
                        holder.tvLoading.text = item.ext
                    }
                }
            }
        }

        override fun onViewRecycled(holder: ThumbVH) {
            super.onViewRecycled(holder)
            holder.loadJob?.cancel()
            holder.loadJob = null
        }
    }
}
