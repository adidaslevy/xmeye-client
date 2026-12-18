package com.xmeye.client.domain.model

/**
 * Per-minute recording classification encoded in the device's day bitmap.
 *
 * The nibble values are the device's wire encoding; [OTHER] is declared with
 * nibble 5 but any nibble greater than [MANUAL] decodes to [OTHER].
 */
enum class RecordType(val nibble: Int) {
    NONE(0), ALARM(1), MOTION(2), CONTINUOUS(3), MANUAL(4), OTHER(5)
}
