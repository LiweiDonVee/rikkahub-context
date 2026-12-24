package me.rerere.rikkahub.ui.components.context

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionContext
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.viewpager.widget.PagerAdapter
import androidx.viewpager.widget.ViewPager
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Edit03
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings03

private enum class ContextTab(val icon: ImageVector, val title: String) {
    Content(HugeIcons.Edit03, "内容"),
    Request(HugeIcons.Settings03, "本次请求"),
    Records(HugeIcons.Search01, "请求记录"),
    Transfer(HugeIcons.Copy01, "跨会话"),
}

// One dialog and a stable, accessible strip. Each visited page retains its own Compose
// list, focus and editor state without keeping the other pages in accessibility navigation.
@Composable
internal fun WorkbenchWindow(onDismiss: () -> Unit, content: @Composable (Int) -> Unit) {
    val context = LocalContext.current
    val parent = rememberCompositionContext()
    val current by rememberUpdatedState(content)
    val dismiss by rememberUpdatedState(onDismiss)
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val icons = ContextTab.entries.map { rememberVectorPainter(it.icon) }
    val close = rememberVectorPainter(HugeIcons.Cancel01)

    // A settings update (such as enabling the core assistant) may allocate a fresh
    // ColorScheme. Recreating this dialog would cover a still-open child editor.
    DisposableEffect(
        context, parent, density, direction, colors.surfaceContainerLow, colors.surfaceContainerHighest,
        colors.onSurface, colors.onSurfaceVariant, colors.primary, colors.onPrimary,
    ) {
        fun dp(value: Int) = with(density) { value.dp.roundToPx() }
        fun icon(painter: Painter, extent: Int): BitmapDrawable {
            val px = dp(extent)
            val pixels = ImageBitmap(px, px)
            val size = Size(px.toFloat(), px.toFloat())
            CanvasDrawScope().draw(density, direction, Canvas(pixels), size) { with(painter) { draw(size) } }
            return BitmapDrawable(context.resources, pixels.asAndroidBitmap())
        }

        val dialog = ComponentDialog(context, android.R.style.Theme_Material_Light_NoActionBar)
        val window = checkNotNull(dialog.window)
        val color = colors.surfaceContainerLow
        window.setBackgroundDrawable(ColorDrawable(color.toArgb()))
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val pager = WorkbenchPager(context, parent) { page -> current(page) }
        val ripple = ColorStateList.valueOf(colors.onSurface.copy(alpha = .14f).toArgb())
        val title = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(ImageButton(context).apply {
                setImageDrawable(icon(close, 24))
                imageTintList = ColorStateList.valueOf(colors.onSurface.toArgb())
                contentDescription = "关闭"
                background = RippleDrawable(ripple, null, null)
                setOnClickListener { dismiss() }
            }, dp(48), dp(48))
            addView(TextView(context).apply {
                text = "上下文工作台"
                textSize = 22f
                setTextColor(colors.onSurface.toArgb())
                ViewCompat.setAccessibilityHeading(this, true)
            })
        }

        val strip = LinearLayout(context).apply { setPadding(dp(12), 0, dp(12), dp(4)) }
        val tabs = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        }
        val checkedState = intArrayOf(android.R.attr.state_selected)
        val tints = ColorStateList(
            arrayOf(checkedState, intArrayOf()),
            intArrayOf(colors.onPrimary.toArgb(), colors.onSurfaceVariant.toArgb()),
        )
        fun pill(tint: Color, radius: Int) = GradientDrawable().apply {
            setColor(tint.toArgb())
            cornerRadius = dp(radius).toFloat()
        }
        val links = ContextTab.entries.mapIndexed { index, tab ->
            TextView(context).apply {
                text = tab.title
                textSize = 14f
                setSingleLine()
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setPadding(dp(9), dp(4), dp(9), dp(4))
                setCompoundDrawablesRelativeWithIntrinsicBounds(icon(icons[index], 18), null, null, null)
                compoundDrawablePadding = dp(4)
                setTextColor(tints)
                compoundDrawableTintList = tints
                val states = StateListDrawable().apply {
                    addState(checkedState, pill(colors.primary, 14))
                    addState(intArrayOf(), pill(colors.surfaceContainerHighest, 24))
                }
                background = RippleDrawable(ripple, states, null)
                isSelected = index == 0
                isFocusable = true
                setOnClickListener { pager.setCurrentItem(index, false) }
                strip.addView(this, LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                })
            }
        }
        pager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                links.forEachIndexed { i, link -> link.isSelected = i == position }
                val link = links[position]
                if (link.right + dp(12) > tabs.scrollX + tabs.width) tabs.scrollTo(link.right + dp(12) - tabs.width, 0)
                else if (link.left - dp(12) < tabs.scrollX) tabs.scrollTo(link.left - dp(12), 0)
            }
        })
        val frame = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(title, LinearLayout.LayoutParams(-1, -2))
            addView(tabs, LinearLayout.LayoutParams(-1, -2))
            addView(pager, LinearLayout.LayoutParams(-1, 0, 1f))
            ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, 0)
                insets
            }
        }
        dialog.setOnCancelListener { dismiss() }
        dialog.setContentView(frame)
        dialog.show()
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = color.luminance() > 0.5f
            isAppearanceLightNavigationBars = color.luminance() > 0.5f
        }
        onDispose {
            dialog.dismiss()
            pager.adapter = null
        }
    }
}

