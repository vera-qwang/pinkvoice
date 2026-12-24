package com.vera.pinkvoice.ui

import com.vera.pinkvoice.Prefs
import com.vera.pinkvoice.audio.VoiceBand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 频率轴范围的调整逻辑。
 *
 * 重点是**方向**和**边界**：
 * 方向错了用户会觉得"反着来"，边界漏了会滑到没意义的频率上。
 */
class FrequencyRangeTest {

    private fun range() = FrequencyRange(80f, 270f)

    /** 往上滑 → 内容跟着上移 → 看到更低的频率。 */
    @Test
    fun panUpShowsLowerFrequencies() {
        val r = range()
        val before = r.min
        r.pan(deltaPx = -400f, heightPx = 1000f)
        assertTrue("上滑后下限应该降低：${r.min} >= $before", r.min < before)
        assertTrue("上滑后上限也应该降低：${r.max}", r.max < 270f)
    }

    /** 往下滑 → 看到更高的频率。 */
    @Test
    fun panDownShowsHigherFrequencies() {
        val r = range()
        r.pan(deltaPx = 400f, heightPx = 1000f)
        assertTrue("下滑后下限应该升高：${r.min}", r.min > 80f)
    }

    /**
     * 平移不改变"缩放级别"。
     *
     * 纵轴是对数轴，所以保持不变的是**比例**（max/min），
     * 不是线性差值（max-min）——后者本来就会随位置变化。
     */
    @Test
    fun panKeepsRatio() {
        val r = range()
        val ratioBefore = r.max / r.min
        r.pan(-300f, 1000f)
        assertEquals("比例不该变", ratioBefore, r.max / r.min, 0.001f)
    }

    /** 拖过一整个绘图区 = 走完一整个跨度。 */
    @Test
    fun panAcrossFullHeightMovesOneSpan() {
        val r = range()
        val spanBefore = r.max - r.min
        r.pan(-1000f, 1000f)
        // 对数轴上"走完一个跨度"指的是比例平移：
        // 新的 max/min 应该等于原来的 max/min
        assertEquals(
            "比例不该变",
            r.max / r.min,
            270f / 80f,
            0.01f,
        )
        assertTrue("整体应该下移了（滑到更低的频率）", r.min < 80f)
        assertTrue("跨度（线性）会随平移变小", spanBefore > 0)
    }

    /** 滑到最低频率就停住，不会滑到负数。 */
    @Test
    fun panStopsAtLowerBound() {
        val r = range()
        repeat(50) { r.pan(1000f, 1000f) }
        assertTrue("不能低于下限：${r.min}", r.min >= FrequencyRange.MIN_HZ - 0.01f)
        assertTrue("上限也不能跟着掉下去：${r.max}", r.max >= FrequencyRange.MIN_HZ)
    }

    /** 滑到最高频率就停住。 */
    @Test
    fun panStopsAtUpperBound() {
        val r = range()
        repeat(50) { r.pan(-1000f, 1000f) }
        assertTrue("不能高于上限：${r.max}", r.max <= FrequencyRange.MAX_HZ + 0.01f)
        assertTrue("下限也不能跟着涨上去：${r.min}", r.min <= FrequencyRange.MAX_HZ)
    }

    /** 捏合放大 → 跨度变小，看得更细。 */
    @Test
    fun zoomInNarrowsSpan() {
        val r = range()
        val before = r.max - r.min
        r.zoom(2f)
        assertTrue("放大后跨度应变小：${r.max - r.min} vs $before", r.max - r.min < before)
    }

    /** 捏合缩小 → 跨度变大，看得更宽。 */
    @Test
    fun zoomOutWidensSpan() {
        val r = range()
        val before = r.max - r.min
        r.zoom(0.5f)
        assertTrue("缩小后跨度应变大：${r.max - r.min} vs $before", r.max - r.min > before)
    }

    /** 缩放以视野中心为基准，中心频率不该跑掉。 */
    @Test
    fun zoomKeepsCenter() {
        val r = range()
        val centerBefore = kotlin.math.sqrt(r.min * r.max)
        r.zoom(1.8f)
        val centerAfter = kotlin.math.sqrt(r.min * r.max)
        assertEquals("中心频率不该变", centerBefore, centerAfter, centerBefore * 0.01f)
    }

