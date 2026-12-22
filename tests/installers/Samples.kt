import pl.luki.frankenflasher.I18n
import pl.luki.frankenflasher.franken.HybridZip
import pl.luki.frankenflasher.franken.PhoneId
import pl.luki.frankenflasher.franken.SuperFlasher
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/**
 * Atrapa podpisanego obrazu Qualcomma: naglowek ELF 32/64, segment naglowkow (PT_NULL, typ 7), kod (PT_LOAD) i segment
 * HASH (PT_NULL, typ 2) z metadanymi OEM: major, minor, anti_rollback. [typed] = false: bez typu w p_flags.
 */
fun signedImage(bits: Int, arb: Int, seed: Int, size: Int = 20000, typed: Boolean = true): ByteArray {
    val data = Random(seed).nextBytes(size)
    val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val eh = if (bits == 64) 64 else 52
    val ph = if (bits == 64) 56 else 32
    for (i in 0 until eh + 3 * ph) b.put(i, 0)
    byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), if (bits == 64) 2 else 1, 1).forEachIndexed { i, x -> b.put(i, x) }
    if (bits == 64) { b.putLong(0x20, eh.toLong()); b.putShort(0x36, ph.toShort()); b.putShort(0x38, 3) }
    else { b.putInt(0x1C, eh); b.putShort(0x2A, ph.toShort()); b.putShort(0x2C, 3) }
    fun segment(i: Int, type: Int, flags: Int, off: Int, len: Int) {
        val p = eh + i * ph
        b.putInt(p, type)
        if (bits == 64) { b.putInt(p + 4, flags); b.putLong(p + 8, off.toLong()); b.putLong(p + 32, len.toLong()) }
        else { b.putInt(p + 4, off); b.putInt(p + 16, len); b.putInt(p + 24, flags) }
    }
    val hash = 4096
    segment(0, 0, if (typed) 0x07000000 else 0, 0, eh + 3 * ph)
    segment(1, 0, if (typed) 0x02200000 else 0, hash, 36 + 24 + 48 + 96)
    segment(2, 1, 5, 8192, 4096)
    intArrayOf(7, 24, 0, 48, 96, 0, 0, 0, 0).forEachIndexed { i, v -> b.putInt(hash + 4 * i, v) }
    val oem = hash + 36 + 24
    b.putInt(oem, 3); b.putInt(oem + 4, 0); b.putInt(oem + 8, arb)
    return data
}

/** Paczki do testow instalatorow, zbudowane prawdziwym kodem aplikacji. */
fun main(a: Array<String>) {
    I18n.lang = "pl"
    val out = File(a[0])
    fun base(name: String): File {
        val dir = File(out, name)
        fun img(g: String, n: String, d: ByteArray) = File(dir, "$g/$n.img").apply { parentFile.mkdirs() }.writeBytes(d)
        for ((i, n) in listOf("xbl", "xbl_config", "tz", "hyp").withIndex()) img("CRITICAL", n, signedImage(64, 1, 100 + i))
        for ((i, n) in listOf("abl", "aop", "devcfg").withIndex()) img("CRITICAL", n, signedImage(32, 1, 200 + i))
        img("CRITICAL", "qupfw", signedImage(32, 1, 210, typed = false))
        img("CRITICAL", "dsp", Random(1).nextBytes(4097))
        img("CRITICAL", "vm-bootsys", Random(8).nextBytes(12345))
        img("EXTRA", "multiimgqti", Random(9).nextBytes(5000))
        img("EXTRA", "driver", Random(10).nextBytes(4096))
        img("MODEM", "modem", Random(2).nextBytes((1 shl 20) + 4097))
        img("BOOTLOADER", "boot", Random(3).nextBytes(8192))
        img("BOOTLOADER", "recovery", Random(6).nextBytes(8192))
        img("BOOTLOADER", "vbmeta", Random(4).nextBytes(8192).also { "AVB0".toByteArray().copyInto(it); for (k in 120..123) it[k] = 0 })
        img("SYSTEM", "system", Random(5).nextBytes(4097))
        img("SYSTEM", "vendor", Random(7).nextBytes((2 shl 20) + 5000))
        return dir
    }
    val size = 64L shl 20
    val phone = PhoneId("RE6402L1", "canoe", "RMX8899")
    val dir = base("base")
    fun zip(name: String, chain: Boolean, id: PhoneId? = phone) =
        HybridZip({ println("  $it") }).build(dir, size, true, File(out, name), true, "test", chain, id)
    println("hybrid.zip"); zip("hybrid.zip", false)
    println("chain.zip"); zip("chain.zip", true)
    println("nameless.zip"); zip("nameless.zip", false, null)
    println("other.zip"); zip("other.zip", false, PhoneId("OP611FL1", "canoe", "CPH2767"))
    for ((n, chain) in listOf("super" to false, "superchain" to true)) {
        println(n)
        SuperFlasher({ println("  $it") }).build(base(n), size, null, true, true, "test", chain, phone)
    }
}