private class WorkbenchPager(
    context: Context,
    parent: CompositionContext,
    private val page: @Composable (Int) -> Unit,
) : ViewPager(context) {
    private val screens = List(ContextTab.entries.size) {
        ComposeView(context).apply {
            id = View.generateViewId()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setParentCompositionContext(parent)
        }
    }
    private val opened = BooleanArray(screens.size)

    override fun addChildrenForAccessibility(outChildren: ArrayList<View>) {
        // ViewPager keeps visited pages attached. Only the selected page is navigable.
        screens.getOrNull(currentItem)?.let { outChildren.add(it) }
    }

    private fun visit(position: Int) {
        if (position !in screens.indices || opened[position]) return
        opened[position] = true
        screens[position].setContent { page(position) }
    }

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        // Generic forward/backward scrolling belongs to the vertical list. The
        // pager must offer explicit horizontal actions, including on an archived
        // reply below the fold, or scrolling down can jump to the transfer page.
        val paging = ViewCompat.getAccessibilityDelegate(this) ?: AccessibilityDelegateCompat()
        ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityEvent(host: View, event: AccessibilityEvent) {
                paging.onInitializeAccessibilityEvent(host, event)
            }

            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                paging.onInitializeAccessibilityNodeInfo(host, info)
                if (info.removeAction(AccessibilityActionCompat.ACTION_SCROLL_FORWARD)) {
                    info.addAction(AccessibilityActionCompat.ACTION_SCROLL_RIGHT)
                }
                if (info.removeAction(AccessibilityActionCompat.ACTION_SCROLL_BACKWARD)) {
                    info.addAction(AccessibilityActionCompat.ACTION_SCROLL_LEFT)
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                val direction = when (action) {
                    AccessibilityActionCompat.ACTION_SCROLL_RIGHT.id -> AccessibilityActionCompat.ACTION_SCROLL_FORWARD.id
                    AccessibilityActionCompat.ACTION_SCROLL_LEFT.id -> AccessibilityActionCompat.ACTION_SCROLL_BACKWARD.id
                    else -> return super.performAccessibilityAction(host, action, args)
                }
                return paging.performAccessibilityAction(host, direction, args)
            }
        })
        offscreenPageLimit = screens.lastIndex
        adapter = object : PagerAdapter() {
            override fun getCount(): Int = screens.size
            override fun isViewFromObject(view: View, obj: Any): Boolean = view === obj
            override fun instantiateItem(container: ViewGroup, position: Int): Any {
                val screen = screens[position]
                container.addView(screen)
                if (position == currentItem) visit(position)
                return screen
            }

            override fun destroyItem(container: ViewGroup, position: Int, obj: Any) {
                container.removeView(obj as View)
            }
        }
        addOnPageChangeListener(object : SimpleOnPageChangeListener() {
            override fun onPageScrolled(position: Int, offset: Float, pixels: Int) {
                visit(position)
                if (pixels > 0) visit(position + 1)
            }

            override fun onPageSelected(position: Int) {
                visit(position)
                // Expose the new page to accessibility services immediately, including
                // keyboard users who navigate faster than the scroll event debounce.
                @Suppress("DEPRECATION")
                val changed = AccessibilityEvent.obtain(
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                ).apply {
                    contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
                }
                sendAccessibilityEventUnchecked(changed)
            }
        })
    }
}
