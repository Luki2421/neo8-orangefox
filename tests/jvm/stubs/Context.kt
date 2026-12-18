package android.content
import android.net.Uri
class Context { val contentResolver: Resolver get() = error("No Android I/O in JVM checks") }
class Resolver {
    fun openInputStream(uri: Uri): java.io.InputStream? = error("SAF unavailable")
    fun query(uri: Uri, projection: Array<String>, selection: String?, args: Array<String>?, order: String?): Cursor? = error("SAF unavailable")
}
class Cursor : java.io.Closeable {
    override fun close() {}
    fun moveToNext(): Boolean = false
    fun getString(i: Int): String = error("SAF unavailable")
    fun getLong(i: Int): Long = error("SAF unavailable")
    fun isNull(i: Int): Boolean = error("SAF unavailable")
}
