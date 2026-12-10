package com.agentshell.feature.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalKeyModifiersTest {
    private val esc = "\u001b"

    @Test fun shiftArrowsInBothCursorModes() {
        for (key in "ABCD") {
            for (prefix in listOf("$esc[", "${esc}O")) {
                assertEquals("$esc[1;2$key", applyTerminalModifiers("$prefix$key", shift = true))
                assertEquals("$prefix$key", applyTerminalModifiers("$prefix$key"))
            }
        }
    }

    @Test fun hardwareAndOnScreenModifiersCombineOnce() {
        assertEquals("$esc[1;6D", applyTerminalModifiers("$esc[1;5D", shift = true))
        assertEquals("$esc[1;2C", applyTerminalModifiers("$esc[1;2C", shift = true))
        assertEquals("$esc[1;8C", applyTerminalModifiers("$esc[C", shift = true, ctrl = true, alt = true))
    }

    @Test fun navigationAndFunctionKeysUseTheirXtermSequence() {
        assertEquals("$esc[1;2F", applyTerminalModifiers("$esc[F", shift = true))
        assertEquals("$esc[1;5H", applyTerminalModifiers("${esc}OH", ctrl = true))
        assertEquals("$esc[1;3P", applyTerminalModifiers("${esc}OP", alt = true))
        assertEquals("$esc[5;2~", applyTerminalModifiers("$esc[5~", shift = true))
        assertEquals("$esc[24;7~", applyTerminalModifiers("$esc[24;3~", ctrl = true))
    }

    @Test fun tabAndPrintableShortcuts() {
        assertEquals("$esc[Z", applyTerminalModifiers("\t", shift = true))
        assertEquals("A", applyTerminalModifiers("a", shift = true))
        assertEquals("${esc}A", applyTerminalModifiers("a", shift = true, alt = true))
        assertEquals("\u0003", applyTerminalModifiers("c", ctrl = true))
        assertEquals("\u0000", applyTerminalModifiers(" ", ctrl = true))
        assertEquals("\u001f", applyTerminalModifiers("_", ctrl = true))
        assertEquals(esc, applyTerminalModifiers("[", ctrl = true))
    }

    @Test fun otherTerminalDataPassesThrough() {
        for (data in listOf("$esc[200~pasted text$esc[201~", "$esc[<0;3;1M", "$esc[A$esc[B", "two words")) {
            assertEquals(data, applyTerminalModifiers(data, shift = true))
        }
    }
}
