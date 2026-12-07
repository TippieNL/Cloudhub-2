package nl.tippie.cloudhub

import nl.tippie.cloudhub.net.FileEntry
import nl.tippie.cloudhub.ui.DeleteRequest
import nl.tippie.cloudhub.ui.LocalCopies
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a delete says before it happens, and how a document is described to the app that opens it. */
class DocumentHandOffTest {

    private fun file(name: String, folder: Boolean = false) =
        FileEntry(name = name, path = "/Docs/$name", isDirectory = folder)

    @Test
    fun `one file is named, and said to go to the trash`() {
        val request = DeleteRequest.of(file("Report.pdf"))
        assertEquals("Delete Report.pdf?", request.title)
        assertTrue(request.body.startsWith("It goes to the trash"), request.body)
        assertTrue(request.body.contains("unless this server is set to delete files permanently"), request.body)
    }

    @Test
    fun `a folder says everything in it goes too`() {
        val request = DeleteRequest.of(file("Holiday", folder = true))
        assertTrue(request.body.startsWith("The folder and everything in it"), request.body)
    }

    @Test
    fun `a selection is counted, or named when it is one item`() {
        val shown = listOf(file("a.txt"), file("b.txt"))
        assertEquals("Delete 2 items?", DeleteRequest.of(setOf("/Docs/a.txt", "/Docs/b.txt"), shown).title)
        assertEquals("Delete a.txt?", DeleteRequest.of(setOf("/Docs/a.txt"), shown).title)
        // Selected, then filtered out of sight: still asked about, unnamed.
        assertEquals("Delete this item?", DeleteRequest.of(setOf("/Docs/gone.txt"), shown).title)
        assertEquals(listOf("/Docs/a.txt", "/Docs/b.txt"), DeleteRequest.of(setOf("/Docs/a.txt", "/Docs/b.txt"), shown).paths)
    }

    @Test
    fun `a document is typed by Android's table first`() {
        val table = mapOf("pdf" to "application/pdf", "txt" to "text/plain")
        assertEquals("application/pdf", LocalCopies.documentType("PDF") { table[it] })
    }

    @Test
    fun `text the table does not know is still text, and anything else is any type`() {
        val none: (String) -> String? = { null }
        assertEquals("text/plain", LocalCopies.documentType("md", none))
        assertEquals("text/plain", LocalCopies.documentType("yaml", none))
        assertEquals("*/*", LocalCopies.documentType("xyz", none))
    }
}
