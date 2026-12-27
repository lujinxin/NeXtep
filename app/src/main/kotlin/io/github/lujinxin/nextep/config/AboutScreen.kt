package io.github.lujinxin.nextep.config

import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import io.github.lujinxin.nextep.R

internal object AboutScreen {
    fun create(activity: AppCompatActivity): View {
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
        fun paragraph(value: String, size: Float = 14f) = TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(SettingsPalette.secondary(activity))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(8), 0, dp(12))
        }
        fun LinearLayout.divider() {
            addView(View(activity).apply { setBackgroundColor(SettingsPalette.outline(activity)) },
                LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(12); bottomMargin = dp(12) })
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(TextView(activity).apply {
                text = activity.getString(R.string.navigation_about)
                textSize = 28f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(SettingsPalette.text(activity))
                ViewCompat.setAccessibilityHeading(this, true)
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(24) })
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_launcher_artwork)
                contentDescription = activity.getString(R.string.app_icon_description)
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(android.graphics.Color.TRANSPARENT)
                }
                outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
                clipToOutline = true
            }, LinearLayout.LayoutParams(dp(88), dp(88)))
            addView(TextView(activity).apply {
                text = activity.getString(R.string.about_tagline)
                textSize = 24f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(SettingsPalette.text(activity))
                setPadding(0, dp(12), 0, 0)
            })
            addView(paragraph(activity.getString(R.string.about_tribute)))
            addView(TextView(activity).apply {
                text = activity.getString(R.string.about_windows_title)
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(SettingsPalette.text(activity))
                setPadding(0, dp(8), 0, 0)
            })
            addView(paragraph(activity.getString(R.string.about_features)))
            addView(paragraph(activity.getString(R.string.about_compatibility), 13f))
            divider()
            addView(UpdateSection.create(activity))
            divider()
            addView(AcknowledgementsSection.create(activity))
            divider()
            addView(TextView(activity).apply {
                setText(R.string.open_source_title)
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(SettingsPalette.text(activity))
                setPadding(0, dp(8), 0, dp(8))
                ViewCompat.setAccessibilityHeading(this, true)
            })
            val highlight = TypedValue()
            activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, highlight, true)
            fun project(name: String, description: Int, license: String, repository: String) {
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    minimumHeight = dp(48)
                    setPadding(0, dp(8), 0, dp(8))
                    if (highlight.resourceId != 0) setBackgroundResource(highlight.resourceId)
                    isFocusable = true
                    setOnClickListener { UpdateSection.openBrowser(activity, "https://github.com/$repository") }
                    addView(TextView(activity).apply {
                        text = name
                        textSize = 16f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(SettingsPalette.primary(activity))
                        val icon = activity.getDrawable(R.drawable.ic_github)?.mutate()?.apply {
                            setBounds(0, 0, dp(16), dp(16))
                            setTint(SettingsPalette.text(activity))
                        }
                        setCompoundDrawablesRelative(icon, null, null, null)
                        compoundDrawablePadding = dp(6)
                    })
                    addView(TextView(activity).apply {
                        text = "${activity.getString(description)} · $license"
                        textSize = 13f
                        setTextColor(SettingsPalette.secondary(activity))
                        setPadding(0, dp(2), 0, 0)
                    })
                }, LinearLayout.LayoutParams(-1, -2))
            }
            project("Qyin Liquid Glass", R.string.open_source_qyin, "MIT", "Qyin24/qyin-liquid-glass")
            project("Miuix", R.string.open_source_miuix, "Apache 2.0", "compose-miuix-ui/miuix")
            project("lunar-java", R.string.open_source_lunar, "MIT", "6tail/lunar-java")
            project("libxposed API", R.string.open_source_libxposed, "Apache 2.0", "libxposed/api")
            divider()
            addView(paragraph(activity.getString(R.string.about_credits), 12f))
        }
    }
}
