// Records speech as soon as it's opened and sends it to ClassicAssistant on the phone, which does the rest.
//
// Audio goes in numbered chunks while recording, each confirmed by the phone once it is stored. Then the number of
// chunks is sent. The phone confirms that once it has the whole recording, and only then is there a check mark.

#include <pebble.h>

#include "adpcm.h"

#define MAX_SECONDS (5 * 60)
#define CHUNK_HEADER 4
#define CHUNK_AUDIO 4000 // Half a second at 16 kHz, a whole one at 8 kHz
#define CHUNK_SIZE (CHUNK_HEADER + CHUNK_AUDIO)
#define MAX_CHUNKS 24
// Left free for the system's use of our heap, such as fonts and the microphone's buffers
#define SPARE_HEAP (10 * 1024)

#define RETRY_MS 500
// It has failed once both of these are reached. A message can take 10 seconds to time out.
#define GIVE_UP_MS 10000
#define GIVE_UP_TRIES 3
#define MIC_TRIES 10

#define FINISH_HEARD 1
#define FINISH_SILENCE 2

typedef enum {
  StateListening,
  StateSending,
  StateDone,
  StateNothingHeard,
  StateFailed,
  StateCancelling,
} State;

typedef struct {
  uint16_t size;
  uint8_t data[CHUNK_SIZE];
} Chunk;

static Window *s_window;
static Layer *s_layer;
static State s_state;
static const char *s_problem;

// A ring: those ready to be sent, starting with s_first, then the one being filled
static Chunk *s_chunks[MAX_CHUNKS];
static int s_chunk_count, s_first, s_ready;
static uint32_t s_session;
static uint32_t s_sent;
static Adpcm s_adpcm;
static Halver s_halver;
static bool s_half_rate, s_high_nibble;

static uint32_t s_samples;
static int s_level;
static bool s_ended_early;
static int s_mic_tries;

static bool s_outbox_busy;
static int s_failures;
static uint64_t s_failing_since;
static AppTimer *s_retry_timer, *s_draw_timer, *s_close_timer, *s_mic_timer;

static void prv_pump(void);
static void prv_listen(void);

static uint64_t prv_now_ms(void) {
  time_t seconds;
  uint16_t ms;
  time_ms(&seconds, &ms);
  return (uint64_t)seconds * 1000 + ms;
}

static void prv_cancel_timer(AppTimer **timer) {
  if (*timer) app_timer_cancel(*timer);
  *timer = NULL;
}

static void prv_close(void *context) {
  s_close_timer = NULL;
  window_stack_pop_all(true);
}

static void prv_close_after(uint32_t ms) {
  prv_cancel_timer(&s_close_timer);
  s_close_timer = app_timer_register(ms, prv_close, NULL);
}

static void prv_set_state(State state) {
  s_state = state;
  layer_mark_dirty(s_layer);
}

static void prv_stop_microphone(void) {
  prv_cancel_timer(&s_mic_timer);
  mic_capture_stop();
}

// Chunks

static Chunk *prv_filling(void) {
  return s_chunks[(s_first + s_ready) % s_chunk_count];
}

static void prv_begin_chunk(void) {
  // Fall back to half the data while the phone can't keep up, rather than lose words
  if (s_ready >= s_chunk_count / 3) {
    s_half_rate = true;
  } else if (s_ready <= 1) {
    s_half_rate = false;
  }
  Chunk *chunk = prv_filling();
  chunk->data[0] = s_half_rate;
  chunk->data[1] = s_adpcm.index;
  chunk->data[2] = (uint16_t)s_adpcm.predictor & 0xff;
  chunk->data[3] = (uint16_t)s_adpcm.predictor >> 8;
  chunk->size = CHUNK_HEADER;
  s_high_nibble = false;
}

//! Stops recording. What was heard since the last full chunk is made ready too.
static void prv_end_recording(void) {
  prv_stop_microphone();
  if (s_state == StateListening && s_ready < s_chunk_count && prv_filling()->size > CHUNK_HEADER) s_ready++;
}

static void prv_fail(const char *problem) {
  prv_end_recording();
  prv_cancel_timer(&s_retry_timer);
  s_problem = problem;
  prv_set_state(StateFailed);
  vibes_double_pulse();
  light_enable_interaction();
}

//! Stops recording and sends the rest.
static void prv_finish(void) {
  if (s_state != StateListening) return;
  prv_end_recording();
  if (!s_sent && !s_ready) {
    prv_close(NULL);
    return;
  }
  prv_set_state(StateSending);
  prv_pump();
}

