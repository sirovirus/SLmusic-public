package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.domain.player.EqPreset
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridLayout
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.SwingConstants
import javax.swing.WindowConstants
import kotlin.math.roundToInt

/** 적용/취소 대기 없이 조절 즉시 저장·재생에 반영한다. 주파수 축은 Android CUSTOM과 같다. */
class EqualizerDialog(
    owner: JFrame,
    initialGains: List<Float>,
    private val onChange: (List<Float>) -> Boolean,
) : JDialog(owner, "EQ 직접 조절", true) {
    private var gains = initialGains.toList()
    private var updating = false
    private val sliders = gains.map { JSlider(SwingConstants.VERTICAL, -120, 120, (it * 10).roundToInt()) }
    private val values = gains.map { JLabel(db(it), SwingConstants.CENTER) }

    init {
        defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        layout = BorderLayout(8, 8)
        val bands = JPanel(GridLayout(1, sliders.size, 6, 0)).apply {
            border = BorderFactory.createEmptyBorder(8, 12, 8, 12)
        }
        sliders.forEachIndexed { index, slider ->
            slider.majorTickSpacing = 60
            slider.paintTicks = true
            slider.preferredSize = Dimension(48, 210)
            val hz = EqPreset.frequencies[index]
            slider.accessibleContext.accessibleName = "${hz.toInt()} Hz 이득"
            slider.toolTipText = "-12 ~ +12 dB (0.1 dB씩)"
            slider.addChangeListener {
                if (!updating) change(gains.toMutableList().apply { set(index, slider.value / 10f) })
            }
            bands.add(JPanel(BorderLayout()).apply {
                add(JLabel(if (hz >= 1000f) "${hz / 1000f}k" else hz.toInt().toString(), SwingConstants.CENTER), BorderLayout.NORTH)
                add(slider, BorderLayout.CENTER)
                add(values[index], BorderLayout.SOUTH)
            })
        }
        add(JLabel("조절하면 바로 적용·저장됩니다. 주파수(Hz)는 Android와 같습니다.", SwingConstants.CENTER), BorderLayout.NORTH)
        add(bands, BorderLayout.CENTER)
        add(JPanel().apply {
            add(JButton("초기화 (모두 0 dB)").apply { addActionListener { change(List(sliders.size) { 0f }) } })
            add(JButton("닫기").apply { addActionListener { dispose() } })
        }, BorderLayout.SOUTH)
        pack()
        isResizable = false
        setLocationRelativeTo(owner)
    }

    private fun change(next: List<Float>) {
        if (onChange(next)) gains = next.toList()
        // 저장 실패면 마지막으로 저장·적용된 값으로 슬라이더도 되돌린다.
        updating = true
        try {
            sliders.forEachIndexed { index, slider ->
                slider.value = (gains[index] * 10).roundToInt()
                values[index].text = db(gains[index])
            }
        } finally { updating = false }
    }

    private fun db(value: Float) = String.format(Locale.ROOT, "%+.1f dB", value)
}
