# Make your own clock style

A clock style sets the colours and lettering of Rusty's Clock lock screen. Rusty comes with
seven: Ambient, Midnight, Slate, Ember, Paper, Snowfall and OLED. You can add one of your own from a
small text file.

## Quick start

1. Download [`amber-night.json`](clock-styles/amber-night.json), or copy the example below into a
   file ending in `.json`.
2. Change the name and colours in any text editor and save it.
3. Copy the file to the device that runs Rusty.
4. Open Settings → Lock screen → Clock style → **Add from file…** and choose it.

Rusty checks the file and uses it straight away. If something is wrong it says what, and your
current style stays. Adding another file replaces the one you added before.

No files to choose from? Some TVs and Echo devices come without a file picker. Rusty then lets you
paste the text of the file instead.

## Example

```json
{
  "format": "rusty-clock-style",
  "version": 1,
  "name": "Amber Night",
  "colors": {
    "text": "#F6EBDD",
    "textMuted": "#C9B8A3",
    "backgroundStart": "#2A1A10",
    "backgroundEnd": "#0B0806",
    "accent": "#F2A541"
  },
  "typography": {
    "display": "bricolage_regular"
  }
}
```

## What each line does

Every line is required, and nothing else may be added.

| Line | What it changes | What you can write |
|---|---|---|
| `format` | Tells Rusty what the file is | Always `"rusty-clock-style"` |
| `version` | The version of this format | Always `1`, without quotes |
| `name` | The name shown in the Clock style list | 1 to 40 characters |
| `text` | The time, and the settings, info and menu icons | A colour |
| `textMuted` | The date, and the line below it that shows the current song | A colour |
| `backgroundStart` | The background at the top left | A colour |
| `backgroundEnd` | The background at the bottom right; Rusty blends between the two | A colour |
| `accent` | The highlight in the lock screen's menu | A colour |
| `display` | The lettering of the time | One of the five fonts below |

**Colours** are written as `#` and six digits, such as `#F2A541`. Short codes (`#FA4`), names
(`orange`) and see-through colours are not accepted. For a plain background, use the same colour
for `backgroundStart` and `backgroundEnd`.

**Fonts:** `hanken_regular`, `hanken_medium`, `hanken_semibold` (clean, from light to heavy),
`bricolage_regular`, `bricolage_bold` (more character).

## Keep it readable

Rusty refuses colours that are too close to the background to read across a room. It checks
against both background colours:

| Colour | Contrast needed |
|---|---|
| `text` | at least 4.5:1 |
| `textMuted` | at least 3:1 |
| `accent` | at least 3:1 |

Any online contrast checker shows this number. If a colour is refused, make it lighter on a dark
background, or darker on a light one.

Light backgrounds work too: use dark `text` and `textMuted`. Fade background then uses white
instead of black.

## What a clock style cannot change

- The size and position of the time and date.
- Pictures, animations and fonts of your own.
- Spotify Canvas, Now Playing and every other screen.
- 12 or 24-hour time and Fade background, which have their own settings on the same page.

The file only holds colours and a font name. It cannot run anything or load anything from the
internet.

## If Rusty refuses the file

| Message | What to do |
|---|---|
| Not valid JSON | Look for a missing comma, quote or bracket |
| Unexpected text after the clock style | Delete anything after the last `}` |
| "format" must be "rusty-clock-style" | Copy the first two lines of the example |
| Unsupported version | Write `1`, without quotes |
| Unknown key / Missing key | Compare the names with the example; capitals matter |
| "name" must be 1-40 printable characters | Shorten the name, or add one |
| must be #RRGGBB | Write the colour as `#` and six digits |
| typography.display must be one of | Use one of the five font names above |
| contrast … is below … | Move that colour further from the background |
| too large | The limit is 4096 bytes; a normal style is about 350 |
| not UTF-8 text | Save the file again as plain text, UTF-8 |
