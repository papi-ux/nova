package com.papi.nova.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PolarisGamePosterRenderTest {
    @Test fun markStaysFixedWhileTitleAndRuleFollowTheReadingDirection() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val matte = 0xff2a2840.toInt()
        val cyan = 0xffc8d6e5.toInt()
        val purple = 0xff7c73ff.toInt()
        listOf("Longshot" to false, "رحلة بين النجوم" to true, "星の図書館と遠い銀河の旅人たち" to false).forEach { (title, rtl) ->
            val bitmap = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
            instrumentation.runOnMainSync {
                PolarisGamePoster(instrumentation.targetContext, title).apply { setBounds(0, 0, 400, 600) }
                    .draw(Canvas(bitmap))
            }
            fun extent(color: Int, from: Int, until: Int): Rect {
                val area = Rect()
                for (y in from until until) for (x in 0 until bitmap.width) {
                    if (bitmap.getPixel(x, y) == color) area.union(x, y, x + 1, y + 1)
                }
                return area
            }
            val mark = extent(cyan, 0, 158)
            val rule = extent(purple, 158, 465)
            val name = extent(cyan, 158, 465)
            assertTrue("Polaris mark on $title: $mark", mark.width() > 100 && mark.left in 40..45 && mark.right <= 152)
            assertEquals("rule inset on $title", if (rtl) 324 else 40, rule.left)
            assertEquals(36, rule.width())
            assertTrue("title bounds on $title: $name", !name.isEmpty && name.bottom <= 465 && name.top > rule.bottom)
            assertTrue("native text start on $title: $name", if (rtl) name.right in 350..360 else name.left in 40..49)
            for (x in listOf(0, 20, 379, 399)) for (y in listOf(0, 22, 520, 599)) {
                assertEquals("opaque field outside ink on $title", matte, bitmap.getPixel(x, y))
            }
        }
    }
}