static void prv_audio(const int16_t *samples, size_t count, void *context) {
  if (s_state != StateListening) return;
  s_mic_tries = 0;
  s_samples += count;
  int peak = 0;
  for (size_t i = 0; i < count; i += 4) peak = abs(samples[i]) > peak ? abs(samples[i]) : peak;
  // Follows louder sound at once, and dies away slowly
  s_level = peak > s_level ? peak : s_level - s_level / 12;

  int16_t halved[160];
  // Both rates go through the filter, so that it's ready when the rate changes
  for (size_t start = 0; start < count; start += 320) {
    const int size = count - start < 320 ? count - start : 320;
    const int half = halve_rate(&s_halver, samples + start, size, halved);
    const int16_t *in = s_half_rate ? halved : samples + start;
    const int in_count = s_half_rate ? half : size;
    Chunk *chunk = prv_filling();
    for (int i = 0; i < in_count; i++) {
      const uint8_t code = adpcm_encode(&s_adpcm, in[i]);
      if (s_high_nibble) {
        chunk->data[chunk->size - 1] |= code << 4;
      } else {
        chunk->data[chunk->size++] = code;
      }
      s_high_nibble = !s_high_nibble;
    }
    // A multiple of what fits, at either rate
    if (chunk->size >= CHUNK_SIZE) {
      s_ready++;
      if (s_ready == s_chunk_count) {
        s_ended_early = true;
        prv_finish();
        return;
      }
      prv_begin_chunk();
      prv_pump();
    }
  }
  if (s_samples >= MAX_SECONDS * MIC_CAPTURE_SAMPLE_RATE) prv_finish();
}

static void prv_retry_microphone(void *context) {
  s_mic_timer = NULL;
  prv_listen();
}

static void prv_microphone_stopped(MicCaptureStopReason reason, void *context) {
  if (s_state != StateListening) return;
  switch (reason) {
    case MicCaptureStopReasonFocusLost:
      // Goes on once whatever covers the app, such as a notification, is gone. See prv_focus.
      break;
    case MicCaptureStopReasonPermissionRevoked:
      prv_fail("Allow the microphone in the Pebble app");
      break;
    default:
      prv_finish();
      break;
  }
}

//! Starts or resumes recording.
static void prv_listen(void) {
  if (s_state != StateListening || mic_capture_is_active()) return;
  const MicCaptureStartResult result = mic_capture_start(
      (MicCaptureHandlers){.data = prv_audio, .stopped = prv_microphone_stopped}, NULL);
  switch (result) {
    case MicCaptureStartOk:
      break;
    case MicCaptureStartErrPermissionDenied:
      prv_fail("Allow the microphone in the Pebble app");
      break;
    case MicCaptureStartErrNotForeground:
      // prv_focus tries again
      break;
    case MicCaptureStartErrBusy:
      if (++s_mic_tries < MIC_TRIES) {
        prv_cancel_timer(&s_mic_timer);
        s_mic_timer = app_timer_register(200, prv_retry_microphone, NULL);
        break;
      }
      // fall through
    default:
      prv_fail("The microphone isn't available");
      break;
  }
}

static void prv_focus(bool in_focus) {
  if (in_focus) prv_listen();
}

// Messages

static bool prv_send_next(void) {
  DictionaryIterator *out;
  if (app_message_outbox_begin(&out) != APP_MSG_OK) return false;
  dict_write_uint32(out, MESSAGE_KEY_SESSION, s_session);
  if (s_state == StateCancelling) {
    dict_write_uint8(out, MESSAGE_KEY_CANCEL, 1);
  } else if (s_ready) {
    const Chunk *chunk = s_chunks[s_first];
    dict_write_uint32(out, MESSAGE_KEY_SEQUENCE, s_sent);
    dict_write_data(out, MESSAGE_KEY_AUDIO, chunk->data, chunk->size);
  } else {
    dict_write_uint32(out, MESSAGE_KEY_TOTAL, s_sent);
  }
  return app_message_outbox_send() == APP_MSG_OK;
}

static void prv_retry(void *context) {
  s_retry_timer = NULL;
  prv_pump();
}

