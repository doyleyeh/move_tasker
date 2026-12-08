package com.example.movetasker.storage

import java.io.IOException

object ConflictNameGenerator {

    fun nextAvailableName(
        desiredName: String,
        exists: (String) -> Boolean,
        maxAttempts: Int = 9999
    ): String {
        require(desiredName.isNotBlank()) { "desiredName must not be blank" }
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }

        if (!exists(desiredName)) {
            return desiredName
        }

        val dotIndex = desiredName.lastIndexOf('.')
        val baseName: String
        val extension: String
        if (dotIndex > 0) {
            baseName = desiredName.substring(0, dotIndex)
            extension = desiredName.substring(dotIndex)
        } else {
            baseName = desiredName
            extension = ""
        }

        for (attempt in 1..maxAttempts) {
            val candidate = "$baseName ($attempt)$extension"
            if (!exists(candidate)) {
                return candidate
            }
        }

        throw IOException("Unable to find available filename for '$desiredName' after $maxAttempts attempts")
    }
}
