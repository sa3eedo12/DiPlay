package com.shilapi.xcertplay.hud

/** The navigation app named in RouteGuidanceUpdate (0x5201), which the maneuver decoder does not read. */
internal class RouteGuidanceSource {
    /** The app the iPhone last named; "" once it reported that navigation ended. An update may omit it. */
    var name: String? = null
        private set

    fun accept(payload: ByteArray) {
        if (!validTlvs(payload)) return
        var offset = 0
        while (offset < payload.size) {
            val length = u16(payload, offset)
            if (u16(payload, offset + 2) == SOURCE_NAME) name = utf8(payload, offset + 4, length - 4)
            offset += length
        }
    }

    fun clear() {
        name = null
    }

    private fun validTlvs(data: ByteArray): Boolean {
        var offset = 0
        while (offset < data.size) {
            if (offset + 4 > data.size) return false
            val length = u16(data, offset)
            if (length < 4 || length > data.size - offset) return false
            offset += length
        }
        return true
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)

    private fun utf8(data: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && data[end] != 0.toByte()) end++
        return String(data, offset, end - offset, Charsets.UTF_8).trim()
    }

    private companion object {
        const val SOURCE_NAME = 0x13
    }
}