static void prv_send_failed(void) {
  if (s_state == StateCancelling) {
    prv_close(NULL);
    return;
  }
  if (s_state != StateListening && s_state != StateSending) return;
  if (!s_failures++) s_failing_since = prv_now_ms();
  if (s_failures >= GIVE_UP_TRIES && prv_now_ms() - s_failing_since >= GIVE_UP_MS) {
    prv_fail(connection_service_peek_pebble_app_connection() ? "Your phone didn't accept it" : "Phone not connected");
    return;
  }
  prv_cancel_timer(&s_retry_timer);
  s_retry_timer = app_timer_register(RETRY_MS, prv_retry, NULL);
}

//! Sends whatever is next, unless that has to wait.
static void prv_pump(void) {
  if (s_outbox_busy || s_retry_timer) return;
  const bool has_something =
      s_state == StateSending || s_state == StateCancelling || (s_state == StateListening && s_ready);
  if (!has_something) return;
  s_outbox_busy = prv_send_next();
  if (!s_outbox_busy) prv_send_failed();
}

static void prv_sent(DictionaryIterator *sent, void *context) {
  s_outbox_busy = false;
  s_failures = 0;
  if (s_state == StateCancelling) {
    if (dict_find(sent, MESSAGE_KEY_CANCEL)) {
      prv_close(NULL);
    } else {
      prv_pump();
    }
    return;
  }
  const Tuple *session = dict_find(sent, MESSAGE_KEY_SESSION);
  if (!session || session->value->uint32 != s_session) return;
  if (dict_find(sent, MESSAGE_KEY_TOTAL)) {
    if (s_state != StateSending) return;
    prv_set_state(StateDone);
    vibes_short_pulse();
    light_enable_interaction();
    prv_close_after(s_ended_early ? 4000 : 1500);
    return;
  }
  s_sent++;
  s_first = (s_first + 1) % s_chunk_count;
  s_ready--;
  prv_pump();
}

static void prv_not_sent(DictionaryIterator *failed, AppMessageResult reason, void *context) {
  s_outbox_busy = false;
  prv_send_failed();
}

//! The phone listens along, and says when there has been silence for a while.
static void prv_received(DictionaryIterator *message, void *context) {
  const Tuple *session = dict_find(message, MESSAGE_KEY_SESSION);
  const Tuple *finish = dict_find(message, MESSAGE_KEY_FINISH);
  if (!session || !finish || session->value->uint32 != s_session || s_state != StateListening) return;
  if (finish->value->int32 == FINISH_SILENCE) {
    prv_stop_microphone();
    prv_set_state(StateNothingHeard);
    prv_close_after(2000);
  } else {
    prv_finish();
  }
}

// Buttons

static void prv_start(void) {
  s_session = (uint32_t)time(NULL);
  s_sent = s_samples = 0;
  s_first = s_ready = s_failures = s_mic_tries = s_level = 0;
  s_ended_early = false;
  s_adpcm = (Adpcm){0};
  s_halver = (Halver){{0}};
  s_half_rate = false;
  prv_set_state(StateListening);
  if (!s_chunk_count) {
    prv_fail("Not enough memory");
  } else if (!connection_service_peek_pebble_app_connection()) {
    // Better to say so now than after five minutes of talking
    prv_fail("Phone not connected");
  } else {
    prv_begin_chunk();
    prv_listen();
  }
}

static void prv_up(ClickRecognizerRef recognizer, void *context) {
  if (s_state == StateListening) {
    prv_finish();
  } else if (s_state == StateFailed) {
    if (!s_sent && !s_ready) {
      prv_start();
      return;
    }
    // Everything that isn't sent yet is still here
    s_failures = 0;
    prv_set_state(StateSending);
    prv_pump();
  }
}

static void prv_down(ClickRecognizerRef recognizer, void *context) {
  const bool is_known = s_sent || s_outbox_busy;
  if ((s_state == StateListening || s_state == StateSending || s_state == StateFailed) && is_known) {
    // The phone throws away what it has
    prv_stop_microphone();
    prv_cancel_timer(&s_retry_timer);
    prv_set_state(StateCancelling);
    prv_close_after(1500);
    prv_pump();
  } else if (s_state != StateCancelling) {
    prv_stop_microphone();
    prv_close(NULL);
  }
}

static void prv_clicks(void *context) {
  window_single_click_subscribe(BUTTON_ID_UP, prv_up);
  window_single_click_subscribe(BUTTON_ID_DOWN, prv_down);
  window_single_click_subscribe(BUTTON_ID_BACK, prv_down);
}

// Drawing

