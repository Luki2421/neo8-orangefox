package pl.luki.frankenflasher.usb

// Test double only. No USB, filesystem, network or subprocess calls.
class UsbFastbootTransport(
    val vars: MutableMap<String, String>,
    val respond: (String) -> String? = { null }
) {
    val commands = mutableListOf<String>()
    val transfers = mutableListOf<ByteArray>()
    private val rx = ArrayDeque<String>()
    private var remaining = 0
    private val bytes = java.io.ByteArrayOutputStream()
    fun write(data: ByteArray, off: Int, len: Int, timeoutMs: Int) {
        if (remaining > 0) {
            require(len <= remaining)
            bytes.write(data, off, len)
            remaining -= len
            if (remaining == 0) {
                transfers.add(bytes.toByteArray())
                bytes.reset()
                rx.add("OKAY")
            }
            return
        }
        val cmd = String(data, off, len, Charsets.US_ASCII)
        commands.add(cmd)
        respond(cmd)?.let { rx.add(it); return }
        when {
            cmd == "getvar:all" -> {
                vars.forEach { (k, v) -> rx.add("INFO$k: $v") }
                rx.add("OKAY")
            }
            cmd.startsWith("getvar:") -> rx.add(vars[cmd.substringAfter(":")]?.let { "OKAY$it" } ?: "FAILunknown variable")
            cmd.startsWith("download:") -> {
                remaining = cmd.substringAfter(":").toInt(16)
                require(remaining in 1..16_777_216)
                rx.add("DATA" + cmd.substringAfter(":"))
            }
            else -> rx.add("OKAY")
        }
    }
    fun read(buf: ByteArray, timeoutMs: Int): Int {
        val bytes = rx.removeFirst().toByteArray(Charsets.US_ASCII)
        bytes.copyInto(buf)
        return bytes.size
    }
}
