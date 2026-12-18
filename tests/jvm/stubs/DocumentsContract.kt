package android.provider
import android.net.Uri
object DocumentsContract {
    object Document {
        const val COLUMN_DOCUMENT_ID = "id"
        const val COLUMN_DISPLAY_NAME = "name"
        const val COLUMN_MIME_TYPE = "type"
        const val COLUMN_SIZE = "size"
        const val MIME_TYPE_DIR = "directory"
    }
    fun buildChildDocumentsUriUsingTree(tree: Uri, id: String): Uri = error("SAF unavailable")
    fun buildDocumentUriUsingTree(tree: Uri, id: String): Uri = error("SAF unavailable")
    fun getTreeDocumentId(tree: Uri): String = error("SAF unavailable")
}
