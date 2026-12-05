package pl.luki.frankenflasher.franken

/**
 * Reguly SELinux uslugi HAL przenoszonej z vendora dawcy AOSP do vendora bazy.
 *
 * Przyklad: Evolution X (OnePlus Ace 6T) ma Dolby z vendor/sony/dolby: aplikacja org.lunaris.dolby w system_ext, ale
 * usluga vendor.dolby.dms.service, efekt DAP (soundfx/libswdapaidl.so) i reguly (hal_aidl_dms_default,
 * hal_aidl_dms_service, vendor_dolby_file, atrybuty hal_aidl_dms_client/server) sa w VENDORZE dawcy. Pod vendorem
 * ColorOS bazy efektu nie ma ("EffectsFactoryHalAidl: UUID not found 9d4921da-...") i aplikacja pada w kolko.
 *
 * Wejscie: typy z kontekstow dawcy (plik wykonywalny, usluga, dane). Z nich: domena (typetransition procesu na
 * plik wykonywalny), potem atrybuty dawcy, ktorych baza nie zna, a ktore wystepuja w regulach z tymi typami.
 * Wynik: deklaracje brakujacych nazw + reguly dawcy z nimi (nazwy bez wersji dawcy, X_202604 -> X), tylko te,
 * ktorych wszystkie nazwy, klasy i uprawnienia istnieja w polaczonej polityce.
 */
internal object CilHal {

    class Result(
        val rules: List<String>,
        val own: Set<String>,          // przenoszone typy i atrybuty
        val domain: String,
        val declared: Int,             // nowe deklaracje
        val fromDonor: Int,
        val rejected: Int,
    )

    private val TYPE = Regex("""^\(type ([A-Za-z0-9_.]+)\)$""")
    private val ATTR = Regex("""^\(typeattribute ([A-Za-z0-9_.]+)\)$""")
    private val ROLETYPE = Regex("""^\(roletype object_r ([A-Za-z0-9_.]+)\)$""")

    /**
     * @param donorCil vendor_sepolicy.cil (+ odm_sepolicy.cil) dawcy
     * @param donorVer plat_sepolicy_vers.txt vendora dawcy (np. 202604) - jej przyrostek znika z nazw
     * @param seeds typy z kontekstow dawcy (plik wykonywalny uslugi, usluga, dane)
     * @param known nazwy zadeklarowane w polaczonej polityce bazy (+ puste atrybuty Frankena)
     * @param types typy (nie atrybuty) w polaczonej polityce bazy
     * @param classes klasa -> uprawnienia
     */
    fun build(donorCil: String, donorVer: String?, seeds: Set<String>, known: Set<String>, types: Set<String>,
              classes: Map<String, Set<String>>): Result? {
        val suffix = donorVer?.trim()?.takeIf { it.isNotEmpty() }?.let { "_" + it.replace('.', '_') }
        fun unver(a: String) = if (suffix != null && a.endsWith(suffix) && a.length > suffix.length) a.removeSuffix(suffix) else a
        val stmts = CilApps.statements(CilApps.stripComments(donorCil))
        val donorTypes = HashSet<String>()
        val donorAttrs = HashSet<String>()
        val roles = HashSet<String>()
        val rules = ArrayList<List<Any>>()
        for (s in stmts) {
            val t = TYPE.matchEntire(s)
            if (t != null) { donorTypes += t.groupValues[1]; continue }
            val a = ATTR.matchEntire(s)
            if (a != null) { donorAttrs += a.groupValues[1]; continue }
            val rt = ROLETYPE.matchEntire(s)
            if (rt != null) { roles += rt.groupValues[1]; continue }
            if (!s.startsWith("(")) continue
            val head = s.substring(1).substringBefore(' ')
            if (head !in CilApps.KINDS) continue
            @Suppress("UNCHECKED_CAST")
            val e = CilApps.parse(s)?.let { CilApps.mapAtoms(it) { a -> unver(a) } as List<Any> } ?: continue
            if (CilApps.atoms(e).any { it.startsWith("base_typeattr") }) continue
            rules += e
        }
        // typy uslugi: musza byc w dawcy (albo juz w bazie)
        val own = LinkedHashSet<String>()
        seeds.filterTo(own) { it in donorTypes || it in known }
        if (own.isEmpty()) return null
        // domena: typetransition <kto> <plik wykonywalny> process <domena>
        val domain = rules.firstNotNullOfOrNull { e ->
            if (e[0] == "typetransition" && e.size == 5 && e[3] == "process" && e[2] in own) e[4] as? String else null
        }?.takeIf { it in donorTypes || it in known } ?: return null
        own += domain
        // atrybuty dawcy (nieznane bazie) uzyte razem z tymi typami - do skutku
        while (true) {
            var grew = false
            for (e in rules) {
                val at = CilApps.atoms(e)
                if (at.none { it in own }) continue
                for (a in at) if (a in donorAttrs && a !in known && own.add(a)) grew = true
            }
            if (!grew) break
        }

        val allKnown = known + own
        val allTypes = types + own.filter { it in donorTypes }
        val chk = CilApps.Checker(allKnown, allTypes, classes)
        val out = LinkedHashSet<String>()
        var declared = 0
        for (n in own) {
            if (n in known) continue
            if (n in donorTypes) {
                out += "(type $n)"; declared++
                if (n in roles || "object_r" in known) out += "(roletype object_r $n)"
            } else if (n in donorAttrs) {
                out += "(typeattribute $n)"; declared++
            }
        }
        var fromDonor = 0
        var rejected = 0
        for (e in rules) {
            val at = CilApps.atoms(e)
            if (at.none { it in own }) continue
            val r: List<Any> = if (e[0] == "typeattributeset") {
                val attr = e.getOrNull(1) as? String ?: continue
                val members = (e.getOrNull(2) as? List<*>)?.takeIf { l -> l.all { it is String } }?.map { it as String } ?: continue
                val keep = if (attr in own) members.filter { it in allKnown } else members.filter { it in own }
                if (keep.isEmpty()) continue
                listOf("typeattributeset", attr, keep)
            } else e
            if (!chk.valid(r)) { rejected++; continue }
            if (out.add(CilApps.write(r))) fromDonor++
        }
        return Result(out.toList(), own, domain, declared, fromDonor, rejected)
    }
}
