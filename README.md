
ClassicAssistant is an Android app that registers as a share target so you can
highlight text in any app, tap "Share", and instantly create a calendar event.
A built-in natural language parser extracts the date, time, duration, location,
and title from the shared text -- no external services required.

It can also be your phone's digital assistant: hold the power button, say
"dentist Tuesday at 3" or "buy milk", and it's added to your calendar or
TickTick. It can also set timers and alarms. This part is optional and does use online services (see below).

⚠️ This is entirely AI generated code. It works well on my daily device, but be warned that it has not been tested beyond this, and is always subject to breaking changes. Consider yourself warned.


## Download

https://github.com/tylermolamphy/ClassicAssistant/releases

**Upgrading from Share to Calendar (v0.3.1 or earlier)?** Version 1.0 has a new
name and app ID, so it installs as a separate app and your settings don't carry
over. Set up ClassicAssistant, then uninstall Share to Calendar.


## Screenshots

| Settings | Adding to Event |
|:---:|:---:|
| ![Settings screen](https://github.com/tylermolamphy/ClassicAssistant/raw/ci-screenshots/latest/screenshot_settings.png) | ![Confirm screen](https://github.com/tylermolamphy/ClassicAssistant/raw/ci-screenshots/latest/screenshot_confirm.png) |


## Voice Assistant

Open the app and tap **Voice assistant** to set it up:

1. Choose ClassicAssistant as the **default assistant** and allow the microphone. If holding the power button doesn't open it, look for the power or side button in your phone's settings; some phones don't allow other assistants there.
2. Add an [OpenRouter](https://openrouter.ai/settings/keys) API key. Usage is billed to your OpenRouter account.
3. For tasks, add a TickTick API token (TickTick web app > Settings > Account > API Token). Tasks go to your inbox unless you pick another list.
4. Pick a default calendar on the main screen. Choose one from your Google account if events should sync to Google Calendar.

Speak after the sound. Recording stops when you pause, or when you tap. A wave fills from left to right as your recording is sent, so if it stalls, so has your connection. Ones and zeros mean it was sent and the app is waiting for a reply. You can name several things at once: "do dishes, take out trash, and dentist Tuesday at 3" adds two tasks and an event. The result is shown for a few seconds with **Undo** and **Edit** for each item, plus **Undo all**. The sounds follow your ring volume, so they are off in silent mode. The assistant always uses the phone's own microphone and speaker, even with Bluetooth connected. Music playing on the phone's speaker is paused while the assistant listens and works, then resumes; music on Bluetooth or headphones keeps playing. If you're offline or a service is down, the recording is kept and added later.

**Timers and alarms** go to your phone's Clock app: "set a timer for 10 minutes", "wake me up at 7" or "alarm at 6:30 on weekdays".
- Alarms for one day can only be set for the next 24 hours, because Android doesn't let apps give the Clock app a date. For later ones you can add a calendar event with a reminder instead.
- They are never set late: if there's no connection when you ask, you're told instead.
- Change or cancel them in the Clock app.

**Privacy**
- Recordings and transcripts are sent to OpenRouter and the companies running the models, restricted to providers that don't collect your data. Tasks are sent to TickTick.
- A recording is deleted from the phone once it has been added, or when nothing to add was found in it.
- API keys are stored encrypted on the phone.
- It works while the phone is locked, so anyone holding your phone can add items and use your OpenRouter credit. Your existing events and tasks are never shown.


## Supported Input Formats

The parser handles a wide range of natural language patterns:

**Dates**
- Relative: "today", "tonight", "tomorrow", "in 3 days", "in 2 weeks"
- Day names (full): "next Monday", "this Thursday", "on Friday", bare "Monday"
- Day names (abbreviated): "Mon", "Tue" / "Tues", "Wed", "Thu" / "Thur" / "Thurs", "Fri", "Sat", "Sun"
- Month and day: "Jan 15", "January 15th", "January 15, 2025", "Feb 20"
- Ordinal-first: "15th of January", "3rd March", "21st June 2026"
- Numeric with year: "1/25/2025", "1-25-2025"
- Numeric without year: "1/15" (rolls to next year if the date has already passed)
- ISO 8601: "2025-03-15"

**Times**
- Keywords: "noon", "at noon", "midnight", "at midnight"
- 12-hour: "at 2pm", "at 2:30 PM", "3pm" (standalone, no "at" required)
- 24-hour: "at 14:00", "at 18:30"
- O'clock: "3 o'clock", "at 9 o'clock pm"
- Half / quarter: "half past 2pm", "quarter past 9am", "quarter to 5pm"

**Time Ranges**
- Hyphen / dash: "9am-10am", "2-4pm" (start inherits end meridiem), "9:00–17:00"
- Start inferred from context: "11-1pm" (11 AM to 1 PM)
- Past midnight: "9pm-1am", "8pm-midnight", "10pm for 3 hours" (ends the next day)
- From … to: "from 9am to 12pm"
- With separators: "7:30 PM – 9:30 PM" (en dash, em dash)

**Duration / End Time**
- Hours: "for 1 hour", "for an hour", "for 2 hours"
- Hours and minutes: "for 2 hours and 30 minutes"
- Decimal hours: "for 1.5 hours", "for 2.5 hours"
- Minutes: "for 30 minutes", "for 45 mins"
- Half hour: "for half an hour", "for half hour"
- Until: "until 4pm", "till 3:30pm", "through 5pm", "thru 6pm"
- Deadline: "by 5pm" (used as end time when a start time is present)
- Default duration is 1 hour when only a start time is given

**Location**
- "at Conference Room B", "in Building 4", "at Starbucks"

**Examples**

| Input | Result |
|---|---|
| Lunch with Sarah tomorrow at noon | Tomorrow · 12:00–13:00 · "Lunch with Sarah" |
| Team meeting next Tuesday at 3pm for 1 hour in Conference Room B | Next Tue · 15:00–16:00 · "Team meeting" at Conference Room B |
| Dentist appointment Jan 15 at 2:30pm | Jan 15 · 14:30–15:30 |
| Team offsite tomorrow | All-day tomorrow |
| Mon at 3pm | Next Monday · 15:00–16:00 |
| Workshop from 9am to 12pm | Today · 09:00–12:00 |
| Doctor at quarter past 9am | Today · 09:15–10:15 |
| 15th of January at 3pm | Jan 15 · 15:00–16:00 |
| Friday, February 14 · 7:30 PM – 9:30 PM | Feb 14 · 19:30–21:30 |
| When: Tuesday January 14, 2025 at 3:00 PM | Jan 14 2025 · 15:00–16:00 |
| Hey, can you do Thursday 2pm? | Next Thu · 14:00–15:00 |

