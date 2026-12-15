package com.mimamoruca.cardscan.core

object LuhnValidator {
    fun isValid(digits: String): Boolean {
        if (digits.isEmpty()) return false
        var sum = 0
        var shouldDouble = false
        for (i in digits.length - 1 downTo 0) {
            val c = digits[i]
            if (c !in '0'..'9') return false
            var d = c - '0'
            if (shouldDouble) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            shouldDouble = !shouldDouble
        }
        return sum % 10 == 0
    }
}
