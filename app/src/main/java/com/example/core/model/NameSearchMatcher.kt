package com.example.core.model

import java.util.Locale

object NameSearchMatcher {
  fun normalize(text: String): String {
    if (text.isEmpty()) return ""
    val sb = StringBuilder(text.length)
    for (ch in text) {
      val type = Character.getType(ch)
      if (type == Character.NON_SPACING_MARK.toInt() || ch == '\u0640' || ch == '\u200D') {
        continue
      }
      val mapped = when (ch) {
        '\u064A', '\u0649', '\u06D0', '\u0626' -> '\u06CC'
        '\u0643' -> '\u06A9'
        '\u0647', '\u06D5', '\u06C3' -> '\u06C1'
        '\u0622', '\u0623', '\u0625', '\u0671' -> '\u0627'
        '\u0624' -> '\u0648'
        '\u200C' -> ' '
        else -> ch
      }
      sb.append(mapped)
    }
    return sb.toString().lowercase(Locale.ROOT)
  }

  fun tokenize(text: String): List<String> {
    val normalized = normalize(text)
    if (normalized.isEmpty()) return emptyList()
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    for (ch in normalized) {
      if (ch.isLetterOrDigit()) {
        current.append(ch)
      } else if (current.isNotEmpty()) {
        tokens.add(current.toString())
        current.clear()
      }
    }
    if (current.isNotEmpty()) {
      tokens.add(current.toString())
    }
    return tokens
  }

  fun matchesName(candidateName: String, query: String): Boolean =
    matchesTokens(candidateName, query)

  fun matchesTokens(candidateText: String, query: String): Boolean {
    val queryTokens = tokenize(query)
    if (queryTokens.isEmpty()) return true
    val candidateTokens = tokenize(candidateText)
    if (candidateTokens.isEmpty()) return false
    if (queryTokens.size > candidateTokens.size) return false
    if (queryTokens.size == 1) {
      val q = queryTokens[0]
      return candidateTokens.any { it.startsWith(q) }
    }
    if (candidateTokens.size <= 24) {
      val used = BooleanArray(candidateTokens.size)
      fun backtrack(qIndex: Int): Boolean {
        if (qIndex == queryTokens.size) return true
        val q = queryTokens[qIndex]
        for (cIndex in candidateTokens.indices) {
          if (!used[cIndex] && candidateTokens[cIndex].startsWith(q)) {
            used[cIndex] = true
            if (backtrack(qIndex + 1)) return true
            used[cIndex] = false
          }
        }
        return false
      }
      return backtrack(0)
    }
    return queryTokens.all { q -> candidateTokens.any { it.startsWith(q) } }
  }
}