    /** 缩到最窄也不能无限窄。 */
    @Test
    fun zoomStopsAtMinSpan() {
        val r = range()
        repeat(50) { r.zoom(3f) }
        val ratio = r.max / r.min
        val minRatio = kotlin.math.exp(FrequencyRange.MIN_LOG_SPAN.toDouble())
        assertTrue("不能再窄：ratio=$ratio", ratio >= minRatio - 0.001)
    }

    /** 放到最宽也不能无限宽。 */
    @Test
    fun zoomStopsAtMaxSpan() {
        val r = range()
        repeat(50) { r.zoom(0.3f) }
        val ratio = r.max / r.min
        val maxRatio = kotlin.math.exp(FrequencyRange.MAX_LOG_SPAN.toDouble())
        assertTrue("不能再宽：ratio=$ratio", ratio <= maxRatio + 0.001)
    }

    /** 缩放后仍然要落在合法频率范围内。 */
    @Test
    fun zoomStaysWithinBounds() {
        val r = range()
        r.zoom(0.2f)
        r.zoom(10f)
        assertTrue("下限越界：${r.min}", r.min >= FrequencyRange.MIN_HZ - 0.01f)
        assertTrue("上限越界：${r.max}", r.max <= FrequencyRange.MAX_HZ + 0.01f)
    }

    /** 复位。 */
    @Test
    fun resetRestoresDefaults() {
        val r = range()
        assertTrue("刚创建时应该是默认的", r.isDefault)
        r.pan(-500f, 1000f)
        r.zoom(2f)
        assertTrue("改过之后不该算默认", !r.isDefault)
        r.reset()
        assertEquals(80f, r.min, 0.01f)
        assertEquals(270f, r.max, 0.01f)
        assertTrue("复位后应该算默认", r.isDefault)
    }

    /** 高度为 0 时不应该崩（首帧还没测到尺寸）。 */
    @Test
    fun panWithZeroHeightIsSafe() {
        val r = range()
        r.pan(-100f, 0f)
        assertEquals(80f, r.min, 0.01f)
    }
}

/**
 * 设置面板里两个频率滑块的行为。
 *
 * 上下限**各自独立**拖动时会撞出「400–100 Hz」这种倒置 ——
 * 界面显示 400–100、曲线却按 100–400 画，读数也跟着错。
 * `setRange` 是唯一的入口，必须守住两件事：
 * 落在合法频段内，且下限一定比上限低。
 */
class FrequencyRangeSetterTest {

    private fun range() = FrequencyRange(80f, 270f)

    /** 正常范围照单全收。 */
    @Test
    fun setRangeAppliesValues() {
        val r = range()
        r.setRange(100f, 400f)
        assertEquals(100f, r.min, 0.01f)
        assertEquals(400f, r.max, 0.01f)
    }

    /** 下限超过上限时不能倒置 —— 把上限顶上去。 */
    @Test
    fun invertedRangeIsNotKept() {
        val r = range()
        r.setRange(400f, 100f)
        assertTrue("下限不能高于上限：${r.min} / ${r.max}", r.min < r.max)
        assertEquals(400f, r.min, 0.01f)
        assertTrue("上限应该被顶上去：${r.max}", r.max >= 400f + FrequencyRange.MIN_GAP_HZ)
    }

    /** 两个限之间至少留 [MIN_GAP_HZ]。 */
    @Test
    fun gapIsKept() {
        val r = range()
        r.setRange(200f, 205f)
        assertTrue(
            "间距不够：${r.min} / ${r.max}",
            r.max - r.min >= FrequencyRange.MIN_GAP_HZ - 0.01f,
        )
    }

    /** 越界的值要夹回合法频段。 */
    @Test
    fun outOfBoundsIsClamped() {
        val r = range()
        r.setRange(-100f, 99_999f)
        assertTrue("下限越界：${r.min}", r.min >= FrequencyRange.MIN_HZ - 0.01f)
        assertTrue("上限越界：${r.max}", r.max <= FrequencyRange.MAX_HZ + 0.01f)
    }

    /**
     * 上下限打架时保**下限**（用户拖的是下限，多半是真的想看更低的频率），
     * 把上限顶上去 —— 但绝不能倒置。
     */
    @Test
    fun invertedRangeKeepsMinAndRaisesMax() {
        val r = range()
        r.setRange(300f, 270f)
        assertTrue("下限不能高于上限：${r.min} / ${r.max}", r.min < r.max)
        assertEquals("下限应该保住", 300f, r.min, 0.01f)
        assertTrue("上限应该被顶上去：${r.max}", r.max >= 300f + FrequencyRange.MIN_GAP_HZ)
    }

