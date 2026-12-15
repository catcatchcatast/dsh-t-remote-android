package com.labteto.dshmobile.ui.screens.main

import com.labteto.dshmobile.testing.assertEquals
import com.labteto.dshmobile.testing.assertNull
import kotlin.test.Test

/** Which link targets in a reply open as a workspace file, on both platforms. */
class PreviewPathTest {

    @Test
    fun `a relative path opens as itself without its anchor`() {
        assertEquals("app/src/Main.kt", previewPath("app/src/Main.kt"))
        assertEquals("app/src/Main.kt", previewPath(" <app/src/Main.kt#L12> "))
    }

    @Test
    fun `a Windows path with either slash opens as itself`() {
        assertEquals("C:\\Users\\demo\\a.txt", previewPath("C:\\Users\\demo\\a.txt"))
        assertEquals("C:/Users/demo/a.txt", previewPath("C:/Users/demo/a.txt"))
        assertEquals("C:/Users/demo/a.txt", previewPath("C:/Users/demo/a.txt#L1349"))
        assertEquals("D:/Program Files/a b.png", previewPath("D:/Program%20Files/a%20b.png"))
    }

    @Test
    fun `a file URI opens as its decoded path`() {
        assertEquals("C:/Users/demo/my notes.md", previewPath("file:///C:/Users/demo/my%20notes.md"))
        assertEquals("D:/project/双目成像/截图 1.png", previewPath("file:///D:/project/双目成像/截图 1.png#L10-L20"))
        assertEquals("D:/project/双目成像/截图 1.png", previewPath("file:///D%3A/project/%E5%8F%8C%E7%9B%AE%E6%88%90%E5%83%8F/%E6%88%AA%E5%9B%BE%201.png"))
        assertEquals("D:/Honor/实体.JPG", previewPath("file://localhost/D:/Honor/%E5%AE%9E%E4%BD%93.JPG"))
        assertEquals("/home/user/pic.png", previewPath("file:///home/user/pic.png"))
    }

    @Test
    fun `an anchor alone or another scheme opens nothing`() {
        assertNull(previewPath("#section"))
        assertNull(previewPath(""))
        assertNull(previewPath("intent://scan"))
        assertNull(previewPath("mailto:someone@example.com"))
        assertNull(previewPath("https://example.com/a.md"))
    }
}
