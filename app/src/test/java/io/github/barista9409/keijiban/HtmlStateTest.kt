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

    @Test fun modifyState() {
        val before = """{"i":[1,0],"d":[1],"a":"#m-1","o":10,"dy":50}"""
        // タブを変えたら位置は先頭に戻す
        val tab = JSONObject(HtmlRenderer.modifyState(before, intArrayOf(0, 1), null))
        assertEquals("[0,1]", tab.getJSONArray("i").toString())
        assertFalse(tab.has("a"))
        assertEquals(0, tab.getInt("dy"))
        assertEquals("[1]", tab.getJSONArray("d").toString())
        // ▼ は dy だけ変える
        val down = JSONObject(HtmlRenderer.modifyState(before, null, 290))
        assertEquals("#m-1", down.getString("a"))
        assertEquals(290, down.getInt("dy"))
        // 状態がなくても使える
        assertEquals(10, JSONObject(HtmlRenderer.modifyState(null, null, 10)).getInt("dy"))
    }

    @Test
    fun tapState() {
        val before = """{"i":[1,0],"d":[0],"a":"#m-1","o":10,"dy":50}"""
        val captured = """{"i":[0,1],"d":[1],"a":"#m-2","o":-3}"""
        // 最後に見ていた所から：選択も位置も新しくし、▲▼ のずれは 0 に戻す
        val follow = JSONObject(HtmlRenderer.mergeTapState(before, captured, true))
        assertEquals("[0,1]", follow.getJSONArray("i").toString())
        assertEquals("[1]", follow.getJSONArray("d").toString())
        assertEquals("#m-2", follow.getString("a"))
        assertEquals(0, follow.getInt("dy"))
        // ページの先頭から：選択だけ新しくし、位置はそのまま
        val top = JSONObject(HtmlRenderer.mergeTapState(before, captured, false))
        assertEquals("[0,1]", top.getJSONArray("i").toString())
        assertEquals("#m-1", top.getString("a"))
        assertEquals(50, top.getInt("dy"))
        // 一番上で押したとき（位置なし）
        val noAnchor = JSONObject(HtmlRenderer.mergeTapState(before, """{"i":[1,0],"d":[0],"a":null,"o":0}""", true))
        assertFalse(noAnchor.has("a"))
    }
}
