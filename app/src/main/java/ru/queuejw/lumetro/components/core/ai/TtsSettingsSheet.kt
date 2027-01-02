package ru.queuejw.lumetro.components.core.ai

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import ru.queuejw.lumetro.components.freeform.WorkbenchSettingsActivity
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import kotlin.math.roundToInt

/**
 * v8.109: 朗读引擎设置面板与常驻入口。
 *
 * 真机 AI 窗是 WebConsoleActivity 的 TYPE_APPLICATION_OVERLAY 浮层（aiFloatPanel），
 * 入口只放在 AI 窗侧边汉堡栏「系统」组的「🗣 朗读引擎」。
 * 默认「米粒 mili-tts」端侧离线中英双语（3 音色 + 6 项声学调节 + 自定义中英发音词典 + 独立预设
 * + 分段背压流式朗读，长文本不丢帧无长度上限），
 * 模型随 APK assets 内置并以 CRC32 校验复制到 filesDir/mili_cache 持久缓存，覆盖安装自动同步、零联网、零 token；
 * 另可选系统 TTS（缺中文数据时自动回退米粒）。底部提供中英混合测试示例；
 * 不触碰任何前端/后端缓存红线文件。
 */
object TtsSettingsSheet {
    private const val TAG = "TtsSheet"
    private const val TAG_SHEET = "cx_tts_sheet"

