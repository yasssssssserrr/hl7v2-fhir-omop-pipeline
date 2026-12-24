# Dashboard design

The rules the dashboard in `src/main/resources/static` follows, so a change keeps it consistent. Plain HTML, CSS and JavaScript, no build step, no web fonts, no external requests.

The surface ladder, hairline borders instead of shadows, the radius scale and the tight tracking on large numbers follow the ideas in the Linear analysis from [awesome-design-md](https://github.com/VoltAgent/awesome-design-md). Its colours, accent and typeface are not used.

## Principles

- **A work surface for a reviewer**, not a marketing page: the numbers and the one open task (codes awaiting review) come first.
- **One accent.** Blue is the data colour and the focus colour. Green, amber and red mean only *valid*, *warning*, *rejected*, and are always paired with a word.
- **Depth from surfaces and hairlines**, not shadows: page, then panel, then the table header band.
- **Nothing decorative.** No gradients, icons in tinted squares or illustrations.

## Tokens

| Token | Light | Dark | Use |
|---|---|---|---|
| `--page` | `#f6f6f4` | `#0c0d0f` | Page background |
| `--surface-1` | `#ffffff` | `#131417` | Panels, the stage strip |
| `--surface-2` | `#f8f8f6` | `#1a1b1f` | Table header band |
| `--line` | `#e4e4e0` | `#25272c` | Hairline borders and row rules |
| `--grid` | `#ececea` | `#1f2126` | Chart grid, meter track |
| `--text-primary` / `--text-secondary` | `#191919` / `#5f5f5c` | `#efefef` / `#a3a3a3` | Text |
| `--series-1` | `#257de0` | `#338ced` | Bars, meters, links, focus ring |
| `--ok` / `--warn` / `--bad` | `#008a17` / `#b26b00` / `#c62f30` | `#0aac23` / `#e0a030` / `#eb6263` | Outcome and status only |

Radius: 12 px panels, 8 px controls, 6 px table header ends, full pills for badges.

## Type

System font stack. Numbers use tabular figures; large numbers (stage strip, outcomes, cohorts) at 1.6 rem, weight 600, tracking -0.02 em. Codes (LOINC, finding codes, local codes) are monospace. Table text is 0.875 rem.

## Components

- **Stage strip:** five cells with a figure and one line each, the pipeline from source to terminology.
- **Panel:** title, one sentence of context, then the content. Long tables sit in a horizontal scroller; the full terminology table is collapsed.
- **Badge:** status word in a coloured outline (*approved*, *pending*, *rejected*, *warning*). The word carries the meaning.
- **Meter:** a thin bar for a share, always next to its number.
- **Tables:** numbers right-aligned, row hover tint, header on the second surface.

## Accessibility

- Text contrast of at least 4.5:1 in both themes; status colours are never the only signal.
- A 2 px solid focus ring in the accent colour on every control. Solid, not translucent, so it stays above 3:1.
- Touch targets of at least 44 px on coarse pointers; no horizontal page scroll down to 375 px.
- Transitions of 150 ms, switched off for `prefers-reduced-motion`.
