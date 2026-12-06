package com.siroloki.slmusic.desktop

import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JScrollPane
import javax.swing.SwingUtilities

/**
 * 2026-11-16: 줄이 넘치면 다음 줄로 내려가는 FlowLayout. 기본 FlowLayout은 한 줄 높이만 요구해서
 * 좁은 칸(1280·1366 화면)에서 넘친 버튼이 보이지 않았다(가사 칸 '온라인 가사', 파일 칸 저장 버튼).
 * 부모 폭에 맞춰 필요한 줄 수만큼 높이를 계산한다.
 */
class WrapLayout(align: Int = LEFT, hgap: Int = 4, vgap: Int = 2) : FlowLayout(align, hgap, vgap) {
    override fun preferredLayoutSize(target: Container): Dimension = layoutSize(target, true)
    override fun minimumLayoutSize(target: Container): Dimension =
        layoutSize(target, false).apply { width -= hgap + 1 }

    private fun layoutSize(target: Container, preferred: Boolean): Dimension = synchronized(target.treeLock) {
        // 아직 배치 전이면(폭 0) 한 줄로 가정한다.
        var targetWidth = target.size.width
        var container: Container = target
        while (container.size.width == 0 && container.parent != null) container = container.parent
        targetWidth = container.size.width
        if (targetWidth == 0) targetWidth = Int.MAX_VALUE
        val insets = target.insets
        val maxWidth = targetWidth - (insets.left + insets.right + hgap * 2)
        val dim = Dimension(0, 0)
        var rowWidth = 0; var rowHeight = 0
        for (i in 0 until target.componentCount) {
            val m = target.getComponent(i)
            if (!m.isVisible) continue
            val d = if (preferred) m.preferredSize else m.minimumSize
            if (rowWidth + d.width > maxWidth && rowWidth > 0) {
                dim.width = maxOf(dim.width, rowWidth); dim.height += rowHeight + vgap
                rowWidth = 0; rowHeight = 0
            }
            if (rowWidth != 0) rowWidth += hgap
            rowWidth += d.width; rowHeight = maxOf(rowHeight, d.height)
        }
        dim.width = maxOf(dim.width, rowWidth); dim.height += rowHeight
        dim.width += insets.left + insets.right + hgap * 2
        dim.height += insets.top + insets.bottom + vgap * 2
        // 스크롤 영역 안이면 가로 스크롤 대신 줄바꿈되도록 폭을 줄인다.
        val scroll = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, target)
        if (scroll != null && target.isValid) dim.width -= hgap + 1
        dim
    }
}
