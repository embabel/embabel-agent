package org.example.codemode.integer

/**
 * In-process, closed arithmetic language. Evaluation has no hooks, loops in the guest
 * language, dynamic dispatch on guest objects, or calls into a general-purpose engine.
 */
object IntegerExpressions {
    const val LANGUAGE_ID = "integer-postfix/1"
    const val MAX_SOURCE_BYTES = 512
    const val MAX_TOKENS = 63
    const val MAX_STACK = 16

    /** Throws IllegalArgumentException for invalid formulas and ArithmeticException on overflow. */
    @JvmStatic
    fun evaluate(source: String, input: Long): Long {
        require(validFrame(source))
        val tokens = source.split(' ', limit = MAX_TOKENS + 1)
        require(tokens.size <= MAX_TOKENS)
        val stack = LongArray(MAX_STACK)
        var size = 0
        for (token in tokens) {
            val operand = if (token == "input") input else integer(token)
            if (operand != null) {
                require(size < MAX_STACK)
                stack[size++] = operand
                continue
            }
            require(size >= 2)
            val right = stack[--size]
            val left = stack[size - 1]
            stack[size - 1] = when (token) {
                "+" -> Math.addExact(left, right)
                "-" -> Math.subtractExact(left, right)
                "*" -> Math.multiplyExact(left, right)
                "min" -> minOf(left, right)
                "max" -> maxOf(left, right)
                else -> throw IllegalArgumentException("Unknown operator")
            }
        }
        require(size == 1)
        return stack[0]
    }

    // Check character count before scanning. Each accepted character occupies one UTF-8 byte.
    internal fun validFrame(source: String) =
        source.length in 1..MAX_SOURCE_BYTES && source.all { it in ' '..'~' }

    internal fun integer(text: String): Long? =
        if (text.length in 1..20) text.toLongOrNull()?.takeIf { it.toString() == text } else null
}
