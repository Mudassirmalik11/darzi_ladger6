package com.example.core.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NameSearchMatcherTest {

  @Test
  fun `multi-word English name matches first word and non-adjacent first plus last words`() {
    val fullName = "Muhammad Malik Mudassir sandila"

    assertTrue(NameSearchMatcher.matchesName(fullName, "Muhammad"))
    assertTrue(NameSearchMatcher.matchesName(fullName, "muhammad"))
    assertTrue(NameSearchMatcher.matchesName(fullName, "Muh"))
    assertTrue(NameSearchMatcher.matchesName(fullName, "Muhammad sandila"))
    assertTrue(NameSearchMatcher.matchesName(fullName, "sandila Muhammad"))
    assertTrue(NameSearchMatcher.matchesName(fullName, "Muhammad Mudassir sandila"))
    assertTrue(NameSearchMatcher.matchesName(fullName, "Malik sandila"))

    assertFalse(NameSearchMatcher.matchesName(fullName, "Muhammad Tariq"))
    assertFalse(NameSearchMatcher.matchesName(fullName, "ali"))
    assertFalse(NameSearchMatcher.matchesName(fullName, "lik"))
    assertFalse(NameSearchMatcher.matchesName(fullName, "Muhammad Muhammad"))
  }

  @Test
  fun `Urdu multi-word name matches Waleed Baloch without requiring middle words`() {
    val target3038 = "ولید ولد مظہر بلوچ"
    val other1 = "ولید ولد قدیر لائل"
    val other2 = "نوید ولد ولیدجام"
    val other3 = "ولید ولد جاوید درکھان"

    assertTrue(NameSearchMatcher.matchesName(target3038, "ولید"))
    assertTrue(NameSearchMatcher.matchesName(target3038, "ولید بلوچ"))
    assertTrue(NameSearchMatcher.matchesName(target3038, "بلوچ ولید"))

    assertFalse(NameSearchMatcher.matchesName(other1, "ولید بلوچ"))
    assertFalse(NameSearchMatcher.matchesName(other2, "ولید بلوچ"))
    assertFalse(NameSearchMatcher.matchesName(other3, "ولید بلوچ"))
  }

  @Test
  fun `Arabic and Urdu character variants normalize consistently`() {
    // Arabic Yeh/Kaf/Heh vs Urdu Yeh/Keheh/Heh
    val urduName = "ولید ولد مظہر بلوچ"
    val arabicVariantQuery = "وليد بلوچ"
    assertTrue(NameSearchMatcher.matchesName(urduName, arabicVariantQuery))
    assertTrue(NameSearchMatcher.matchesName("ملک مدثر", "ملك"))
  }
}
