#pragma once

#include <stdbool.h>
#include <stdint.h>

// IMA ADPCM: 16-bit samples as 4 bits each. PebbleAudio.kt on the phone decodes it.

typedef struct {
  int16_t predictor;
  uint8_t index;
} Adpcm;

//! Returns the 4 bits for a sample.
uint8_t adpcm_encode(Adpcm *state, int16_t sample);

//! The last samples before the ones being halved.
typedef struct {
  int16_t history[6];
} Halver;

//! Turns 16 kHz into 8 kHz, without what 8 kHz can't hold. count must be even. Returns how many were written to out,
//! which may be the same as in.
int halve_rate(Halver *state, const int16_t *in, int count, int16_t *out);
