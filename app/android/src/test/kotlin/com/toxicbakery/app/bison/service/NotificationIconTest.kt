package com.toxicbakery.app.bison.service

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.NodeList

/**
 * Checks the notification icon drawable and its use in [BisonSessionService].
 *
 * Android uses the alpha channel of a status bar notification icon. The vector drawable must use
 * pure white fills on a transparent background so that the bison head shows clearly.
 */
class NotificationIconTest {

    @Test
    fun notificationIconIsAMonochromeWhite24dpBisonVector() {
        val drawableFile = sourceFile("src/main/res/drawable/ic_stat_bison.xml")
        assertTrue(drawableFile.isFile)

        val document = parse(drawableFile)
        val vector = document.documentElement
        assertEquals("vector", vector.tagName)
        assertEquals("24dp", vector.androidAttribute("width"))
        assertEquals("24dp", vector.androidAttribute("height"))
        assertEquals("72", vector.androidAttribute("viewportWidth"))
        assertEquals("72", vector.androidAttribute("viewportHeight"))

        val paths = document.elements("path")
        assertEquals(3, paths.size)

        for (path in paths) {
            assertEquals("#FFFFFF", path.androidAttribute("fillColor"))
            val data = path.androidAttribute("pathData")
            assertTrue(data.isNotBlank())
            // No path covers the full 72x72 canvas, so the background stays transparent.
            assertFalse(data.contains("M0,0"), "The icon must keep a transparent background.")
            assertFalse(data.contains("L72,72"), "The icon must keep a transparent background.")
        }

        val headCutoutPaths = paths.filter { path -> path.androidAttribute("fillType") == "evenOdd" }
        assertEquals(1, headCutoutPaths.size)
        val headData = headCutoutPaths.single().androidAttribute("pathData")
        assertEquals(4, headData.count { character -> character == 'Z' })
    }

    @Test
    fun sessionServiceUsesBisonNotificationIconForEveryNotification() {
        val serviceSource = sourceFile(
            "src/main/kotlin/com/toxicbakery/app/bison/service/BisonSessionService.kt",
        ).readText()

        val iconArguments = SET_SMALL_ICON_PATTERN
            .findAll(serviceSource)
            .map { match -> match.groupValues[1].trim() }
            .toList()

        assertEquals(3, iconArguments.size)
        assertTrue(iconArguments.all { argument -> argument == "R.drawable.ic_stat_bison" })
        assertFalse(serviceSource.contains("android.R.drawable.stat_notify_"))
    }

    private fun Document.elements(tagName: String): List<Element> = getElementsByTagName(tagName).toElements()

    private fun NodeList.toElements(): List<Element> = (0 until length).map { index -> item(index) as Element }

    private fun Element.androidAttribute(name: String): String = getAttributeNS(ANDROID_NAMESPACE, name)

    private fun parse(file: File): Document = DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder()
        .parse(file)

    private fun sourceFile(path: String): File =
        // Gradle runs unit tests in the module directory. The second path is for a run from the root.
        listOf(File(path), File("app/android/$path")).first { file -> file.isFile }

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
        val SET_SMALL_ICON_PATTERN = Regex("""\.setSmallIcon\(([^)]+)\)""")
    }
}
