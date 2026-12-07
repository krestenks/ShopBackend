package telephony

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LooksDanishTest {

    @Test
    fun `Danish messages are Danish`() {
        listOf(
            "Har du tid",
            "Hej hvad koster en halv time med dig",
            "Det er for sent, desværre",
            "Hvad er din pris",
        ).forEach { assertTrue(looksDanish(it), it) }
    }

    @Test
    fun `English, Thai and single word messages are not Danish`() {
        listOf(
            "Do you have time now?",
            "Hi babe",
            "How much for 30 min",
            "สวัสดีค่ะ",
            "Hej",
            "600 kr",
        ).forEach { assertFalse(looksDanish(it), it) }
    }
}
