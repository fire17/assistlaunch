package com.fire17.assistlaunch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogTest {
    @Test fun catalogHasUniqueNamesAndValidComponents() {
        val names = Catalog.entries.map { it.name }
        assertEquals(names.size, names.toSet().size)
        Catalog.entries.forEach { e ->
            assertTrue(e.pkg, e.pkg.contains('.'))
            assertTrue(e.name, (e.shizukuPkg == null) == (e.shizukuActivity == null))
        }
    }

    @Test fun shellReplyParsing() {
        assertEquals(ShellResult(0, "com.google.x/.Y"), Shell.parse("0\ncom.google.x/.Y\n"))
        assertEquals(-2, Shell.parse("-2\ntimeout").code)
        assertEquals(-14, Shell.parse("garbage").code)
    }
}
