#include "adpcm.h"

static const int8_t INDEX_CHANGE[8] = {-1, -1, -1, -1, 2, 4, 6, 8};

static const int16_t STEPS[89] = {
    7,     8,     9,     10,    11,    12,    13,    14,    16,    17,    19,    21,    23,
    25,    28,    31,    34,    37,    41,    45,    50,    55,    60,    66,    73,    80,
    88,    97,    107,   118,   130,   143,   157,   173,   190,   209,   230,   253,   279,
    307,   337,   371,   408,   449,   494,   544,   598,   658,   724,   796,   876,   963,
    1060,  1166,  1282,  1411,  1552,  1707,  1878,  2066,  2272,  2499,  2749,  3024,  3327,
    3660,  4026,  4428,  4871,  5358,  5894,  6484,  7132,  7845,  8630,  9493,  10442, 11487,
    12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767};

static int32_t prv_clamp(int32_t value, int32_t low, int32_t high) {
  return value < low ? low : value > high ? high : value;
}

uint8_t adpcm_encode(Adpcm *state, int16_t sample) {
  int32_t step = STEPS[state->index];
  int32_t difference = sample - state->predictor;
  uint8_t code = 0;
  if (difference < 0) {
    code = 8;
    difference = -difference;
  }
  // What the decoder will add, so that both stay in step
  int32_t change = step >> 3;
  for (uint8_t bit = 4; bit; bit >>= 1) {
    if (difference >= step) {
      code |= bit;
      difference -= step;
      change += step;
    }
    step >>= 1;
  }
  state->predictor = prv_clamp(state->predictor + (code & 8 ? -change : change), INT16_MIN, INT16_MAX);
  state->index = prv_clamp(state->index + INDEX_CHANGE[code & 7], 0, 88);
  return code;
}

int halve_rate(Halver *state, const int16_t *in, int count, int16_t *out) {
  int16_t *h = state->history;
  int written = 0;
  for (int i = 0; i + 1 < count; i += 2) {
    const int16_t a = in[i], b = in[i + 1];
    // Half-band low-pass filter: -1 0 9 16 9 0 -1
    const int32_t sum = -h[0] + 9 * h[2] + 16 * h[3] + 9 * h[4] - a;
    for (int j = 0; j < 4; j++) h[j] = h[j + 2];
    h[4] = a;
    h[5] = b;
    out[written++] = prv_clamp(sum / 32, INT16_MIN, INT16_MAX);
  }
  return written;
}
