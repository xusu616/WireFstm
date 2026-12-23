package com.rD227.bToothFstm.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test
import com.rD227.bToothFstm.data.ConnectionType
import com.rD227.bToothFstm.data.LogDirection
import com.rD227.bToothFstm.data.LogEntry
import java.io.StringWriter

class LogTextFormatterTest {
    @Test
    fun exportUsesSelectedRepresentationAndLabelsLocalDiagnostics() {
        val reply = LogEntry(1, 0, LogDirection.RECEIVED, "好\r\n", ConnectionType.CLASSIC,
            "00:26:09:01:03:C7", hex = "E5 A5 BD 0D 0A")
        val event = reply.copy(direction = LogDirection.EVENT, text = "WRITE_BEGIN", hex = null)
        for (hexMode in listOf(false, true)) {
            val output = StringWriter()
            writeLogText(output, listOf(reply, event), LogCRLFDisplay.CLEAN, hexMode)
            val lines = output.toString().lines()
            assertEquals("[来自设备] SPP ${reply.address}", lines[0].substringAfter("] "))
            assertEquals(if (hexMode) reply.hex else "好", lines[1])
            assertEquals("[本地诊断] SPP ${reply.address}", lines[2].substringAfter("] "))
            assertEquals("WRITE_BEGIN", lines[3])
        }
    }

    @Test
    fun cleanMode_removesOnlyTrailingLineTerminators() {
        assertEquals("PING", formatLogText("PING\r\n\n\r", LogCRLFDisplay.CLEAN))
        assertEquals("PING \t", formatLogText("PING \t", LogCRLFDisplay.CLEAN))
        assertEquals("A\r\nB", formatLogText("A\r\nB\r\n", LogCRLFDisplay.CLEAN))
    }

    @Test
    fun escapedMode_makesControlCharactersAndBackslashesVisible() {
        assertEquals(
            "PING\\r\\n\\t\\u0000",
            formatLogText("PING\r\n\t\u0000", LogCRLFDisplay.ESCAPED)
        )
        assertEquals(
            "literal \\\\r\\\\n",
            formatLogText("literal \\r\\n", LogCRLFDisplay.ESCAPED)
        )
    }

    @Test
    fun escapedMode_usesUnicodeEscapeForOtherControls() {
        assertEquals("A\\u001BB\\u007F", formatLogText("A\u001BB\u007F", LogCRLFDisplay.ESCAPED))
    }

    @Test
    fun formatter_preservesPlainUnicodeAndEmptyText() {
        assertEquals("温度=36.5℃", formatLogText("温度=36.5℃", LogCRLFDisplay.CLEAN))
        assertEquals("", formatLogText("", LogCRLFDisplay.CLEAN))
        assertEquals("", formatLogText("", LogCRLFDisplay.ESCAPED))
    }
}
