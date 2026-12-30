package net.molamphy.tyler.classicassistant.pebble

/**
 * Decodes the audio sent by the watch app: chunks of IMA ADPCM, encoded by `adpcm.c` in `watchapp`. Each has a
 * header of four bytes (whether it has half the usual samples, then where the encoder was) so that it can be
 * decoded on its own.
 */
object WatchAudio {
    const val SAMPLE_RATE = 16_000
    private const val HEADER_SIZE = 4
    private const val FULL_RATE = 0
    private const val HALF_RATE = 1

    /** Whether [chunk] can be decoded. */
    fun isValid(chunk: ByteArray): Boolean =
        chunk.size > HEADER_SIZE && chunk[0].toInt() in FULL_RATE..HALF_RATE && chunk[1].toInt() in STEPS.indices

    /** Returns samples at [SAMPLE_RATE], whichever rate [chunk] has. */
    fun decode(chunk: ByteArray): ShortArray {
        require(isValid(chunk)) { "Not a chunk of audio" }
        var index = chunk[1].toInt()
        var predictor = (chunk[2].toInt() and 0xff) or (chunk[3].toInt() shl 8)
        val samples = ShortArray((chunk.size - HEADER_SIZE) * 2)
        for (i in samples.indices) {
            val byte = chunk[HEADER_SIZE + i / 2].toInt()
            val code = if (i % 2 == 0) byte and 0xf else byte shr 4 and 0xf
            val step = STEPS[index]
            var change = step shr 3
            if (code and 4 != 0) change += step
            if (code and 2 != 0) change += step shr 1
            if (code and 1 != 0) change += step shr 2
            predictor = (if (code and 8 != 0) predictor - change else predictor + change)
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            index = (index + INDEX_CHANGE[code and 7]).coerceIn(STEPS.indices)
            samples[i] = predictor.toShort()
        }
        return if (chunk[0].toInt() == HALF_RATE) doubleRate(samples) else samples
    }

    /** Puts a sample halfway between every two. */
    private fun doubleRate(samples: ShortArray) = ShortArray(samples.size * 2) { i ->
        val before = samples[i / 2]
        val after = samples.getOrElse(i / 2 + 1) { before }
        if (i % 2 == 0) before else ((before + after) / 2).toShort()
    }

    private val INDEX_CHANGE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
    private val STEPS = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97,
        107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428,
        4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350,
        22385, 24623, 27086, 29794, 32767
    )
}
