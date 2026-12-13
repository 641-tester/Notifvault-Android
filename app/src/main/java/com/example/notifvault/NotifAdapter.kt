package com.example.notifvault

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class NotifAdapter(
    private val context: Context,
    private val isRo: Boolean,
    private val onPinToggle: (SavedNotif) -> Unit,
    private val onDelete: (SavedNotif) -> Unit
) : RecyclerView.Adapter<NotifAdapter.CardVH>() {

    private var dataList: List<SavedNotif> = emptyList()

    fun submitList(newList: List<SavedNotif>) {
        dataList = newList
        notifyDataSetChanged()
    }

    class CardVH(val container: LinearLayout) : RecyclerView.ViewHolder(container) {
        val sectionHeader: TextView = TextView(container.context).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setTextColor(Color.parseColor("#7AA2F7"))
            setPadding(8, 18, 0, 8)
        }
        val cardBox: LinearLayout = LinearLayout(container.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 22)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 16) }
        }
        val appHeaderText: TextView = TextView(container.context).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        val fullTimestampText: TextView = TextView(container.context).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, 3, 0, 8)
        }
        val titleText: TextView = TextView(container.context).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 2, 0, 4)
        }
        val bodyText: TextView = TextView(container.context).apply {
            textSize = 13.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setLineSpacing(4f, 1.1f)
            setPadding(0, 0, 0, 14)
        }
        val otpBtn: Button = Button(container.context).apply {
            textSize = 12f
            isAllCaps = false
            setPadding(24, 12, 24, 12)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 12) }
        }
        val copyBtn: Button = makeMiniBtn(container.context, "#182032", "#CBD5E1", 1f, 10)
        val pinBtn: Button = makeMiniBtn(container.context, "#182032", "#E0AF68", 1f, 10)
        val shareBtn: Button = makeMiniBtn(container.context, "#182032", "#7AA2F7", 1f, 0)

        init {
            container.orientation = LinearLayout.VERTICAL
            container.layoutParams = RecyclerView.LayoutParams(-1, -2)

            val row = LinearLayout(container.context).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(copyBtn)
            row.addView(pinBtn)
            row.addView(shareBtn)

            cardBox.addView(appHeaderText)
            cardBox.addView(fullTimestampText)
            cardBox.addView(titleText)
            cardBox.addView(bodyText)
            cardBox.addView(otpBtn)
            cardBox.addView(row)

            container.addView(sectionHeader)
            container.addView(cardBox)
        }

        companion object {
            private fun makeMiniBtn(ctx: Context, bg: String, fg: String, weight: Float, rightMargin: Int): Button {
                return Button(ctx).apply {
                    textSize = 11.5f
                    isAllCaps = false
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        setColor(Color.parseColor(bg))
                        cornerRadius = 22f
                        setStroke(2, Color.parseColor("#26334D"))
                    }
                    setTextColor(Color.parseColor(fg))
                    setPadding(8, 12, 8, 12)
                    layoutParams = LinearLayout.LayoutParams(0, -2, weight).apply { setMargins(0, 0, rightMargin, 0) }
                }
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH {
        return CardVH(LinearLayout(parent.context))
    }

    override fun getItemCount(): Int = dataList.size

    override fun onBindViewHolder(holder: CardVH, position: Int) {
        val item = dataList[position]
        val currentSection = getSectionLabel(item)
        val prevSection = if (position > 0) getSectionLabel(dataList[position - 1]) else ""

        if (currentSection != prevSection) {
            holder.sectionHeader.visibility = View.VISIBLE
            holder.sectionHeader.text = currentSection
        } else {
            holder.sectionHeader.visibility = View.GONE
        }

        val (bgHex, strokeHex) = when {
            item.wasDeleted -> "#22151E" to "#522538"
            item.isPinned -> "#172033" to "#3B5284"
            else -> "#121722" to "#202A3E"
        }
        holder.cardBox.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor(bgHex))
            cornerRadius = 32f
            setStroke(2, Color.parseColor(strokeHex))
        }

        val pinBadge = if (item.isPinned) "⭐ " else ""
        val delBadge = if (item.wasDeleted) (if (isRo) "  •  🗑️ Șters" else "  •  🗑️ Deleted") else ""
        holder.appHeaderText.text = "$pinBadge${item.appName}$delBadge"
        holder.appHeaderText.setTextColor(
            Color.parseColor(if (item.wasDeleted) "#F7768E" else if (item.isPinned) "#E0AF68" else "#7AA2F7")
        )

        val exactDateStr = formatExactTimestamp(item.epochMs, item.timestamp)
        val relativeStr = formatRelativeTime(item.epochMs)
        holder.fullTimestampText.text = "$exactDateStr  •  $relativeStr"

        holder.titleText.text = item.title
        if (item.message.isNotBlank()) {
            holder.bodyText.visibility = View.VISIBLE
            var revealed = false
            holder.bodyText.text = if (NotifStore.isPrivacyMaskOn) {
                if (isRo) "••••••••••••••••  (Apasă pt. afișare)" else "••••••••••••••••  (Tap to reveal)"
            } else {
                item.message
            }
            holder.bodyText.setOnClickListener {
                if (NotifStore.isPrivacyMaskOn) {
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    revealed = !revealed
                    holder.bodyText.text = if (revealed) item.message else {
                        if (isRo) "••••••••••••••••  (Apasă pt. afișare)" else "••••••••••••••••  (Tap to reveal)"
                    }
                }
            }
        } else {
            holder.bodyText.visibility = View.GONE
        }

        holder.bodyText.visibility = View.GONE


        val otpCode = "${item.title} ${item.message}".split(Regex("[^0-9]+")).firstOrNull { it.length in 4..8 }
        if (otpCode != null) {
            holder.otpBtn.visibility = View.VISIBLE
            holder.otpBtn.text = if (isRo) "🔑 Copiază cod: $otpCode" else "🔑 Copy code: $otpCode"
            holder.otpBtn.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#162B24"))
                cornerRadius = 22f
                setStroke(2, Color.parseColor("#2B5948"))
            }
            holder.otpBtn.setTextColor(Color.parseColor("#9ECE6A"))
            holder.otpBtn.setOnClickListener {
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("OTP", otpCode))
                Toast.makeText(context, if (isRo) "Cod $otpCode copiat!" else "Code $otpCode copied!", Toast.LENGTH_SHORT).show()
            }
        } else {
            holder.otpBtn.visibility = View.GONE
        }

        holder.copyBtn.text = if (isRo) "Copiază" else "Copy"
        holder.copyBtn.setOnClickListener {
            val fullCopyText = "[$exactDateStr] ${item.appName} - ${item.title}: ${item.message}"
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText(item.title, fullCopyText))
            Toast.makeText(context, if (isRo) "Copiat!" else "Copied!", Toast.LENGTH_SHORT).show()
        }

        holder.pinBtn.text = if (item.isPinned) (if (isRo) "Anulează" else "Unpin") else (if (isRo) "Fixează" else "Pin")
        holder.pinBtn.setOnClickListener { onPinToggle(item) }

        holder.shareBtn.text = if (isRo) "Trimite" else "Share"
        holder.shareBtn.setOnClickListener {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "[$exactDateStr] [${item.appName}] ${item.title}: ${item.message}")
            }
            context.startActivity(Intent.createChooser(share, if (isRo) "Trimite mesaj" else "Share alert"))
        }
    }

    private fun formatExactTimestamp(epochMs: Long, fallback: String): String {
        return try {
            SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.getDefault()).format(Date(epochMs))
        } catch (_: Exception) {
            fallback
        }
    }

    private fun formatRelativeTime(epochMs: Long): String {
        val diffSec = ((System.currentTimeMillis() - epochMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60 -> if (isRo) "acum ${diffSec}s" else "${diffSec}s ago"
            diffSec < 3600 -> if (isRo) "acum ${diffSec / 60}m" else "${diffSec / 60}m ago"
            diffSec < 86400 -> if (isRo) "acum ${diffSec / 3600}h" else "${diffSec / 3600}h ago"
            else -> if (isRo) "acum ${diffSec / 86400}z" else "${diffSec / 86400}d ago"
        }
    }

    private fun getSectionLabel(item: SavedNotif): String {
        if (item.isPinned) return if (isRo) "⭐ FIXATE" else "⭐ PINNED"
        val now = Calendar.getInstance()

        val target = Calendar.getInstance().apply { timeInMillis = item.epochMs }
        return when {
            now.get(Calendar.YEAR) == target.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR) ->
                if (isRo) "ASTĂZI" else "TODAY"
            now.get(Calendar.YEAR) == target.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) - target.get(Calendar.DAY_OF_YEAR) == 1 ->
                if (isRo) "IERI" else "YESTERDAY"
            else -> if (isRo) "MAI VECHI" else "OLDER"
        }
    }
    fun attachSwipeGestures(recyclerView: RecyclerView) {
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 36f
            typeface = Typeface.DEFAULT_BOLD
        }
        val callback = object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) = false
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val pos = vh.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || pos >= dataList.size) return
                val item = dataList[pos]
                vh.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                if (direction == ItemTouchHelper.LEFT) {
                    onDelete(item)
                    Toast.makeText(context, if (isRo) "🗑️ Mesaj șters" else "🗑️ Alert deleted", Toast.LENGTH_SHORT).show()
                } else if (direction == ItemTouchHelper.RIGHT) {
                    onPinToggle(item)
                }
            }
            override fun onChildDraw(
                c: Canvas, rv: RecyclerView, vh: RecyclerView.ViewHolder,
                dX: Float, dY: Float, actionState: Int, isCurrentlyActive: Boolean
            ) {
                val itemView = vh.itemView
                if (dX < 0) {
                    bgPaint.color = Color.parseColor("#3B1822")
                    val rect = RectF(itemView.right + dX, itemView.top + 8f, itemView.right.toFloat(), itemView.bottom - 16f)
                    c.drawRoundRect(rect, 32f, 32f, bgPaint)
                    c.drawText(if (isRo) "🗑️ Șterge" else "🗑️ Delete", itemView.right - 220f, itemView.top + (itemView.height / 2f) + 12f, textPaint)
                } else if (dX > 0) {
                    bgPaint.color = Color.parseColor("#2A2618")
                    val rect = RectF(itemView.left.toFloat(), itemView.top + 8f, itemView.left + dX, itemView.bottom - 16f)
                    c.drawRoundRect(rect, 32f, 32f, bgPaint)
                    c.drawText(if (isRo) "⭐ Fixează" else "⭐ Pin", itemView.left + 48f, itemView.top + (itemView.height / 2f) + 12f, textPaint)
                }
                super.onChildDraw(c, rv, vh, dX, dY, actionState, isCurrentlyActive)
            }
        }
        ItemTouchHelper(callback).attachToRecyclerView(recyclerView)
    }
}