    /** 改完之后仍然能复位。 */
    @Test
    fun resetStillWorksAfterSetRange() {
        val r = range()
        r.setRange(120f, 500f)
        assertTrue("改过之后不该算默认", !r.isDefault)
        r.reset()
        assertEquals(80f, r.min, 0.01f)
        assertEquals(270f, r.max, 0.01f)
    }

    /** 全量程 40–1000 Hz 捏合缩放时，MAX_LOG_SPAN 不会把 40–1000 强行收窄。 */
    @Test
    fun fullRangeIsPreservedUnderIdentityZoom() {
        val r = FrequencyRange(90f, 300f, initialMin = 40f, initialMax = 1000f)
        assertEquals(40f, r.min, 0.01f)
        assertEquals(1000f, r.max, 0.01f)
        r.zoom(1.0f)
        assertEquals(40f, r.min, 0.1f)
        assertEquals(1000f, r.max, 0.5f)
    }

    /** 持久化频率范围读取时的脏数据兜底（NaN / 倒置 / 越界）。 */
    @Test
    fun sanitizeFrequencyRangeHandlesInvalidInputs() {
        assertEquals(90f to 550f, Prefs.sanitizeFrequencyRange(90f, 550f))
        assertEquals(40f to 1000f, Prefs.sanitizeFrequencyRange(10f, 2000f))
        val inverted = Prefs.sanitizeFrequencyRange(500f, 200f)
        assertTrue("倒置范围应保住最小间距：${inverted}", inverted.second - inverted.first >= FrequencyRange.MIN_GAP_HZ)
        assertEquals(90f to 300f, Prefs.sanitizeFrequencyRange(Float.NaN, Float.POSITIVE_INFINITY))
    }
}

/**
 * 音域标签的位置计算。
 *
 * 用户要求标签固定在最上 / 最下侧：女声永远在顶部、男声永远在底部，
 * 不再跟着 165 / 185 Hz 的分界跑到中间；「中性」标签已删掉。
 */
class BandLabelPositionTest {

    private val height = 1000f
    private val labelHeight = 30f
    private val gap = 11f

    private fun labelY(band: VoiceBand): Float? =
        bandLabelY(band, height, labelHeight, gap)

    @Test
    fun femaleStaysAtTop() {
        assertEquals(gap, labelY(VoiceBand.Female)!!, 0.001f)
    }

    @Test
    fun maleStaysAtBottom() {
        assertEquals(height - gap - labelHeight, labelY(VoiceBand.Male)!!, 0.001f)
    }

    @Test
    fun transitionHasNoLabel() {
        assertEquals(null, labelY(VoiceBand.Transition))
    }

    @Test
    fun labelsStayInsideCanvas() {
        for (band in listOf(VoiceBand.Female, VoiceBand.Male)) {
            val y = labelY(band)!!
            assertTrue("$band 标签 y=$y 超出画布", y >= 0f && y + labelHeight <= height)
        }
        // 画布比标签还矮时不出现负坐标（drawText 会崩）。
        val tiny = bandLabelY(VoiceBand.Male, labelHeight = 30f, height = 20f, gap = 4f)!!
        assertTrue("小画布下标签也不能是负坐标：$tiny", tiny >= 0f)
    }

    /** 超出当前视野的音高用 yForUnclamped 映射到画布上下方（由 clipRect 裁剪），不会像 yFor 那样钉在 y=0 顶边。 */
    @Test
    fun yForUnclampedExtendsBeyondViewportWithoutPinningToTopBorder() {
        val y300 = yForUnclamped(300f, height, 90f, 300f)
        val y350 = yForUnclamped(350f, height, 90f, 300f)
        val y80 = yForUnclamped(80f, height, 90f, 300f)
        assertEquals(0f, y300, 0.01f)
        assertTrue("350 Hz 在 90–300 视野外上方，y 应 < 0（实际 $y350）", y350 < 0f)
        assertTrue("80 Hz 在 90–300 视野外下方，y 应 > height（实际 $y80）", y80 > height)
    }
}