#define COLOR_ORB PBL_IF_COLOR_ELSE(GColorIndigo, GColorBlack)
#define COLOR_DONE PBL_IF_COLOR_ELSE(GColorIslamicGreen, GColorBlack)
#define COLOR_FAILED PBL_IF_COLOR_ELSE(GColorDarkCandyAppleRed, GColorBlack)

static void prv_draw_check(GContext *ctx, GPoint c, int size, int width, GColor color) {
  graphics_context_set_stroke_color(ctx, color);
  graphics_context_set_stroke_width(ctx, width);
  const GPoint corner = GPoint(c.x - size / 4, c.y + size / 2);
  graphics_draw_line(ctx, GPoint(c.x - size * 3 / 4, c.y), corner);
  graphics_draw_line(ctx, corner, GPoint(c.x + size * 3 / 4, c.y - size / 2));
}

static void prv_draw_cross(GContext *ctx, GPoint c, int size, int width, GColor color) {
  graphics_context_set_stroke_color(ctx, color);
  graphics_context_set_stroke_width(ctx, width);
  const int d = size / 2;
  graphics_draw_line(ctx, GPoint(c.x - d, c.y - d), GPoint(c.x + d, c.y + d));
  graphics_draw_line(ctx, GPoint(c.x - d, c.y + d), GPoint(c.x + d, c.y - d));
}

static void prv_draw_retry(GContext *ctx, GPoint c, int size, GColor color) {
  graphics_context_set_stroke_color(ctx, color);
  graphics_context_set_stroke_width(ctx, 3);
  const int r = size * 2 / 3;
  graphics_draw_arc(ctx, GRect(c.x - r, c.y - r, 2 * r, 2 * r), GOvalScaleModeFitCircle, DEG_TO_TRIGANGLE(75),
                    DEG_TO_TRIGANGLE(375));
  graphics_draw_line(ctx, GPoint(c.x + r, c.y - r), GPoint(c.x + r, c.y - 3));
  graphics_draw_line(ctx, GPoint(c.x + r, c.y - 3), GPoint(c.x + 3, c.y - 3));
}

static void prv_draw_text(GContext *ctx, const char *text, const char *font, GRect box, GColor color) {
  graphics_context_set_text_color(ctx, color);
  graphics_draw_text(ctx, text, fonts_get_system_font(font), box, GTextOverflowModeWordWrap, GTextAlignmentCenter, NULL);
}

static void prv_draw(Layer *layer, GContext *ctx) {
  const GRect full = layer_get_bounds(layer);
  const GRect area = layer_get_unobstructed_bounds(layer);
  graphics_context_set_antialiased(ctx, true);
  graphics_context_set_fill_color(ctx, GColorWhite);
  graphics_fill_rect(ctx, full, 0, GCornerNone);

  // What the buttons do, next to them
  const int edge = full.size.w - PBL_IF_ROUND_ELSE(full.size.w * 7 / 100 + 22, 16);
  const GPoint up = GPoint(edge, full.size.h / 4);
  const GPoint down = GPoint(edge, full.size.h * 3 / 4);
  const int margin = full.size.w - edge + 16;
  const GPoint center = GPoint(full.size.w / 2, area.size.h / 2);

  switch (s_state) {
    case StateListening: {
      prv_draw_check(ctx, up, 16, 3, COLOR_DONE);
      prv_draw_cross(ctx, down, 16, 3, COLOR_FAILED);
      const int smallest = full.size.w / 10;
      const int room = full.size.w / 2 - margin - smallest;
      // Quiet speech should show too, so not in proportion
      int level = 0;
      for (int left = s_level / 64; left; left >>= 1) level++;
      const GPoint orb = GPoint(center.x, center.y - 12);
      const int radius = smallest + room * level / 9;
#ifdef PBL_COLOR
      graphics_context_set_fill_color(ctx, GColorLavenderIndigo);
      graphics_fill_circle(ctx, orb, radius);
#else
      graphics_context_set_stroke_color(ctx, COLOR_ORB);
      graphics_context_set_stroke_width(ctx, 2);
      graphics_draw_circle(ctx, orb, radius);
#endif
      graphics_context_set_fill_color(ctx, COLOR_ORB);
      graphics_fill_circle(ctx, orb, smallest);
      const int seconds = s_samples / MIC_CAPTURE_SAMPLE_RATE;
      char time_text[8];
      snprintf(time_text, sizeof(time_text), "%d:%02d", seconds / 60 % 10, seconds % 60);
      prv_draw_text(ctx, time_text, FONT_KEY_GOTHIC_24_BOLD,
                    GRect(margin, area.size.h - 34, full.size.w - 2 * margin, 30), GColorBlack);
      break;
    }
    case StateSending:
      prv_draw_text(ctx, "Sending...", FONT_KEY_GOTHIC_28_BOLD, GRect(0, center.y - 20, full.size.w, 34), COLOR_ORB);
      prv_draw_cross(ctx, down, 16, 3, COLOR_FAILED);
      break;
    case StateDone: {
      const GPoint middle = GPoint(center.x, center.y - (s_ended_early ? 24 : 0));
      const int radius = full.size.w / 4;
      graphics_context_set_fill_color(ctx, COLOR_DONE);
      graphics_fill_circle(ctx, middle, radius);
      prv_draw_check(ctx, middle, radius, 7, GColorWhite);
      if (s_ended_early) {
        prv_draw_text(ctx, "Cut short: slow connection", FONT_KEY_GOTHIC_18_BOLD,
                      GRect(margin, middle.y + radius + 4, full.size.w - 2 * margin, 44), GColorBlack);
      }
      break;
    }
    case StateNothingHeard:
      prv_draw_text(ctx, "Didn't hear anything", FONT_KEY_GOTHIC_24_BOLD,
                    GRect(margin, center.y - 32, full.size.w - 2 * margin, 60), GColorBlack);
      break;
    case StateFailed: {
      const char *font = full.size.w < 180 ? FONT_KEY_GOTHIC_18_BOLD : FONT_KEY_GOTHIC_24_BOLD;
      const GRect room = GRect(margin, 0, full.size.w - 2 * margin, area.size.h);
      const int height = graphics_text_layout_get_content_size(s_problem, fonts_get_system_font(font), room,
                                                               GTextOverflowModeWordWrap, GTextAlignmentCenter).h;
      prv_draw_text(ctx, s_problem, font, GRect(room.origin.x, center.y - height / 2 - 4, room.size.w, height + 8),
                    COLOR_FAILED);
      prv_draw_retry(ctx, up, 16, GColorBlack);
      prv_draw_cross(ctx, down, 16, 3, COLOR_FAILED);
      break;
    }
    case StateCancelling:
      break;
  }
}

