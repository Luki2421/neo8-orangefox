package pl.luki.frankenflasher.franken

import pl.luki.frankenflasher.tr
import java.io.File
import java.io.IOException

/**
 * Usuwanie aplikacji systemowych z obrazow EROFS (debloat) przy budowaniu super flashera / Frankena.
 * Klucz wyboru: "obraz:sciezka", np. "my_heytap:app/GoogleContacts".
 * Obrazy ext4 (dawcy AOSP: system, system_ext) - lista aplikacji z [Ext4Reader]; usuwanie po przepisaniu na EROFS
 * ([toErofs]), tylko gdy fstab vendora bazy montuje dana partycje takze jako erofs (vendor.img czytany przez [cat]).
 */
class Debloat(private val log: (String) -> Unit, private val check: ((File) -> Int)? = null,
              private val toErofs: ((File, File) -> Unit)? = null, private val cat: ((File, String) -> ByteArray?)? = null) {

    class App(val image: String, val path: String, val size: Long, val apk: String? = null) {
        val key get() = "$image:$path"
        val name get() = path.substringAfterLast('/')
        /** Nazwa pakietu z AndroidManifest.xml (null gdy nie odczytano). */
        @Volatile var pkg: String? = null
    }

    companion object {
        /** Katalogi z aplikacjami (tez wariant system-as-root w system.img). */
        val ROOTS = listOf("app", "priv-app", "del-app", "del-app-pre", "reserve", "system/app", "system/priv-app")
        /** Obraz -> punkt montowania w fstab (obrazy, ktore dawca AOSP moze miec w ext4). */
        private val MOUNTS = mapOf("system" to "/system", "system_ext" to "/system_ext", "product" to "/product")
        private val WS = Regex("\\s+")
    }

    /**
     * [pkgOf] (obraz, sciezka APK) -> nazwa pakietu; czytane rownolegle (4 procesy dump.erofs naraz).
     */
    fun scan(images: Map<String, File>, pkgOf: ((File, String) -> String?)? = null): List<App> {
        val out = ArrayList<App>()
        for ((img, f) in images.toSortedMap()) {
            try {
                if (Ext4Reader.isExt4(f)) Ext4Reader(f).use { r ->
                    for (root in ROOTS) {
                        for (n in r.list(root).orEmpty().sorted()) {
                            val path = "$root/$n"
                            val files = r.list(path) ?: continue
                            val apks = files.filter { it.endsWith(".apk") }
                            val apk = (apks.firstOrNull { it == "$n.apk" } ?: apks.firstOrNull())?.let { "$path/$it" }
                            out += App(img, path, ext4Size(r, path, 3), apk)
                        }
                    }
                } else ErofsPatcher(f, readOnly = true).use { p ->
                    for (root in ROOTS) {
                        val l = p.list(root) ?: continue
                        for (d in l.filter { it.type == 2 }) {
                            val path = "$root/${d.name}"
                            val apks = p.list(path).orEmpty().filter { it.type == 1 && it.name.endsWith(".apk") }.map { it.name }
                            val apk = (apks.firstOrNull { it == "${d.name}.apk" } ?: apks.firstOrNull())?.let { "$path/$it" }
                            out += App(img, path, dirSize(p, path, 3), apk)
                        }
                    }
                }
            } catch (e: Exception) { log(tr("debloat: pomijam $img (${e.message})", "debloat: skipping $img (${e.message})", "debloat: пропускаю $img (${e.message})")) }
        }
        if (pkgOf != null) {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
            try {
                out.filter { it.apk != null }.map { a ->
                    pool.submit { a.pkg = try { pkgOf(images.getValue(a.image), a.apk!!) } catch (_: Exception) { null } }
                }.forEach { it.get() }
            } finally { pool.shutdownNow() }
            log(tr("debloat: nazwy pakietow odczytane dla ${out.count { it.pkg != null }} z ${out.size} aplikacji",
                "debloat: package names read for ${out.count { it.pkg != null }} of ${out.size} apps",
                "debloat: имена пакетов прочитаны для ${out.count { it.pkg != null }} из ${out.size} приложений"))
        }
        return out.sortedBy { it.name.lowercase() }
    }

    private fun ext4Size(r: Ext4Reader, path: String, depth: Int): Long {
        var s = 0L
        for (n in r.list(path).orEmpty()) {
            val p = "$path/$n"
            val sub = if (depth > 0) r.list(p) else null
            s += if (sub != null) ext4Size(r, p, depth - 1) else r.fileSize(p) ?: 0
        }
        return s
    }

    /** fstab vendora bazy: punkt montowania -> typy systemow plikow (pusta mapa, gdy nie da sie odczytac). */
    private fun fstabTypes(vendor: File?): Map<String, Set<String>> {
        val c = cat ?: return emptyMap()
        if (vendor == null || !vendor.isFile) return emptyMap()
        val names = try {
            ErofsPatcher(vendor, readOnly = true).use { p -> p.list("etc").orEmpty().filter { it.type == 1 && it.name.startsWith("fstab.") }.map { it.name } }
        } catch (_: Exception) { emptyList() }
        val types = HashMap<String, MutableSet<String>>()
        for (n in names) {
            val txt = try { c(vendor, "etc/$n")?.let { String(it) } } catch (_: Exception) { null } ?: continue
            for (l in txt.lines()) {
                val col = l.trim().split(WS)
                if (col.size < 3 || col[0].startsWith("#")) continue
                types.getOrPut(col[1]) { HashSet() } += col[2]
            }
        }
        return types
    }

    private fun dirSize(p: ErofsPatcher, path: String, depth: Int): Long {
        val l = p.list(path) ?: return 0
        var s = 0L
        for (e in l) {
            if (e.type == 1) s += p.inode(e.nid).size
            else if (e.type == 2 && depth > 0) s += dirSize(p, "$path/${e.name}", depth - 1)
        }
        return s
    }

    /**
     * Usuwa wybrane katalogi aplikacji. Obrazy z wyborem sa kopiowane do [workDir] (oryginaly bez zmian).
     * Zwraca mape nazwa -> obraz (podmienione albo oryginalne).
     */
    fun apply(images: Map<String, File>, remove: Set<String>, workDir: File, step: (String) -> Unit = {}): Map<String, File> {
        if (remove.isEmpty()) return images
        val res = LinkedHashMap(images)
        workDir.mkdirs()
        var total = 0
        var fstab: Map<String, Set<String>>? = null
        for ((img, f) in images) {
            val paths = remove.filter { it.startsWith("$img:") }.map { it.substringAfter(':') }
            if (paths.isEmpty()) continue
            val ext4 = Ext4Reader.isExt4(f)
            val present = try {
                if (ext4) Ext4Reader(f).use { r -> paths.filter { r.list(it) != null } }
                else ErofsPatcher(f, readOnly = true).use { p -> paths.filter { p.exists(it) } }
            } catch (e: Exception) {
                log(tr("debloat: $img - nie da sie odczytac (${e.message}) - pomijam ${paths.size} pozycji",
                    "debloat: $img - unreadable (${e.message}) - skipping ${paths.size} entries",
                    "debloat: $img - не читается (${e.message}) - пропускаю записей: ${paths.size}"))
                continue
            }
            if (present.isEmpty()) continue
            val names = present.joinToString { it.substringAfterLast('/') }
            if (ext4) {
                val mnt = MOUNTS[img]
                val types = mnt?.let { (fstab ?: fstabTypes(images["vendor"]).also { m -> fstab = m })[it] }
                if (toErofs == null || types == null || "erofs" !in types) {
                    log(tr("debloat: $img to ext4, a fstab bazy montuje ${mnt ?: img} jako ${types?.joinToString() ?: "(brak wpisu)"} - nie usuwam ${present.size}: $names",
                        "debloat: $img is ext4 and the base fstab mounts ${mnt ?: img} as ${types?.joinToString() ?: "(no entry)"} - not removing ${present.size}: $names",
                        "debloat: $img в ext4, а fstab базы монтирует ${mnt ?: img} как ${types?.joinToString() ?: "(нет записи)"} - не удаляю ${present.size}: $names"))
                    continue
                }
            }
            step(tr("debloat: $img", "debloat: $img", "debloat: $img"))
            val out = File(workDir, "$img.img")
            if ((ext4 || out.canonicalPath != f.canonicalPath) && workDir.usableSpace < f.length() + (64L shl 20)) throw IOException(tr("debloat: za malo miejsca na kopie $img", "debloat: not enough space to copy $img", "debloat: недостаточно места для копирования $img"))
            if (ext4) {
                // ext4 -> EROFS (kazdy wpis sprawdzony ze zrodlem); przy bledzie obraz zostaje bez zmian
                val tmp = File(workDir, "$img.erofs.tmp")
                val t0 = System.currentTimeMillis()
                try {
                    toErofs!!.invoke(f, tmp)
                    out.delete()
                    if (!tmp.renameTo(out)) throw IOException("rename $tmp")
                } catch (e: Exception) {
                    tmp.delete()
                    log(tr("debloat: $img ext4 -> EROFS nie wyszlo (${e.message}) - nie usuwam ${present.size}: $names",
                        "debloat: $img ext4 -> EROFS failed (${e.message}) - not removing ${present.size}: $names",
                        "debloat: $img ext4 -> EROFS не получилось (${e.message}) - не удаляю ${present.size}: $names"))
                    continue
                }
                log(tr("debloat: $img ext4 -> EROFS (${(System.currentTimeMillis() - t0) / 1000} s; fstab bazy montuje ${MOUNTS[img]} jako ${fstab?.get(MOUNTS[img])?.joinToString()})",
                    "debloat: $img ext4 -> EROFS (${(System.currentTimeMillis() - t0) / 1000} s; the base fstab mounts ${MOUNTS[img]} as ${fstab?.get(MOUNTS[img])?.joinToString()})",
                    "debloat: $img ext4 -> EROFS (${(System.currentTimeMillis() - t0) / 1000} с; fstab базы монтирует ${MOUNTS[img]} как ${fstab?.get(MOUNTS[img])?.joinToString()})"))
            } else if (out.canonicalPath != f.canonicalPath) {
                f.inputStream().use { i -> out.outputStream().use { o -> i.copyTo(o, 4 shl 20) } }
            }
            ErofsPatcher(out).use { p ->
                for (path in present) p.delete(path)
                p.commit()
            }
            check?.let { c -> val rc = c(out); if (rc != 0) throw IOException(tr("fsck.erofs $img po debloat: kod $rc", "fsck.erofs $img after debloat: code $rc", "fsck.erofs $img после debloat: код $rc")) }
            log(tr("debloat: $img - usunieto ${present.size}: ", "debloat: $img - removed ${present.size}: ", "debloat: $img - удалено ${present.size}: ") + names)
            total += present.size
            res[img] = out
        }
        if (total > 0) log(tr("debloat: razem usunieto $total aplikacji", "debloat: removed $total apps in total", "debloat: всего удалено приложений: $total"))
        return res
    }
}
