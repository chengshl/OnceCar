package io.github.shaonialife.cardeck

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import io.github.shaonialife.cardeck.buick.BuickInsets
import io.github.shaonialife.cardeck.buick.BuickVehiclePrefs
import io.github.shaonialife.cardeck.ui.OledDialogs

/** 别克曲面屏安全区设置页（纯黑 OLED 风格，按本地匿名车辆画像隔离保存）。 */
class BuickSettingsActivity : AppCompatActivity() {
    private val profiles by lazy { BuickVehiclePrefs.all(this) }
    private var editingKey: String? = null
    private var selectedProfileIndex = 0
    private lateinit var vehicleLabel: TextView
    private lateinit var details: TextView
    private lateinit var modes: RadioGroup
    private lateinit var marginInputs: List<EditText>

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fg = getColor(R.color.m3_on_surface)
        val titleFg = 0xFFDCE6E6.toInt()
        val secondary = getColor(R.color.m3_on_var)
        val accent = getColor(R.color.m3_primary)
        val hairline = getColor(R.color.oled_hairline)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        val page =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.BLACK)
            }

        // 统一 56dp OLED 顶栏
        val topBar =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), 0, dp(20), 0)
            }
        val btnBack =
            ImageView(this).apply {
                setImageResource(R.drawable.ic_chev_left)
                imageTintList = ColorStateList.valueOf(fg)
                background = ContextCompat.getDrawable(this@BuickSettingsActivity, R.drawable.bg_tbtn)
                setPadding(dp(14), dp(14), dp(14), dp(14))
                contentDescription = "返回"
                setOnClickListener { finish() }
            }
        topBar.addView(btnBack, LinearLayout.LayoutParams(dp(48), dp(48)))
        topBar.addView(
            TextView(this).apply {
                text = "别克曲面屏安全区"
                textSize = 20f
                setTextColor(titleFg)
                setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        page.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
        page.addView(
            View(this).apply { setBackgroundColor(hairline) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
            },
        )

        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(28))
            }
        val scroll =
            ScrollView(this).apply {
                setBackgroundColor(Color.BLACK)
                isFillViewport = true
                isVerticalScrollBarEnabled = false
                addView(root)
            }
        page.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(page)

        fun sectionHeader(text: String, topDp: Int = 16): TextView =
            TextView(this).apply {
                this.text = text
                textSize = 12f
                setTextColor(secondary)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(4), dp(topDp), dp(4), dp(8))
            }

        fun hintText(text: String, topDp: Int = 6): TextView =
            TextView(this).apply {
                this.text = text
                textSize = 12f
                setTextColor(secondary)
                setPadding(dp(4), dp(topDp), dp(4), dp(4))
            }

        root.addView(hintText("安全区域设置在下次连接车机时生效；真实桌面与触控映射始终保持一致。", topDp = 0))

        // 总开关卡片（纯黑 OLED + 1dp 细描边 + 统一 SwitchCompat）
        val switchCard =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(14), dp(14))
                isClickable = true
                isFocusable = true
            }
        val switchCopy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        switchCopy.addView(
            TextView(this).apply {
                text = "CarPlay 曲面屏安全区域"
                textSize = 15f
                setTextColor(titleFg)
                setTypeface(typeface, Typeface.BOLD)
            },
        )
        val stateView =
            TextView(this).apply {
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(4), 0, 0)
            }
        switchCopy.addView(stateView)
        switchCard.addView(
            switchCopy,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            },
        )
        val masterSwitch =
            SwitchCompat(this).apply {
                setThumbResource(R.drawable.sw_thumb)
                setTrackResource(R.drawable.sw_track)
                isChecked = BuickVehiclePrefs.enabled(this@BuickSettingsActivity)
                contentDescription = "CarPlay 曲面屏安全区域"
            }
        switchCard.addView(masterSwitch)

        fun refreshMasterState(on: Boolean) {
            val state = if (on) "已开启" else "已关闭"
            stateView.text = if (on) "● $state" else "○ $state"
            stateView.setTextColor(if (on) getColor(R.color.m3_ok) else secondary)
            switchCard.background =
                GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(if (on) 0xFF0A1D20.toInt() else Color.BLACK)
                    setStroke(dp(1), if (on) 0xFF3A7E87.toInt() else hairline)
                }
            switchCard.contentDescription = "CarPlay 曲面屏安全区域，$state，点击切换"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                masterSwitch.stateDescription = state
            }
        }
        refreshMasterState(masterSwitch.isChecked)
        masterSwitch.setOnCheckedChangeListener { _, on ->
            refreshMasterState(on)
            BuickVehiclePrefs.setEnabled(this, on)
        }
        switchCard.setOnClickListener { masterSwitch.toggle() }
        root.addView(
            switchCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )

        // 车辆独立配置
        root.addView(sectionHeader("车辆独立配置"))
        if (profiles.isEmpty()) {
            root.addView(
                TextView(this).apply {
                    text = "还没有已识别的车机。成功连接一次后，OnceCar 将保存匿名车辆画像、屏幕尺寸及车机上报的安全区，届时可在此单独定制方案。"
                    textSize = 12.5f
                    setTextColor(secondary)
                    background = ContextCompat.getDrawable(this@BuickSettingsActivity, R.drawable.bg_card)
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                },
            )
        } else {
            val lastKey = BuickVehiclePrefs.selected(this)?.key
            selectedProfileIndex = profiles.indexOfFirst { it.key == lastKey }.coerceAtLeast(0)

            val vehicleRow =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = ContextCompat.getDrawable(this@BuickSettingsActivity, R.drawable.bg_card)
                    setPadding(dp(16), dp(14), dp(14), dp(14))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val labels = profiles.map { "${it.label} · ${it.key.take(6)}" }
                        OledDialogs.showSingleChoice(
                            activity = this@BuickSettingsActivity,
                            title = "选择车辆画像",
                            subtitle = "不同车机独立保存安全区边距与应用显示策略",
                            items = labels,
                            selectedIndex = selectedProfileIndex,
                        ) { idx ->
                            selectedProfileIndex = idx
                            showProfile(profiles[idx])
                        }
                    }
                }
            val vehicleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            vehicleLabel =
                TextView(this).apply {
                    textSize = 14.5f
                    setTextColor(titleFg)
                    setTypeface(typeface, Typeface.BOLD)
                }
            details =
                TextView(this).apply {
                    textSize = 11.5f
                    setTextColor(secondary)
                    setPadding(0, dp(3), 0, 0)
                }
            vehicleCol.addView(vehicleLabel)
            vehicleCol.addView(details)
            vehicleRow.addView(vehicleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            vehicleRow.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_chev_down)
                    imageTintList = ColorStateList.valueOf(secondary)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(18), dp(18)),
            )
            root.addView(vehicleRow)
        }

        // 安全区策略卡
        val options =
            listOf(
                "auto" to "自动 · 严格使用车机 Safe Area",
                "relaxed" to "舒适 · 使用车机安全边距的 50%",
                "custom" to "手动 · 分别设定四边边距（原始像素）",
                "off" to "此车辆不启用安全区域",
            )
        val modeCard =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(this@BuickSettingsActivity, R.drawable.bg_card)
                setPadding(dp(12), dp(8), dp(12), dp(12))
            }
        modes = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        for ((i, option) in options.withIndex()) {
            modes.addView(
                RadioButton(this).apply {
                    id = 51000 + i
                    tag = option.first
                    text = option.second
                    textSize = 13.5f
                    setTextColor(fg)
                    buttonTintList = ColorStateList.valueOf(accent)
                    minHeight = dp(44)
                },
            )
        }
        modeCard.addView(modes)

        modeCard.addView(
            View(this).apply { setBackgroundColor(hairline) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(8)
                bottomMargin = dp(10)
            },
        )
        modeCard.addView(
            TextView(this).apply {
                text = "手动边距（左 / 上 / 右 / 下 · 原始像素）"
                textSize = 12f
                setTextColor(secondary)
                setPadding(dp(4), 0, dp(4), dp(8))
            },
        )
        val marginRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        marginInputs =
            listOf("左", "上", "右", "下").mapIndexed { index, title ->
                EditText(this).apply {
                    hint = title
                    inputType = InputType.TYPE_CLASS_NUMBER
                    setSingleLine(true)
                    gravity = Gravity.CENTER
                    textSize = 14f
                    setTextColor(titleFg)
                    setHintTextColor(getColor(R.color.m3_outline))
                    background = ContextCompat.getDrawable(this@BuickSettingsActivity, R.drawable.bg_ssid_sel)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    marginRow.addView(
                        this,
                        LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                            if (index > 0) marginStart = dp(8)
                        },
                    )
                }
            }
        modeCard.addView(marginRow)
        root.addView(
            modeCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            },
        )

        // 应用显示入口卡
        root.addView(sectionHeader("应用显示"))
        val appManagement =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(14), dp(14))
                background = ContextCompat.getDrawable(this@BuickSettingsActivity, R.drawable.bg_card)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val vehicle = editingKey ?: return@setOnClickListener
                    startActivity(
                        Intent(this@BuickSettingsActivity, BuickAppDisplayActivity::class.java)
                            .putExtra(BuickAppDisplayActivity.EXTRA_VEHICLE_KEY, vehicle),
                    )
                }
            }
        val appIconTile =
            LinearLayout(this).apply {
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(this@BuickSettingsActivity, R.drawable.bg_icon_tile)
            }
        appIconTile.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_menu_display)
                imageTintList = ColorStateList.valueOf(accent)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(20), dp(20)),
        )
        appManagement.addView(appIconTile, LinearLayout.LayoutParams(dp(40), dp(40)))
        val appCopy =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), 0, dp(8), 0)
            }
        appCopy.addView(
            TextView(this).apply {
                text = "应用显示管理"
                textSize = 14.5f
                setTextColor(titleFg)
                setTypeface(typeface, Typeface.BOLD)
            },
        )
        appCopy.addView(
            TextView(this).apply {
                text = "按应用单独指定安全区域或全铺满"
                textSize = 11.5f
                setTextColor(secondary)
                setPadding(0, dp(2), 0, 0)
            },
        )
        appManagement.addView(appCopy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        appManagement.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_chev_right)
                imageTintList = ColorStateList.valueOf(secondary)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(18), dp(18)),
        )
        root.addView(appManagement)

        // 保存按钮（OLED 胶囊 CTA）
        val save =
            TextView(this).apply {
                text = "保存当前车辆方案"
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(getColor(R.color.m3_on_primary))
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(this@BuickSettingsActivity, R.drawable.bg_cta_fill)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val key = editingKey ?: return@setOnClickListener
                    val mode = (modes.findViewById<RadioButton>(modes.checkedRadioButtonId)?.tag as? String) ?: "auto"
                    val values = marginInputs.map { it.text.toString().toIntOrNull()?.coerceIn(0, 3000) ?: 0 }
                    val profile = BuickVehiclePrefs.get(this@BuickSettingsActivity, key) ?: return@setOnClickListener
                    val custom = BuickInsets(values[0], values[1], values[2], values[3])
                    if (mode == "custom" &&
                        (
                            values[0] + values[2] >= profile.displayWidth - 320 ||
                                values[1] + values[3] >= profile.displayHeight - 160
                        )
                    ) {
                        Toast.makeText(this@BuickSettingsActivity, "边距过大，请保留至少 320×160 显示区域", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    BuickVehiclePrefs.save(this@BuickSettingsActivity, key, mode, custom)
                    Toast.makeText(this@BuickSettingsActivity, "已保存，下次连接该车后生效", Toast.LENGTH_SHORT).show()
                }
            }
        root.addView(
            save,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(18)
            },
        )
        root.addView(hintText("主页安全区域在此保存；单独打开应用的默认方案和独立配置请进入「应用显示管理」，选择后自动保存。", topDp = 8))

        if (profiles.isNotEmpty()) {
            showProfile(profiles[selectedProfileIndex])
        } else {
            save.isEnabled = false
            save.alpha = 0.45f
            appManagement.isEnabled = false
            appManagement.alpha = 0.45f
            for (i in 0 until modes.childCount) modes.getChildAt(i).isEnabled = false
            marginInputs.forEach { it.isEnabled = false }
        }
    }

    private fun showProfile(profile: BuickVehiclePrefs.Profile) {
        editingKey = profile.key
        vehicleLabel.text = "${profile.label} · ${profile.key.take(6)}"
        val safe = profile.reported
        details.text =
            if (safe == null) {
                "车机尚未上报 Safe Area，可选手动边距"
            } else {
                "车机安全区：左${safe.insets.left} / 上${safe.insets.top} / 右${safe.insets.right} / 下${safe.insets.bottom} px"
            }
        for (i in 0 until modes.childCount) {
            val option = modes.getChildAt(i) as RadioButton
            if (option.tag == profile.mode) modes.check(option.id)
        }
        val v = profile.manual
        listOf(v.left, v.top, v.right, v.bottom).forEachIndexed { i, value ->
            marginInputs[i].setText(value.toString())
        }
    }
}
