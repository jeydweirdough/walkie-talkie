package app.walkie.identity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NicknameTest {
    @Test fun trimsAndCollapsesWhitespace() = assertEquals("Ana Stage", Nickname.normalize("  Ana   Stage "))
    @Test fun rejectsBlank() = assertNull(Nickname.normalize("   "))
    @Test fun rejectsTooLong() = assertNull(Nickname.normalize("x".repeat(Nickname.MAX_LENGTH + 1)))
    @Test fun acceptsMaxLength() = assertEquals(24, Nickname.normalize("x".repeat(24))!!.length)
    @Test fun rejectsControlCharsAndSeparator() {
        assertNull(Nickname.normalize("a\u0000b"))
        assertNull(Nickname.normalize("a|b"))
    }
    @Test fun allowsUnicode() = assertEquals("Zoë 🎤", Nickname.normalize("Zoë 🎤"))
}
