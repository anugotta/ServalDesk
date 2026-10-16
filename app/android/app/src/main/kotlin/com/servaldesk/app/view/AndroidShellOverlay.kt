package com.servaldesk.app.view

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.content.Context

/**
 * Native Android chrome over the Linux desktop: a bottom navigation bar
 * (back, home, recents, keyboard) and a recents sheet. Drawn by Android so
 * taps stay responsive while XFCE keeps running the apps.
 */
class AndroidShellOverlay(
    private val activity: Activity,
    private val host: FrameLayout,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onBack()
        fun onHome()
        fun onRecents()
        fun onKeyboard()
        fun onHomeLongPress(anchor: View)
    }

    data class LinuxWindow(val id: String, val title: String)

    private val density = activity.resources.displayMetrics.density
    private val barHeight = (56 * density).toInt()
    private var recentsScrim: View? = null
    private var recentsCard: View? = null
    private var navColumn: View? = null

    val stripHeightPx: Int get() = barHeight
    fun isRecentsOpen(): Boolean = recentsCard != null

    fun attach() {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#F0121824"))
            elevation = 12 * density
        }
        val hairline = View(activity).apply {
            setBackgroundColor(Color.argb(80, 167, 139, 250))
        }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(hairline, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (1 * density).toInt().coerceAtLeast(1)))
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, barHeight - (1 * density).toInt().coerceAtLeast(1)))
        }

        bar.addView(navButton("←", "Back") { callbacks.onBack() })
        val home = navButton("○", "Home") { callbacks.onHome() }
        home.setOnLongClickListener {
            callbacks.onHomeLongPress(home)
            true
        }
        bar.addView(home)
        bar.addView(navButton("▢", "Recents") { callbacks.onRecents() })
        bar.addView(navButton("⌨", "Keyboard") { callbacks.onKeyboard() })

        navColumn = column
        host.addView(
            column,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                barHeight,
                Gravity.BOTTOM,
            ),
        )
    }

    fun showRecents(
        windows: List<LinuxWindow>,
        onOpen: (String) -> Unit,
        onClose: (String) -> Unit,
    ) {
        dismissRecents()
        val scrim = View(activity).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            setOnClickListener { dismissRecents() }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(
                    20 * density, 20 * density, 20 * density, 20 * density,
                    0f, 0f, 0f, 0f,
                )
                setColor(Color.parseColor("#1C2436"))
            }
            setPadding((16 * density).toInt(), (14 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
        }
        card.addView(TextView(activity).apply {
            text = "Recents"
            setTextColor(Color.parseColor("#F3F0EA"))
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, 0, 0, (8 * density).toInt())
        })

        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        if (windows.isEmpty()) {
            list.addView(TextView(activity).apply {
                text = "No Linux apps open"
                setTextColor(Color.parseColor("#9AA3B5"))
                textSize = 14f
                setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())
            })
        } else {
            windows.forEach { window ->
                list.addView(recentRow(window, onOpen, onClose))
            }
        }
        val scroll = MaxHeightScrollView(activity).apply { addView(list) }
        card.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        recentsScrim = scrim
        recentsCard = card
        host.addView(
            scrim,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply { bottomMargin = barHeight },
        )
        host.addView(
            card,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply { bottomMargin = barHeight },
        )
        navColumn?.bringToFront()
    }

    fun dismissRecents() {
        recentsScrim?.let { host.removeView(it) }
        recentsCard?.let { host.removeView(it) }
        recentsScrim = null
        recentsCard = null
    }

    private fun recentRow(
        window: LinuxWindow,
        onOpen: (String) -> Unit,
        onClose: (String) -> Unit,
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rowBackground()
            setPadding((12 * density).toInt(), (10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt())
            setOnClickListener {
                dismissRecents()
                onOpen(window.id)
            }
        }
        row.addView(TextView(activity).apply {
            text = window.title
            setTextColor(Color.parseColor("#F3F0EA"))
            textSize = 15f
            maxLines = 1
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(activity).apply {
            text = "✕"
            setTextColor(Color.parseColor("#F07178"))
            textSize = 16f
            gravity = Gravity.CENTER
            val pad = (12 * density).toInt()
            setPadding(pad, pad, pad, pad)
            setOnClickListener { onClose(window.id) }
        })
        return row.also {
            (it.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = (8 * density).toInt()
            if (it.layoutParams == null) {
                it.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (8 * density).toInt() }
            }
        }
    }

    private fun navButton(glyph: String, description: String, onClick: () -> Unit): TextView {
        return TextView(activity).apply {
            text = glyph
            contentDescription = description
            textSize = 22f
            setTextColor(Color.parseColor("#F3F0EA"))
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(80, 167, 139, 250)),
                null,
                GradientDrawable().apply {
                    cornerRadius = 24 * density
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
    }

    private fun rowBackground(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = 14 * density
        setColor(Color.parseColor("#2A3348"))
    }

    private class MaxHeightScrollView(context: Context) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val max = (resources.displayMetrics.heightPixels * 0.5f).toInt()
            super.onMeasure(
                widthMeasureSpec,
                View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.AT_MOST),
            )
        }
    }

    companion object {
        fun parseWindows(output: String): List<LinuxWindow> {
            return output.lineSequence().mapNotNull { raw ->
                val line = raw.trim()
                if (!line.startsWith("0x")) return@mapNotNull null
                val parts = line.split(Regex("\\s+"), limit = 5)
                if (parts.size < 4) return@mapNotNull null
                val id = parts[0]
                if (!id.matches(Regex("0x[0-9a-fA-F]+"))) return@mapNotNull null
                val wmClass = parts[3]
                if (wmClass.contains("xfce4-panel", ignoreCase = true) ||
                    wmClass.contains("xfdesktop", ignoreCase = true) ||
                    wmClass.contains("wrapper-2.0", ignoreCase = true) ||
                    wmClass.contains("xfce4-notifyd", ignoreCase = true)
                ) {
                    return@mapNotNull null
                }
                val title = parts.getOrElse(4) { wmClass.substringBefore('.') }.ifBlank {
                    wmClass.substringBefore('.')
                }
                LinuxWindow(id, title)
            }.toList()
        }
    }
}
