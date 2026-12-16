package io.github.barista9409.keijiban

import io.github.barista9409.keijiban.data.Sources
import io.github.barista9409.keijiban.render.DocRenderer
import io.github.barista9409.keijiban.ui.viewer.ZoomMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {
    @Test fun driveLinks() {
        assertEquals(
            "https://drive.google.com/uc?export=download&id=abc_DEF-123",
            Sources.normalizeUrl("https://drive.google.com/file/d/abc_DEF-123/view?usp=sharing"),
        )
        assertEquals(
            "https://drive.google.com/uc?export=download&id=xyz",
            Sources.normalizeUrl("https://drive.google.com/open?id=xyz"),
        )
        assertEquals(
            "https://docs.google.com/spreadsheets/d/SHEET1/export?format=pdf",
            Sources.normalizeUrl("https://docs.google.com/spreadsheets/d/SHEET1/edit#gid=0"),
        )
        assertEquals("https://example.com/a.pdf", Sources.normalizeUrl("https://example.com/a.pdf"))
    }

    @Test fun urlFromText() {
        assertEquals("https://example.com/a?b=1", Sources.extractUrl("https://example.com/a?b=1"))
        assertEquals("https://example.com/page", Sources.extractUrl("お知らせ - 例のサイト https://example.com/page"))
        assertEquals("http://example.com/x", Sources.extractUrl("見て（http://example.com/x）"))
        assertEquals("https://example.com/news", Sources.extractUrl("  example.com/news "))
        assertEquals(null, Sources.extractUrl("ただの文"))
        assertEquals(null, Sources.extractUrl(""))
    }

    @Test fun titleFromHtml() {
        assertEquals("お知らせ & 予定", Sources.titleFromHtml("<html><head><TITLE>\n お知らせ &amp; 予定 </title>"))
        assertEquals(null, Sources.titleFromHtml("<html><title> </title>"))
        assertEquals(null, Sources.titleFromHtml("<html>"))
    }

    @Test fun pdfSignature() {
        val head = "\n\n%PDF-1.7\n".toByteArray()
        assertTrue(Sources.looksLikePdf(head, head.size))
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        assertFalse(Sources.looksLikePdf(png, png.size))
    }

    @Test fun htmlSignature() {
        fun check(text: String) = text.toByteArray().let { Sources.looksLikeHtml(it, it.size) }
        assertTrue(check("<!DOCTYPE html>\n<html lang=\"ja\">"))
        assertTrue(check("\uFEFF  <html><head>"))
        assertTrue(check("<!-- 作成 -->\n<!doctype HTML>"))
        assertFalse(check("%PDF-1.7"))
        assertFalse(check("ただの文章です"))
    }

    @Test fun dispositionFileName() {
        assertEquals("授業計画.pdf", Sources.fileNameFromDisposition("attachment; filename*=UTF-8''%E6%8E%88%E6%A5%AD%E8%A8%88%E7%94%BB.pdf"))
        assertEquals("a b.pdf", Sources.fileNameFromDisposition("attachment; filename=\"a b.pdf\""))
    }

    @Test fun samplePlacementMath() {
        // A4 縦（595×842）を 400×400 の枠に全体表示・中央寄せ
        val fit = DocRenderer.placementLtrb(595f, 842f, 400f, 400f, fill = false, align = 0.5f)
        assertEquals(400f, fit[3] - fit[1], 0.01f)
        assertEquals((400f - 595f * 400f / 842f) / 2f, fit[0], 0.01f)
        // 枠いっぱい・上寄せ：幅が枠と同じで、上端が 0
        val fill = DocRenderer.placementLtrb(595f, 842f, 400f, 400f, fill = true, align = 0f)
        assertEquals(400f, fill[2] - fill[0], 0.01f)
        assertEquals(0f, fill[1], 0.01f)
        assertEquals(4, DocRenderer.sampleSizeFor(4000, 3000, 900, 700))
        assertEquals(1, DocRenderer.sampleSizeFor(800, 600, 900, 700))
    }

    @Test fun zoomMath() {
        // 画面より小さいときは中央
        assertEquals(50f, ZoomMath.clamp(-300f, 900f, 1000f), 0.01f)
        // 大きいときは端で止まる
        assertEquals(-1000f, ZoomMath.clamp(-5000f, 2000f, 1000f), 0.01f)
        assertEquals(0f, ZoomMath.clamp(300f, 2000f, 1000f), 0.01f)
        // 上のバー（150）・下のバー（50）に隠れないところで止まる
        assertEquals(150f, ZoomMath.clamp(300f, 2000f, 1000f, 150f, 50f), 0.01f)
        assertEquals(-1050f, ZoomMath.clamp(-5000f, 2000f, 1000f, 150f, 50f), 0.01f)
        // 収まるときは、バーを除いた部分の中央
        assertEquals(150f + (800f - 600f) / 2f, ZoomMath.clamp(0f, 600f, 1000f, 150f, 50f), 0.01f)
        // 指の位置を止めたまま 2 倍
        assertEquals(-100f, ZoomMath.zoomAround(0f, 100f, 1f, 2f), 0.01f)
        // 1 ページは画面に収める
        val one = ZoomMath.layout(listOf(595f to 842f), 1080f, 2000f, 10f)
        assertEquals(1080f, one.contentWidth, 0.01f)
        // 複数ページは幅に合わせて縦に並べる
        val two = ZoomMath.layout(listOf(100f to 200f, 100f to 100f), 500f, 800f, 10f)
        assertEquals(10f + 1000f + 10f + 500f + 10f, two.contentHeight, 0.01f)
    }
}
