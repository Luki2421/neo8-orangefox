package pl.luki.frankenflasher.firmware

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import pl.luki.frankenflasher.fastboot.ImageSource
import java.io.InputStream

/** Obraz firmware: z folderu SAF albo zwykly plik (Franken). */
class DocImage(override val name: String, override val size: Long, val uri: Uri?, private val opener: () -> InputStream) : ImageSource {
    constructor(ctx: Context, uri: Uri, name: String, size: Long) :
        this(name, size, uri, { ctx.contentResolver.openInputStream(uri) ?: throw java.io.IOException("Nie mozna otworzyc $name") })
    constructor(f: java.io.File) : this(f.name, f.length(), null, { f.inputStream() })
    override fun open(): InputStream = opener()
    val base get() = name.substringBeforeLast('.')
}

/** Obraz w pamieci (np. spatchowany vbmeta). */
class BytesImage(override val name: String, private val data: ByteArray) : ImageSource {
    override val size get() = data.size.toLong()
    override fun open(): InputStream = data.inputStream()
}

class FirmwareFolder(
    groups: Map<String, List<DocImage>>,
    missing: Set<String> = emptySet(),
    hashes: Map<String, String> = emptyMap(),
    /** Podpisane obrazy lancucha startowego odlozone przy rozpakowaniu pakietu EDL - komplet jest niepelny. */
    val aside: Set<String> = emptySet(),
) {
    val missing = missing.toSet()
    val hashes = hashes.toMap()
    val groups = groups.mapValues { it.value.toList() }
    operator fun get(g: String): List<DocImage> = groups[g].orEmpty()
    private val arb = java.util.concurrent.ConcurrentHashMap<DocImage, Int>()
    /** Indeks anti-rollback obrazu; null = brak podpisu ELF albo nieczytelny. Czytany raz na folder. */
    fun arb(img: DocImage): Int? = arb.getOrPut(img) { pl.luki.frankenflasher.franken.BootChain.arbIndex(img.size) { img.open() } ?: -1 }.takeIf { it >= 0 }
    fun summary(): String = GROUPS.joinToString("\n") { g ->
        val l = this[g]
        if (l.isEmpty()) "$g: -" else "$g: ${l.size} (${l.sumOf { it.size } / (1 shl 20)} MB)"
    }

    companion object {
        val GROUPS = listOf("CRITICAL", "EXTRA", "MODEM", "BOOTLOADER", "SUPER", "SYSTEM")

        const val MANIFEST = "franken-sha256.txt"

        /** Identical policy for direct files and SAF, including incomplete service packages. */
        private fun checked(groups: Map<String, List<DocImage>>, metadata: (String) -> String?): FirmwareFolder {
            val available = groups.values.flatten().map { it.base }.toSet()
            val required = mutableSetOf<String>()
            val hashes = mutableMapOf<String, String>()
            val service = metadata("franken_service.txt")
            service?.lineSequence()?.firstOrNull { it.startsWith("incomplete=") }
                ?.substringAfter('=')?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.let { required.addAll(it) }
            val system = groups["SYSTEM"].orEmpty().map { it.base }.toSet()
            val absent = mutableSetOf<String>()
            metadata("super_groups.txt")?.lineSequence()?.forEach { line ->
                line.trim().split(Regex("\\s+"), limit = 3).getOrNull(2)?.split(',')?.forEach {
                    val part = it.trim().removeSuffix("_a").removeSuffix("_b")
                    if (part.isNotEmpty() && part !in system) absent += part
                }
            }
            metadata(MANIFEST)?.let { manifest ->
                val lines = manifest.lines().filter { it.isNotBlank() }
                if (lines.size < 2 || lines.lastOrNull() != "COMPLETE") absent += MANIFEST
                val listed = mutableSetOf<String>()
                for (line in lines.dropLast(1)) {
                    val name = line.substringBefore(' ')
                    val digest = line.substringAfter(' ', "")
                    if (name.startsWith("preloader", true)) continue
                    if (!listed.add(name) || name.isBlank() || (digest != "-" && !Regex("[0-9a-fA-F]{64}").matches(digest)))
                        throw java.io.IOException("Invalid $MANIFEST")
                    required += name
                    if (digest != "-") hashes[name] = digest
                }
            }
            return FirmwareFolder(groups, absent + (required - available), hashes, pl.luki.frankenflasher.franken.BootChain.aside(service))
        }

        fun fromDirectory(dir: java.io.File): FirmwareFolder {
            val groups = GROUPS.associateWith { g ->
                java.io.File(dir, g).listFiles { f -> f.isFile && f.name.endsWith(".img", true) &&
                    f.length() > 0 && !f.name.startsWith("preloader", true) }.orEmpty()
                    .sortedBy { it.name }.map { DocImage(it) }
            }.filterValues { it.isNotEmpty() }
            return checked(groups) { java.io.File(dir, it).takeIf { f -> f.isFile }?.readText() }
        }

        private class Child(val id: String, val name: String, val isDir: Boolean, val size: Long)

        private fun children(ctx: Context, tree: Uri, docId: String): List<Child> {
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val out = ArrayList<Child>()
            ctx.contentResolver.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                ),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    out += Child(
                        c.getString(0), c.getString(1) ?: "",
                        c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                        if (c.isNull(3)) 0 else c.getLong(3),
                    )
                }
            }
            return out
        }

        fun scan(ctx: Context, tree: Uri, rootId: String = DocumentsContract.getTreeDocumentId(tree)): FirmwareFolder {
            val groups = HashMap<String, List<DocImage>>()
            val root = children(ctx, tree, rootId)
            for (dir in root.filter { it.isDir }) {
                val g = dir.name.uppercase()
                if (g !in GROUPS) continue
                if (g in groups) throw java.io.IOException("Duplicate group $g")
                groups[g] = children(ctx, tree, dir.id)
                    .filter { !it.isDir && it.name.endsWith(".img", true) && !it.name.startsWith("preloader", true) && it.size > 0 }
                    .map { DocImage(ctx, DocumentsContract.buildDocumentUriUsingTree(tree, it.id), it.name, it.size) }
                    .sortedBy { it.name }
            }
            return checked(groups) { name ->
                val matches = root.filter { !it.isDir && it.name == name }
                if (matches.size > 1) throw java.io.IOException("Duplicate $name")
                matches.singleOrNull()?.let { entry ->
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, entry.id)
                    ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: throw java.io.IOException("Cannot read $name")
                }
            }
        }
    }
}