    @JvmStatic
    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).roundToInt()

    private fun chip(ctx: Context, label: String, active: Boolean, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(if (active) "#FFFFFFFF" else "#FFD6D9DE"))
            setPadding(dp(ctx, 8), dp(ctx, 8), dp(ctx, 8), dp(ctx, 8))
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 8).toFloat()
                setColor(Color.parseColor(if (active) "#FF335C8A" else "#FF2B2B2E"))
            }
            setOnClickListener { onClick() }
        }

    @JvmStatic
    fun close(parent: ViewGroup?) {
        if (parent == null) return
        parent.findViewWithTag<View>(TAG_SHEET)?.let { parent.removeView(it) }
    }

    private fun label(ctx: Context, text: String, top: Int = 10): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 11f
        setTextColor(Color.parseColor("#FF9EA5AE"))
        setPadding(0, dp(ctx, top), 0, dp(ctx, 6))
    }

    @JvmStatic
    fun show(ctx: Context, parent: ViewGroup) {
        close(parent)
        val shade = FrameLayout(ctx).apply {
            tag = TAG_SHEET
            setBackgroundColor(Color.parseColor("#99000000"))
            setOnClickListener { close(parent) }
        }
        parent.addView(shade, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 14).toFloat()
                setColor(Color.parseColor("#FF202022"))
            }
            elevation = 1000f
            setOnClickListener { }
        }
        shade.addView(ScrollView(ctx).apply {
            addView(card, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }, FrameLayout.LayoutParams(
            (ctx.resources.displayMetrics.widthPixels * 0.84f).toInt(),
            (ctx.resources.displayMetrics.heightPixels * 0.88f).toInt()
        ).apply { gravity = Gravity.CENTER })

        card.addView(TextView(ctx).apply {
            text = "🗣 朗读引擎"
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(ctx, 10))
        })

        val autoRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val engRow = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val miliBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val tuneBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        card.addView(autoRow)
        card.addView(engRow)
        card.addView(miliBox)
        card.addView(tuneBox)

        fun knobRow(
            title: String, value: Float, minV: Float, maxV: Float,
            fmt: (Float) -> String, onChange: (Float) -> Unit
        ): View {
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(ctx, 4), 0, dp(ctx, 1))
            }
            val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val labelTv = TextView(ctx).apply {
                text = title
                textSize = 11f
                setTextColor(Color.parseColor("#FFD6D9DE"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valueTv = TextView(ctx).apply {
                text = fmt(value)
                textSize = 11f
                setTextColor(Color.parseColor("#FF6EE7B7"))
            }
            top.addView(labelTv)
            top.addView(valueTv)
            val bar = SeekBar(ctx).apply {
                max = 1000
                progress = (((value - minV) / (maxV - minV)) * 1000f).roundToInt().coerceIn(0, 1000)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val v = minV + (maxV - minV) * (p / 1000f)
                        valueTv.text = fmt(v)
                        onChange(v)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            box.addView(top)
            box.addView(bar, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return box
        }

        var editingDict: String? = null

        fun refresh() {
            autoRow.removeAllViews()
            val autoOn = DriveModeController.isAutoRead(ctx)
            autoRow.addView(chip(ctx,
                if (autoOn) "🔊 自动朗读：开" else "🔊 自动朗读：关", autoOn) {
                DriveModeController.setAutoRead(ctx, !autoOn)
                refresh()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            engRow.removeAllViews()
            val engines = listOf(
                MiliTts.ENGINE_MILI to "🌾 米粒 mili-tts · 中英双语",
                MiliTts.ENGINE_SYSTEM to "系统 TTS"
            )
            val engLine = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            for ((k, labelText) in engines) {
                engLine.addView(chip(ctx, labelText, MiliTts.engine(ctx) == k) {
                    AiSpeaker.stop(null)
                    MiliTts.setEngine(ctx, k)
                    refresh()
                    ru.queuejw.lumetro.utils.FloatToast.show(ctx, "已切换：$labelText", Toast.LENGTH_SHORT)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(ctx, 4)
                })
            }
            engRow.addView(engLine)
            val miliOn = MiliTts.engine(ctx) == MiliTts.ENGINE_MILI

            miliBox.removeAllViews()
            miliBox.addView(label(ctx, "🌾 音色（3 位 · 24 kHz 离线端侧，模型内置缓存免下载）"))
            val voiceLine = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            for ((k, labelText) in MiliTts.VOICES) {
                voiceLine.addView(chip(ctx, labelText, MiliTts.voice(ctx) == k) {
                    MiliTts.setVoice(ctx, k)
                    refresh()
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(ctx, 4)
                })
            }
            miliBox.addView(voiceLine)

            tuneBox.removeAllViews()
            tuneBox.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(TextView(ctx).apply {
                    text = "⚙ 声学调节（6 项）"
                    textSize = 11f
                    setTextColor(Color.parseColor("#FF9EA5AE"))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(chip(ctx, "恢复默认", false) {
                    MiliTts.resetKnobs(ctx)
                    refresh()
                })
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(ctx, 10)
            })
            tuneBox.addView(knobRow("语速", MiliTts.speed(ctx),
                MiliTts.MIN_SPEED, MiliTts.MAX_SPEED,
                { "%.2f×".format(it) }) { v -> MiliTts.setSpeed(ctx, v) })
            tuneBox.addView(knobRow("音调（半音）", MiliTts.pitch(ctx),
                MiliTts.MIN_PITCH, MiliTts.MAX_PITCH,
                { if (it >= 0) "+%.0f".format(it) else "%.0f".format(it) }) { v -> MiliTts.setPitch(ctx, v) })
            tuneBox.addView(knobRow("语调起伏（抑扬顿挫）", MiliTts.pitchRange(ctx),
                MiliTts.MIN_PITCH_RANGE, MiliTts.MAX_PITCH_RANGE,
                { "%.2f×".format(it) }) { v -> MiliTts.setPitchRange(ctx, v) })
            tuneBox.addView(knobRow("🔊 音量增益（软限幅）", MiliTts.gain(ctx),
                MiliTts.MIN_GAIN, MiliTts.MAX_GAIN,
                { "%.1f×".format(it) }) { v -> MiliTts.setGain(ctx, v) })
            tuneBox.addView(knobRow("句间停顿", MiliTts.restScale(ctx),
                MiliTts.MIN_REST_SCALE, MiliTts.MAX_REST_SCALE,
                { "%.1f×".format(it) }) { v -> MiliTts.setRestScale(ctx, v) })
            tuneBox.addView(knobRow("英文相对语速", MiliTts.enRatio(ctx),
                MiliTts.MIN_EN_RATIO, MiliTts.MAX_EN_RATIO,
                { "%.2f×".format(it) }) { v -> MiliTts.setEnRatio(ctx, v) })

            tuneBox.addView(label(ctx, "💾 调节预设（点按套用 · 长按删除）", 10))
            val saveRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val nameEdit = EditText(ctx).apply {
                hint = "预设名称，如：慢速播报"
                textSize = 12f
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#FF78808A"))
                setBackgroundColor(Color.parseColor("#FF2B2B2E"))
                setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            saveRow.addView(nameEdit)
            saveRow.addView(chip(ctx, "保存", true) {
                val saved = MiliTts.saveCurrentAsPreset(ctx, nameEdit.text.toString())
                ru.queuejw.lumetro.utils.FloatToast.show(ctx,
                    if (saved) "已保存调节预设" else "请输入预设名称", Toast.LENGTH_SHORT)
                if (saved) { nameEdit.setText(""); refresh() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(ctx, 6)
            })
            tuneBox.addView(saveRow)
            val presets = MiliTts.presets(ctx)
            if (presets.isEmpty()) {
                tuneBox.addView(TextView(ctx).apply {
                    text = "尚无预设，调好后点「保存」"
                    textSize = 10f
                    setTextColor(Color.parseColor("#FF78808A"))
                    setPadding(0, dp(ctx, 4), 0, 0)
                })
            } else {
                for (row in presets.chunked(2)) {
                    val line = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                    for (p in row) {
                        line.addView(chip(ctx, p.name + " ✕", false, {
                            if (MiliTts.applyPreset(ctx, p.name)) {
                                refresh()
                                ru.queuejw.lumetro.utils.FloatToast.show(ctx, "已套用：${p.name}", Toast.LENGTH_SHORT)
                            }
                        }).apply {
                            setOnLongClickListener {
                                MiliTts.deletePreset(ctx, p.name)
                                refresh()
                                ru.queuejw.lumetro.utils.FloatToast.show(ctx, "已删除：${p.name}", Toast.LENGTH_SHORT)
                                true
                            }
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            leftMargin = dp(ctx, 4)
                        })
                    }
                    tuneBox.addView(line, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(ctx, 4) })
                }
            }
            tuneBox.addView(label(ctx, "📖 自定义发音词典（零重训 · 覆盖多音字与专有名词）", 10))
            val dictRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val zhLines = MiliTts.dictZh(ctx).lines().count { it.isNotBlank() && !it.trimStart().startsWith("#") }
            val enLines = MiliTts.dictEn(ctx).lines().count { it.isNotBlank() && !it.trimStart().startsWith("#") }
            dictRow.addView(chip(ctx, "中文词典 ($zhLines)", editingDict == "zh", {
                editingDict = if (editingDict == "zh") null else "zh"
                refresh()
            }), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(ctx, 4) })
            dictRow.addView(chip(ctx, "英文词典 ($enLines)", editingDict == "en", {
                editingDict = if (editingDict == "en") null else "en"
                refresh()
            }), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(ctx, 4) })
            tuneBox.addView(dictRow)
            val kind = editingDict
            if (kind != null) {
                tuneBox.addView(TextView(ctx).apply {
                    text = if (kind == "zh")
                        "每行：词<TAB>带调拼音（可选第三列 literal 锁定变调）\n示例：长按\tchang2 an4"
                    else
                        "每行：词<TAB>ARPAbet 音素（元音带重音 0/1/2）\n示例：codex\tK OW1 D EH2 K S"
                    textSize = 10f
                    setTextColor(Color.parseColor("#FF78808A"))
                    setPadding(0, dp(ctx, 4), 0, dp(ctx, 4))
                })
                val dictEdit = EditText(ctx).apply {
                    setText(if (kind == "zh") MiliTts.dictZh(ctx) else MiliTts.dictEn(ctx))
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.parseColor("#FF78808A"))
                    setBackgroundColor(Color.parseColor("#FF2B2B2E"))
                    setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6))
                    minLines = 3
                    maxLines = 6
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                        android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                tuneBox.addView(dictEdit, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                val dictBtns = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                dictBtns.addView(chip(ctx, "保存并生效", true, {
                    val value = dictEdit.text.toString()
                    if (kind == "zh") MiliTts.setDict(ctx, value, MiliTts.dictEn(ctx))
                    else MiliTts.setDict(ctx, MiliTts.dictZh(ctx), value)
                    editingDict = null
                    refresh()
                    ru.queuejw.lumetro.utils.FloatToast.show(ctx, "发音词典已更新", Toast.LENGTH_SHORT)
                }), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(ctx, 4) })
                dictBtns.addView(chip(ctx, "清空", false, {
                    if (kind == "zh") MiliTts.setDict(ctx, "", MiliTts.dictEn(ctx))
                    else MiliTts.setDict(ctx, MiliTts.dictZh(ctx), "")
                    editingDict = null
                    refresh()
                }), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(ctx, 4) })
                dictBtns.addView(chip(ctx, "收起", false, { editingDict = null; refresh() }),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(ctx, 4) })
                tuneBox.addView(dictBtns, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(ctx, 4) })
            }
            miliBox.visibility = if (miliOn) View.VISIBLE else View.GONE
            tuneBox.visibility = if (miliOn) View.VISIBLE else View.GONE
        }
        refresh()

        val demos = listOf(
            "你好，欢迎使用米粒语音合成。",
            "Good morning teacher, 今天天气真不错。",
            "A little bird lived in a tree.",
            "今天是2026年12月28日，一行人去中国银行。",
            "请用 REST API 调用 OpenAI 的 GPT-4o 接口，返回 JSON。",
            "A B C 字母表，XYZ 和 GPS 导航。",
            "这个 API 很好用，DeepSeek 支持 Python 3.11 和 2+2=4。",
            "Hello world! 你好，Lumetro 启动器。",
            "Birds are flying over the trees, and she walked home.",
            "长按这里，打开中国银行 App。"
        )
        fun runDemo(text: String) {
            ru.queuejw.lumetro.utils.FloatToast.show(ctx,
                "试听 ${MiliTts.engine(ctx)} · ${MiliTts.VOICES[MiliTts.voice(ctx)]}", Toast.LENGTH_SHORT)
            AiSpeaker.speak(ctx, shade, text) {
                ru.queuejw.lumetro.utils.FloatToast.show(ctx, "试听结束", Toast.LENGTH_SHORT)
            }
        }
        val demoBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        demoBox.addView(label(ctx, "🧪 中英混合测试示例（双语端侧直出，零替换）", 12))
        demoBox.addView(TextView(ctx).apply {
            text = "mili-tts 自带中英双语前端与多音字停顿模型，英文按真实发音直接合成，不做拼音替换、不翻译、不联网、不耗 token；模型随包内置并缓存在应用私有目录，覆盖安装无需重下。"
            textSize = 10f
            setTextColor(Color.parseColor("#FF78808A"))
            setPadding(0, 0, 0, dp(ctx, 4))
        })
        for (text in demos) {
            demoBox.addView(chip(ctx, text, false) { runDemo(text) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(ctx, 4) })
        }
        val demoRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        demoRow.addView(chip(ctx, "🔊 播放综合示例", true) { runDemo(demos[1]) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = dp(ctx, 6); rightMargin = dp(ctx, 4)
            })
        demoRow.addView(chip(ctx, "⏹ 停止试听", false) { AiSpeaker.stop(null) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = dp(ctx, 6); leftMargin = dp(ctx, 4)
            })
        demoBox.addView(demoRow)
        card.addView(demoBox)

        card.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(chip(ctx, "启动器设置", false) {
                close(parent)
                runCatching {
                    val i = android.content.Intent(ctx, WorkbenchSettingsActivity::class.java)
                    i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(i)
                }.onFailure {
                    ru.queuejw.lumetro.utils.FloatToast.show(ctx, "打开设置失败：${it.message}", Toast.LENGTH_SHORT)
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = dp(ctx, 10)
                rightMargin = dp(ctx, 4)
            })
            addView(chip(ctx, "关闭", false) { close(parent) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    topMargin = dp(ctx, 10)
                    leftMargin = dp(ctx, 4)
                })
        })
        ExternalLogger.log(TAG,
            "sheet shown engine=${MiliTts.engine(ctx)} voice=${MiliTts.voice(ctx)} " +
                "speed=${MiliTts.speed(ctx)} pitch=${MiliTts.pitch(ctx)} gain=${MiliTts.gain(ctx)} " +
                "range=${MiliTts.pitchRange(ctx)} enRatio=${MiliTts.enRatio(ctx)} rest=${MiliTts.restScale(ctx)} " +
                "presets=${MiliTts.presets(ctx).size}", force = true)
    }
}
