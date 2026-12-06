package io.github.barista9409.keijiban

import io.github.barista9409.keijiban.render.HtmlRenderer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class HtmlStateTest {
    @Test fun parseTabs() {
        // 入力は [radio0, radio1, radio2, checkbox]。タブは radio の 3 つで、今は 2 つめ
        val json = """{"y":120,"max":5000,"h":300,"i":[0,1,0,1],
            "g":[{"k":0,"l":"全学年","c":0},{"k":1,"l":"1年","c":1},{"k":2,"l":"2年","c":0}]}"""
        val info = HtmlRenderer.PageInfo.parse(json)!!
        assertEquals(listOf("全学年", "1年", "2年"), info.tabs.map { it.first })
        assertEquals(1, info.currentTab)
        assertEquals(120, info.y)
        // 「2年」を選んだときの並び：ほかのタブは外れ、チェックボックスはそのまま
        assertArrayEquals(intArrayOf(0, 0, 1, 1), info.tabs[2].second)
    }

    @Test fun parseWithoutTabs() {
        val info = HtmlRenderer.PageInfo.parse("""{"y":0,"max":0,"h":300,"i":[],"g":null}""")!!
        assertEquals(0, info.tabs.size)
        assertNull(HtmlRenderer.PageInfo.parse("壊れた"))
    }
}
