package pl.luki.frankenflasher.perf

import android.content.Context
import android.net.Uri
import pl.luki.frankenflasher.tr
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Integralnosc Play z rootem: wlasny keybox.xml dla TrickyStore / TEESimulator i pif.json dla modulu PIF.
 * Aplikacja tylko sprawdza pliki i kladzie je tam, gdzie czytaja je moduly (podszywanie robi Zygisk / TrickyStore):
 *  - keybox: /data/adb/tricky_store/keybox.xml (dziala od razu), target.txt musi obejmowac Uslugi Play i Sklep;
 *  - Play Integrity Fork (osm0sis): custom.pif.json w katalogu modulu (custom.pif.prop odkladany, zeby uzyty byl JSON), killpi.sh;
 *  - PIF Inject (KOWX712, inject-s): tylko pif.prop - wartosci z pif.json wpisywane do pif.prop, opcje modulu zostaja;
 *  - oryginal chitermana / starsze: /data/adb/pif.json (i pif.json modulu, jesli jest).
 * Przed kazda podmiana kopia poprzedniego pliku obok (.bak-RRRRMMDD-GGMMSS). Klucze prywatne nie trafiaja do logow.
 */
object Integrity {
    private const val TS = "/data/adb/tricky_store"
    private const val PIFM = "/data/adb/modules/playintegrityfix"

    enum class PifKind { NONE, FORK, PROP, LEGACY }

    class PifState(val kind: PifKind, val name: String, val version: String, val author: String, val disabled: Boolean,
                   val files: Set<String>, val fingerprints: List<Pair<String, String>>) {
        val label get() = when (kind) {
            PifKind.NONE -> tr("brak modulu PIF (playintegrityfix)", "no PIF module (playintegrityfix)", "нет модуля PIF (playintegrityfix)")
            else -> listOf(name.ifBlank { "playintegrityfix" }, version).filter { it.isNotBlank() }.joinToString(" ")
        }
    }

    class Status(val root: Boolean, val rootMsg: String, val tsDir: Boolean, val tsModules: List<String>,
                 val keybox: IntegrityFiles.KeyboxInfo?, val keyboxErr: String?, val target: String?, val pif: PifState)

    /** Plan do potwierdzenia: kroki w oknie, skrypt su i dane na jego stdin. */
    class Plan(val title: String, val steps: List<String>, val script: String, val data: ByteArray)

