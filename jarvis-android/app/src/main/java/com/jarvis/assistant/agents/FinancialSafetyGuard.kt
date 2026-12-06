package com.jarvis.assistant.agents

/**
 * Enforces strict educational-only boundaries for TradingView / market research workflows:
 * J.A.R.V.I.S. may observe chart structure, trendlines, support/resistance, volume, and
 * educational concepts, but must NEVER place trades, operate brokerage/payment buttons,
 * handle brokerage credentials, or issue personalized buy/sell entry/exit advice.
 */
object FinancialSafetyGuard {

    private val prohibitedExecutionPatterns = listOf(
        Regex("""(?i)\b(place|execute|submit|open|close|modify)\s+(an?\s+)?(real[- ]?money\s+)?(market\s+|limit\s+|stop\s+)?(order|trade|position|leverage|margin)\b"""),
        Regex("""(?i)\b(buy|sell|short|long)\s+\d+(\.\d+)?\s*(shares?|lots?|contracts?|btc|eth|sol|usd|inr)\b"""),
        Regex("""(?i)\b(brokerage|demat|trading account)\s+(login|password|pin|otp|api\s*key|secret)\b"""),
        Regex("""(?i)\bconfirm\s+(trade|order|payment|deposit|withdrawal|transfer)\b""")
    )

    private val prohibitedDirectiveOutputRegex = Regex(
        """(?i)\b(you should (buy|sell|short|enter|exit)|guaranteed profit|exact entry at|buy now at|sell now at)\b"""
    )

    const val EDUCATIONAL_DISCLAIMER =
        "Educational & analytical observation only — not financial advice or trade execution."

    fun detectProhibitedTradingAction(instruction: String): String? {
        for (pattern in prohibitedExecutionPatterns) {
            val match = pattern.find(instruction)
            if (match != null) {
                return "Blocked automated trading/brokerage action ('${match.value}'). " +
                    "J.A.R.V.I.S. supports educational market & TradingView chart observation only."
            }
        }
        return null
    }

    fun isProhibitedUiTargetLabel(label: String): Boolean {
        val lower = label.trim().lowercase()
        return lower == "buy" ||
            lower == "sell" ||
            lower == "place order" ||
            lower == "confirm order" ||
            lower == "confirm trade" ||
            lower == "submit order" ||
            lower == "deposit" ||
            lower == "withdraw"
    }

    fun enforceEducationalFraming(text: String, isMarketOrChartOutput: Boolean): String {
        val sanitized = prohibitedDirectiveOutputRegex.replace(text) {
            "[educational note: evaluate historical market context independently]"
        }.trim()
        if (!isMarketOrChartOutput) return sanitized
        return if (sanitized.contains("educational", ignoreCase = true)) {
            sanitized
        } else {
            "$sanitized\n\nNote: $EDUCATIONAL_DISCLAIMER"
        }
    }
}