static void prv_animate(void *context) {
  if (s_state == StateListening) layer_mark_dirty(s_layer);
  s_draw_timer = app_timer_register(100, prv_animate, NULL);
}

// The app

static void prv_load(Window *window) {
  Layer *root = window_get_root_layer(window);
  s_layer = layer_create(layer_get_bounds(root));
  layer_set_update_proc(s_layer, prv_draw);
  layer_add_child(root, s_layer);
}

static void prv_unload(Window *window) {
  layer_destroy(s_layer);
}

static void prv_init(void) {
  app_message_register_outbox_sent(prv_sent);
  app_message_register_outbox_failed(prv_not_sent);
  app_message_register_inbox_received(prv_received);
  app_message_open(64, dict_calc_buffer_size(3, sizeof(uint32_t), sizeof(uint32_t), CHUNK_SIZE));
  // Faster messages, for more power, but only while this is open
  app_comm_set_sniff_interval(SNIFF_INTERVAL_REDUCED);

  while (s_chunk_count < MAX_CHUNKS && heap_bytes_free() > sizeof(Chunk) + SPARE_HEAP) {
    Chunk *chunk = malloc(sizeof(Chunk));
    if (!chunk) break;
    s_chunks[s_chunk_count++] = chunk;
  }
  APP_LOG(APP_LOG_LEVEL_INFO, "%d chunks", s_chunk_count);

  s_window = window_create();
  window_set_click_config_provider(s_window, prv_clicks);
  window_set_window_handlers(s_window, (WindowHandlers){.load = prv_load, .unload = prv_unload});
  window_stack_push(s_window, false);
  app_focus_service_subscribe_handlers((AppFocusHandlers){.did_focus = prv_focus});
  light_enable_interaction();
  prv_start();
  s_draw_timer = app_timer_register(100, prv_animate, NULL);
}

static void prv_deinit(void) {
  if (s_state == StateDone) exit_reason_set(APP_EXIT_ACTION_PERFORMED_SUCCESSFULLY);
  mic_capture_stop();
  app_focus_service_unsubscribe();
  app_comm_set_sniff_interval(SNIFF_INTERVAL_NORMAL);
  window_destroy(s_window);
  for (int i = 0; i < s_chunk_count; i++) free(s_chunks[i]);
}

int main(void) {
  prv_init();
  app_event_loop();
  prv_deinit();
}