    /** su z danymi na stdin; wynik: kod i polaczone wyjscie. */
    fun su(script: String, data: ByteArray? = null, timeoutSec: Long = 60): Pair<Int, String> {
        val p = try { ProcessBuilder("su", "-c", script).redirectErrorStream(true).start() } catch (e: Exception) { return -1 to (e.message ?: "su") }
        val out = StringBuilder()
        val t = Thread { try { p.inputStream.bufferedReader().forEachLine { synchronized(out) { out.appendLine(it) } } } catch (_: Exception) {} }.apply { start() }
        try { p.outputStream.use { o -> if (data != null) o.write(data) } } catch (_: IOException) {}
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroy(); return -2 to "timeout" }
        t.join(3000)
        return p.exitValue() to synchronized(out) { out.toString() }
    }

    fun read(ctx: Context, uri: Uri): ByteArray {
        val b = ctx.contentResolver.openInputStream(uri)?.use { i ->
            val buf = java.io.ByteArrayOutputStream()
            val tmp = ByteArray(64 * 1024)
            while (true) { val n = i.read(tmp); if (n < 0) break; buf.write(tmp, 0, n); if (buf.size() > IntegrityFiles.MAX_SIZE) break }
            buf.toByteArray()
        } ?: throw IOException(tr("Nie mozna otworzyc pliku", "Cannot open the file", "Не удаётся открыть файл"))
        return b
    }

    private fun block(out: String, tag: String): String? {
        val a = out.indexOf("@$tag-BEGIN\n"); if (a < 0) return null
        val b = out.indexOf("\n@$tag-END", a); if (b < 0) return null
        return out.substring(a + tag.length + 8, b)
    }

    fun status(): Status {
        val script = """
T=$TS; M=$PIFM
echo "@ID $(id -u)"
[ -d ${'$'}T ] && echo "@TS 1"
for d in /data/adb/modules/*; do
  p=${'$'}d/module.prop; [ -f ${'$'}p ] || continue
  if grep -qiE '^(id|name)=.*(tricky|teesim)' ${'$'}p; then n=${'$'}(sed -n 's/^name=//p' ${'$'}p | head -n 1); [ -f ${'$'}d/disable ] && n="${'$'}n (OFF)"; echo "@TSMOD ${'$'}n"; fi
done
if [ -f ${'$'}T/keybox.xml ]; then echo "@KB-BEGIN"; cat ${'$'}T/keybox.xml; echo; echo "@KB-END"; fi
if [ -f ${'$'}T/target.txt ]; then echo "@TG-BEGIN"; cat ${'$'}T/target.txt; echo; echo "@TG-END"; fi
if [ -d ${'$'}M ]; then
  echo "@PIF 1"
  { [ -f ${'$'}M/disable ] || [ -f ${'$'}M/remove ]; } && echo "@PIFOFF 1"
  echo "@PIFNAME ${'$'}(sed -n 's/^name=//p' ${'$'}M/module.prop | head -n 1)"
  echo "@PIFVER ${'$'}(sed -n 's/^version=//p' ${'$'}M/module.prop | head -n 1)"
  echo "@PIFAUTHOR ${'$'}(sed -n 's/^author=//p' ${'$'}M/module.prop | head -n 1)"
  for f in killpi.sh migrate.sh autopif2.sh example.pif.json example.pif.prop custom.pif.json custom.pif.prop pif.prop pif.json; do [ -f ${'$'}M/${'$'}f ] && echo "@PIFFILE ${'$'}f"; done
fi
for f in ${'$'}M/custom.pif.json ${'$'}M/custom.pif.prop ${'$'}M/pif.prop ${'$'}M/pif.json /data/adb/pif.json; do
  [ -f ${'$'}f ] && echo "@FP ${'$'}f|${'$'}(grep -m 1 -o 'FINGERPRINT[^,}]*' ${'$'}f)"
done
true
""".trimStart()
        val (rc, out) = su(script, null, 30)
        if (!out.lineSequence().any { it.trim() == "@ID 0" }) {
            val why = if (rc == -1) tr("brak polecenia su", "no su command", "нет команды su") else out.trim().take(200)
            return Status(false, tr("Brak roota ($why). W APatch / Magisk zezwol Franken Flasherowi na roota (Superuser).",
                "No root ($why). Allow Franken Flasher in APatch / Magisk (Superuser).", "Нет root ($why). Разрешите Franken Flasher в APatch / Magisk (Superuser)."),
                false, emptyList(), null, null, null, PifState(PifKind.NONE, "", "", "", false, emptySet(), emptyList()))
        }
        val lines = out.lines()
        fun one(tag: String) = lines.firstOrNull { it.startsWith("@$tag ") }?.substringAfter(' ')?.trim().orEmpty()
        val kbText = block(out, "KB")
        var kb: IntegrityFiles.KeyboxInfo? = null
        var kbErr: String? = null
        if (kbText != null) try { kb = IntegrityFiles.parseKeybox(kbText.toByteArray()) } catch (e: Exception) { kbErr = e.message }
        val files = lines.filter { it.startsWith("@PIFFILE ") }.map { it.substringAfter(' ').trim() }.toSet()
        val name = one("PIFNAME"); val author = one("PIFAUTHOR")
        val kind = when {
            one("PIF") != "1" -> PifKind.NONE
            files.any { it in setOf("killpi.sh", "migrate.sh", "autopif2.sh", "example.pif.json", "example.pif.prop") } ||
                author.contains("osm0sis", true) || name.contains("Fork", true) -> PifKind.FORK
            "pif.prop" in files && "pif.json" !in files -> PifKind.PROP
            else -> PifKind.LEGACY
        }
        val fps = lines.filter { it.startsWith("@FP ") }.mapNotNull { l ->
            val (f, raw) = l.substringAfter(' ').split('|', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            Regex("""FINGERPRINT"?\s*[:=]\s*"?([^"\s,]+)""").find(raw)?.groupValues?.get(1)?.let { f to it }
        }
        return Status(true, "", one("TS") == "1", lines.filter { it.startsWith("@TSMOD ") }.map { it.substringAfter(' ').trim() },
            kb, kbErr, block(out, "TG"), PifState(kind, name, one("PIFVER"), author, one("PIFOFF") == "1", files, fps))
    }

    private const val STAMP = "ts=\$(date +%Y%m%d-%H%M%S)"

    /** Zapis [n] bajtow ze stdin do pliku tymczasowego w [dir] i sprawdzenie dlugosci. */
    private fun recv(dir: String, n: Int) = """
cat > $dir/.franken.new || { echo "ERR zapis"; exit 1; }
[ "${'$'}(stat -c %s $dir/.franken.new)" = "$n" ] || { rm -f $dir/.franken.new; echo "ERR niepelny zapis"; exit 1; }
""".trimStart()

    // killall nazwy procesu zawodzi (toybox tnie comm do 15 znakow); am force-stop na pakiecie restartuje GMS (w tym proces
    // unstable/DroidGuard) i Sklep - przy nastepnym sprawdzeniu atestacja idzie od nowa.
    private const val KILL_PI = "am force-stop com.google.android.gms 2>/dev/null; am force-stop com.android.vending 2>/dev/null; true"

    fun keyboxPlan(bytes: ByteArray, st: Status): Plan {
        if (!st.root) throw IOException(st.rootMsg)
        if (!st.tsDir) throw IOException(tr("Brak $TS - zainstaluj TrickyStore albo TEESimulator w APatch i uruchom telefon ponownie",
            "No $TS - install TrickyStore or TEESimulator in APatch and reboot", "Нет $TS - установите TrickyStore или TEESimulator в APatch и перезагрузите"))
        val info = IntegrityFiles.parseKeybox(bytes)
        val add = IntegrityFiles.missingTargets(st.target)
        val steps = ArrayList<String>()
        steps += info.summary()
        info.keys.forEach { k -> steps += tr("  ${k.algorithm.uppercase()}: certyfikat ${k.leafSerial.take(16)}, wazny do ${k.leafNotAfter?.let { java.text.SimpleDateFormat("yyyy-MM-dd").format(it) } ?: "?"}",
            "  ${k.algorithm.uppercase()}: certificate ${k.leafSerial.take(16)}, valid until ${k.leafNotAfter?.let { java.text.SimpleDateFormat("yyyy-MM-dd").format(it) } ?: "?"}",
            "  ${k.algorithm.uppercase()}: сертификат ${k.leafSerial.take(16)}, действует до ${k.leafNotAfter?.let { java.text.SimpleDateFormat("yyyy-MM-dd").format(it) } ?: "?"}") }
        if (st.keybox != null || st.keyboxErr != null) steps += tr("obecny keybox -> kopia keybox.xml.bak-<data>", "current keybox -> backup keybox.xml.bak-<date>", "текущий keybox -> копия keybox.xml.bak-<дата>")
        steps += tr("nowy -> $TS/keybox.xml (TrickyStore wczytuje od razu)", "new -> $TS/keybox.xml (TrickyStore loads it immediately)", "новый -> $TS/keybox.xml (TrickyStore загружает сразу)")
        val addLines = add.map { IntegrityFiles.targetLine(it) }
        if (add.isNotEmpty()) steps += tr("target.txt: dopisze ${addLines.joinToString()} (bez nich keybox nie dziala dla Play Integrity)",
            "target.txt: will add ${addLines.joinToString()} (without them the keybox does not apply to Play Integrity)", "target.txt: добавлю ${addLines.joinToString()} (без них keybox не работает для Play Integrity)")
        if (st.tsModules.any { it.endsWith("(OFF)") }) steps += tr("UWAGA: modul TrickyStore jest wylaczony", "NOTE: the TrickyStore module is disabled", "ВНИМАНИЕ: модуль TrickyStore отключён")
        val script = StringBuilder("T=$TS\n$STAMP\n[ -d \$T ] || { echo \"ERR brak \$T\"; exit 1; }\n")
        script.append(recv("\$T", bytes.size))
        script.append("m=644\n")
        script.append("if [ -f \$T/keybox.xml ]; then m=\$(stat -c %a \$T/keybox.xml 2>/dev/null); [ -n \"\$m\" ] || m=644; cp -p \$T/keybox.xml \$T/keybox.xml.bak-\$ts || { rm -f \$T/.franken.new; echo \"ERR kopia\"; exit 1; }; echo \"BAK keybox.xml.bak-\$ts\"; fi\n")
        script.append("chmod \$m \$T/.franken.new; mv -f \$T/.franken.new \$T/keybox.xml || { echo \"ERR mv\"; exit 1; }\n")
        if (add.isNotEmpty()) {
            script.append("[ -f \$T/target.txt ] && cp -p \$T/target.txt \$T/target.txt.bak-\$ts\n")
            script.append("echo >> \$T/target.txt\n")
            addLines.forEach { script.append("echo $it >> \$T/target.txt\n") }
        }
        script.append("echo OK\n")
        return Plan(tr("Wgrac keybox.xml?", "Write keybox.xml?", "Записать keybox.xml?"), steps, script.toString(), bytes)
    }

    fun pifPlan(bytes: ByteArray, st: Status): Plan {
        if (!st.root) throw IOException(st.rootMsg)
        val info = IntegrityFiles.parsePif(bytes)
        val p = st.pif
        val steps = arrayListOf(tr("fingerprint: ${info.fingerprint}", "fingerprint: ${info.fingerprint}", "fingerprint: ${info.fingerprint}"))
        info.summary().takeIf { it.isNotBlank() }?.let { steps += it }
        steps += tr("modul: ${p.label}", "module: ${p.label}", "модуль: ${p.label}")
        if (p.disabled) steps += tr("UWAGA: modul PIF jest wylaczony w menedzerze roota", "NOTE: the PIF module is disabled in the root manager", "ВНИМАНИЕ: модуль PIF отключён в менеджере root")
        val script = StringBuilder("M=$PIFM\n$STAMP\n")
        val data: ByteArray
        when (p.kind) {
            PifKind.NONE -> throw IOException(tr("Brak modulu PIF ($PIFM) - zainstaluj Play Integrity Fork albo PIF Inject w APatch",
                "No PIF module ($PIFM) - install Play Integrity Fork or PIF Inject in APatch", "Нет модуля PIF ($PIFM) - установите Play Integrity Fork или PIF Inject в APatch"))
            PifKind.FORK -> {
                data = bytes
                steps += tr("-> $PIFM/custom.pif.json (obecny -> kopia .bak)", "-> $PIFM/custom.pif.json (current -> .bak copy)", "-> $PIFM/custom.pif.json (текущий -> копия .bak)")
                if ("custom.pif.prop" in p.files) steps += tr("custom.pif.prop odlozony jako kopia - inaczej modul moglby uzyc jego zamiast Twojego JSON",
                    "custom.pif.prop moved to a backup - otherwise the module could use it instead of your JSON", "custom.pif.prop отложен в копию - иначе модуль мог бы использовать его вместо вашего JSON")
                script.append(recv("\$M", data.size))
                script.append("[ -f \$M/custom.pif.json ] && { cp -p \$M/custom.pif.json \$M/custom.pif.json.bak-\$ts; echo \"BAK custom.pif.json.bak-\$ts\"; }\n")
                script.append("[ -f \$M/custom.pif.prop ] && { mv -f \$M/custom.pif.prop \$M/custom.pif.prop.bak-\$ts; echo \"BAK custom.pif.prop.bak-\$ts\"; }\n")
                script.append("chmod 644 \$M/.franken.new; mv -f \$M/.franken.new \$M/custom.pif.json || { echo \"ERR mv\"; exit 1; }\n")
                script.append("if [ -f \$M/killpi.sh ]; then sh \$M/killpi.sh >/dev/null 2>&1; else $KILL_PI; fi\n")
            }
            PifKind.PROP -> {
                val (rc, old) = su("cat $PIFM/pif.prop", null, 20)
                if (rc != 0) throw IOException(tr("Nie mozna odczytac $PIFM/pif.prop", "Cannot read $PIFM/pif.prop", "Не удаётся прочитать $PIFM/pif.prop"))
                val vals = IntegrityFiles.propValues(info)
                data = IntegrityFiles.mergeProp(old, vals).toByteArray()
                steps += tr("modul czyta tylko pif.prop: ${vals.size} wartosci z pif.json -> $PIFM/pif.prop, opcje modulu zostaja (obecny -> kopia .bak)",
                    "the module reads only pif.prop: ${vals.size} values from pif.json -> $PIFM/pif.prop, module options stay (current -> .bak copy)",
                    "модуль читает только pif.prop: ${vals.size} значений из pif.json -> $PIFM/pif.prop, опции модуля остаются (текущий -> копия .bak)")
                script.append(recv("\$M", data.size))
                script.append("[ -f \$M/pif.prop ] && { cp -p \$M/pif.prop \$M/pif.prop.bak-\$ts; echo \"BAK pif.prop.bak-\$ts\"; }\n")
                script.append("chmod 644 \$M/.franken.new; mv -f \$M/.franken.new \$M/pif.prop || { echo \"ERR mv\"; exit 1; }\n")
                script.append("$KILL_PI\n")
            }
            PifKind.LEGACY -> {
                data = bytes
                steps += tr("-> /data/adb/pif.json" + (if ("pif.json" in p.files) " i $PIFM/pif.json" else "") + " (obecne -> kopie .bak)",
                    "-> /data/adb/pif.json" + (if ("pif.json" in p.files) " and $PIFM/pif.json" else "") + " (current -> .bak copies)",
                    "-> /data/adb/pif.json" + (if ("pif.json" in p.files) " и $PIFM/pif.json" else "") + " (текущие -> копии .bak)")
                script.append(recv("/data/adb", data.size))
                script.append("[ -f /data/adb/pif.json ] && { cp -p /data/adb/pif.json /data/adb/pif.json.bak-\$ts; echo \"BAK /data/adb/pif.json.bak-\$ts\"; }\n")
                script.append("cp /data/adb/.franken.new /data/adb/pif.json && chmod 644 /data/adb/pif.json || { rm -f /data/adb/.franken.new; echo \"ERR zapis pif.json\"; exit 1; }\n")
                script.append("if [ -f \$M/pif.json ]; then cp -p \$M/pif.json \$M/pif.json.bak-\$ts; cp /data/adb/.franken.new \$M/pif.json && chmod 644 \$M/pif.json; fi\n")
                script.append("rm -f /data/adb/.franken.new\n")
                script.append("$KILL_PI\n")
            }
        }
        steps += tr("Uslugi Play (DroidGuard) i Sklep Play zostana zrestartowane", "Play services (DroidGuard) and Play Store will be restarted", "Сервисы Play (DroidGuard) и Play Маркет будут перезапущены")
        script.append("echo OK\n")
        return Plan(tr("Wgrac pif.json?", "Write pif.json?", "Записать pif.json?"), steps, script.toString(), data)
    }

    /** Wykonanie planu; wynik: sukces i komunikat (z nazwami kopii). */
    fun run(plan: Plan): Pair<Boolean, String> {
        val (rc, out) = su(plan.script, plan.data, 60)
        val lines = out.lines().map { it.trim() }
        val baks = lines.filter { it.startsWith("BAK ") }.map { it.removePrefix("BAK ") }
        val ok = rc == 0 && lines.any { it == "OK" }
        if (!ok) return false to tr("Nie wgrano: ${lines.lastOrNull { it.startsWith("ERR ") }?.removePrefix("ERR ") ?: "su $rc ${out.trim().take(200)}"}",
            "Not written: ${lines.lastOrNull { it.startsWith("ERR ") }?.removePrefix("ERR ") ?: "su $rc ${out.trim().take(200)}"}",
            "Не записано: ${lines.lastOrNull { it.startsWith("ERR ") }?.removePrefix("ERR ") ?: "su $rc ${out.trim().take(200)}"}")
        return true to tr("Wgrano." + (if (baks.isNotEmpty()) " Kopie: ${baks.joinToString()}" else "") + " Sprawdz w aplikacji do testu Play Integrity.",
            "Written." + (if (baks.isNotEmpty()) " Backups: ${baks.joinToString()}" else "") + " Check with a Play Integrity test app.",
            "Записано." + (if (baks.isNotEmpty()) " Копии: ${baks.joinToString()}" else "") + " Проверьте в приложении для теста Play Integrity.")
    }
}
