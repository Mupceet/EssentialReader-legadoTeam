package io.legado.app.eink.bridge

import io.legado.app.eink.contract.ReaderTipVisual
import io.legado.app.help.config.ReaderInfoTemplate
import io.legado.app.help.config.ReaderInfoValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 页眉/页脚槽位解析契约（ReaderTipSlots 宿主义务，0.8.5 起
 * headerFooterTipSlots 端口视觉跨桥）：电量图形保持视觉类型——框内数值
 * （`{电量图标数值}`）投 BATTERY_INNER、框内填充（`{电量图标}`）纯图标投
 * BATTERY_ICON；混合槽（文本+图形）保文本投 BATTERY_INNER（模块图形槽中
 * 只有 BATTERY_INNER 绘制槽位文本）；纯文本槽 TEXT；空文本槽 null。
 */
class ReaderTipSlotTest {

    /** 数值基构型：时间 08:05、电量 85%、页 2/10、章节 3/100。 */
    private fun values(
        chapterTitle: String = "第三章 试炼",
        time: String = "08:05",
        battery: Int = 85,
    ) = ReaderInfoValues(
        bookName = "测试书名",
        chapterTitle = chapterTitle,
        time = time,
        battery = battery,
        page = "2",
        totalPages = "10",
        readProgress = "12.3%",
        chapter = "3",
        totalChapters = "100",
    )

    @Test
    fun `框内填充图标纯图形槽投 BATTERY_ICON`() {
        val slot = renderTipSlot(ReaderInfoTemplate.BATTERY_ICON, values())!!
        assertEquals("", slot.text)
        assertEquals(ReaderTipVisual.BATTERY_ICON, slot.visual)
        assertEquals(85, slot.batteryPercent)
    }

    @Test
    fun `框内数值图标投 BATTERY_INNER`() {
        val slot = renderTipSlot(ReaderInfoTemplate.BATTERY_NUMBER_ICON, values())!!
        assertEquals("", slot.text)
        assertEquals(ReaderTipVisual.BATTERY_INNER, slot.visual)
        assertEquals(85, slot.batteryPercent)
    }

    @Test
    fun `时间加图标混合槽保文本投 BATTERY_INNER`() {
        // 遗留「时间+电量」档折叠为 `{时间}  {电量图标}`：模块 BATTERY_ICON
        // 不绘制槽位文本，混合槽改投 BATTERY_INNER 随行携带时间文本
        val slot = renderTipSlot(
            "${ReaderInfoTemplate.TIME}  ${ReaderInfoTemplate.BATTERY_ICON}",
            values(),
        )!!
        assertEquals("08:05  ", slot.text)
        assertEquals(ReaderTipVisual.BATTERY_INNER, slot.visual)
        assertEquals(85, slot.batteryPercent)
    }

    @Test
    fun `时间加数值图标混合槽投 BATTERY_INNER`() {
        val slot = renderTipSlot(
            "${ReaderInfoTemplate.TIME} ${ReaderInfoTemplate.BATTERY_NUMBER_ICON}",
            values(),
        )!!
        assertEquals("08:05 ", slot.text)
        assertEquals(ReaderTipVisual.BATTERY_INNER, slot.visual)
    }

    @Test
    fun `同槽多电量部件取首个`() {
        // 模块单图形槽：首个部件定形态（完整模式逐个全画，有意偏差）
        val slot = renderTipSlot(
            "${ReaderInfoTemplate.BATTERY_ICON}${ReaderInfoTemplate.BATTERY_NUMBER_ICON}",
            values(),
        )!!
        assertEquals(ReaderTipVisual.BATTERY_ICON, slot.visual)
    }

    @Test
    fun `纯文本与混合文本模板投 TEXT`() {
        val plain = renderTipSlot(ReaderInfoTemplate.CHAPTER_TITLE, values())!!
        assertEquals("第三章 试炼", plain.text)
        assertEquals(ReaderTipVisual.TEXT, plain.visual)
        assertEquals(
            "第2/10页",
            renderTipSlot("第${ReaderInfoTemplate.PAGE}/${ReaderInfoTemplate.TOTAL_PAGES}页", values())!!.text,
        )
        assertEquals(
            "测试书名 08:05",
            renderTipSlot("${ReaderInfoTemplate.BOOK_NAME} ${ReaderInfoTemplate.TIME}", values())!!.text,
        )
        // 电量百分比本就是文本占位（`NN%`），不投图形
        assertEquals(
            "85%",
            renderTipSlot(ReaderInfoTemplate.BATTERY, values())!!.text,
        )
    }

    @Test
    fun `空模板与无文本槽为 null`() {
        assertNull(renderTipSlot("", values()))
        // 未知 token 原样保留（解析器兜底口径，不抛异常）
        assertEquals("{未知}", renderTipSlot("{未知}", values())!!.text)
    }

    @Test
    fun `电量钳制到 0_100`() {
        assertEquals(
            0,
            renderTipSlot(ReaderInfoTemplate.BATTERY_ICON, values(battery = -5))!!.batteryPercent,
        )
        assertEquals(
            100,
            renderTipSlot(ReaderInfoTemplate.BATTERY_ICON, values(battery = 130))!!.batteryPercent,
        )
    }
}
