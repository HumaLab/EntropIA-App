# EntropIA móvil — design system

Synced from project sources (read-only). Dark color-scheme only.
Source of truth for every artboard under `design/`.

## Colors

| Token | Value | Usage · Source |
| --- | --- | --- |
| `--bg` | `#07080c` | App background · `apps/mobile/src/app.css` |
| `--ambient` | `#0a0c11` | Input background · `apps/mobile/src/app.css` |
| `--surface` | `#0d1017` | Cards, topbar, phone screen · `apps/mobile/src/app.css` |
| `--raised` | `#12151d` | Buttons default, capture cards, thumbs · `apps/mobile/src/app.css` |
| `--elevated` | `#171a23` | Hover states, thumb fallback · `apps/mobile/src/app.css` |
| `--text` | `#e2e6ee` | Primary text · `apps/mobile/src/app.css` |
| `--secondary` | `#a5adbc` | Secondary text, icons · `apps/mobile/src/app.css` |
| `--muted` | `#7d8596` | Hints, eyebrows, placeholders · `apps/mobile/src/app.css` |
| `--accent` | `#9aa4c7` | Primary action fill, logo, links · `apps/mobile/src/app.css` |
| `--accent-hover` | `#b2bbd8` | Links, primary hover, focus-adjacent · `apps/mobile/src/app.css` |
| `--accent-soft` | `rgba(154, 164, 199, 0.13)` | Brand mark wash, ghost hover, seg active · `apps/mobile/src/app.css` |
| `--danger` | `#e26f7f` | Errors, destructive · `apps/mobile/src/app.css` |
| `--success` | `#79c39f` | Consent granted, ok states · `apps/mobile/src/app.css` |
| `--warning` | `#d8ad6a` | GPS / storage notices · `apps/mobile/src/app.css` |
| `--info` | `#86aef4` | Informational banners · `apps/mobile/src/app.css` |
| `--hair` | `rgba(226, 230, 238, 0.14)` | Hairline separators, borders · `apps/mobile/src/app.css` |

Status dots on batch rows cycle `accent → success → warning` (`apps/mobile/src/App.svelte`).

## Typography

| Token | Value | Usage · Source |
| --- | --- | --- |
| `--serif` | `ui-serif, Georgia, "Times New Roman", serif` | Titles, brand, greetings · `apps/mobile/src/app.css` |
| `--sans` | `system-ui, -apple-system, "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif` | Body, controls · `apps/mobile/src/app.css` |
| `--mono` | `ui-monospace, SFMono-Regular, Menlo, Consolas, monospace` | Hashes, codes, filenames · `apps/mobile/src/app.css` (`.mono`, `.input-mono`) |
| `--fs-xs` | `11px` | Eyebrows, chips · `apps/mobile/src/app.css` |
| `--fs-sm` | `12px` | Meta, hints · `apps/mobile/src/app.css` |
| `--fs-base` | `14px` | Body · `apps/mobile/src/app.css` |
| `--fs-md` | `16px` | Thumb-zone primary · `apps/mobile/src/app.css` |
| `--fs-lg` | `18px` | Brand, mono input · `apps/mobile/src/app.css` |
| `--fs-xl` | `22px` | Greetings · `apps/mobile/src/app.css` |
| `--fs-xxl` | `30px` | Cover title · `apps/mobile/src/app.css` |
| `--lh-tight` | `1.22` | Headings · `apps/mobile/src/app.css` |
| `--lh-body` | `1.46` | Body · `apps/mobile/src/app.css` |
| `--tracking-caps` | `0.075em` | Eyebrows, brand kicker · `apps/mobile/src/app.css` |

## Spacing

| Token | Value | Usage · Source |
| --- | --- | --- |
| `--sp-1` | `4px` | Tight gaps · `apps/mobile/src/app.css` |
| `--sp-2` | `8px` | Default gap · `apps/mobile/src/app.css` |
| `--sp-3` | `12px` | Card padding base · `apps/mobile/src/app.css` |
| `--sp-4` | `16px` | — · `apps/mobile/src/app.css` |
| `--sp-5` | `20px` | Page inset · `apps/mobile/src/app.css` |
| `--sp-6` | `24px` | — · `apps/mobile/src/app.css` |
| `--sp-8` | `32px` | — · `apps/mobile/src/app.css` |
| `--touch-min` | `48px` | Minimum touch target; every button ≥ 48px, thumb-zone primary 56px · `apps/mobile/src/app.css` |

## Radius

| Token | Value | Usage · Source |
| --- | --- | --- |
| `--r6` | `6px` | Focus ring shape · `apps/mobile/src/app.css` |
| `--r8` | `8px` | Inputs, banners · `apps/mobile/src/app.css` |
| `--r10` | `10px` | Buttons · `apps/mobile/src/app.css` |
| `--r12` | `12px` | Capture cards, section cards · `apps/mobile/src/app.css` |
| `--rfull` | `999px` | Chips, segmented, switches · `apps/mobile/src/app.css` |

## Shadows & motion

| Token | Value | Usage · Source |
| --- | --- | --- |
| `--dur-fast` | `0.12s` | Switch, press feedback · `apps/mobile/src/app.css` |
| `--dur-med` | `0.2s` | — · `apps/mobile/src/app.css` |
| `--focus-ring` | `3px solid var(--accent-hover)` | Visible focus on all controls · `apps/mobile/src/app.css` |

No elevation shadows anywhere: depth is expressed only through the surface scale (`surface → raised → elevated`) and hairlines. Press feedback is `transform: scale(0.97)`; disabled under `prefers-reduced-motion` (`apps/mobile/src/app.css`).

## Components

- **Logo** — geometric «e»: solid left half-disc + upper-right quarter bowl, minus a lower quarter hole; inline SVG, `currentColor`, centered on its circle spine, not its bbox · `apps/mobile/src/lib/ui/Logo.svelte`.
- **Icon** — 24×24 stroke icons (`stroke-width 1.8`, round caps), `currentColor`; transport glyphs filled (pause/play/stop/record); named set: `back settings plus document photo interview export rotate-left rotate-right crop perspective check close trash pause play stop record dots flag location bluetooth warning info` · `apps/mobile/src/lib/ui/Icon.svelte`.
- **Cover** — serif app title top, large logo optically centered in remaining space, three shortcuts bottom (`Foto`, `Grabar`, `Lotes`); landscape splits title+logo left, shortcuts right · `apps/mobile/src/App.svelte`, `apps/mobile/src/app.css` (`.cover*`).
- **Lotes header (`.brandbar`)** — back button, logo in soft circle + serif wordmark, settings action · `apps/mobile/src/App.svelte`.
- **TopBar** — sticky, opaque `surface`, back + serif title + muted subtitle + optional actions · `apps/mobile/src/lib/ui/TopBar.svelte` (via `.topbar`).
- **Capture row (`.cap`)** — three cards: `Documento / Varias páginas`, `Foto / Una imagen`, `Entrevista / Audio y consentimiento` · `apps/mobile/src/App.svelte`.
- **Rows (`.row`)** — 76px, thumb/icon + title + meta + chevron; batch rows add status dot + overflow menu · `apps/mobile/src/App.svelte`.
- **Ficha** — `FICHA` eyebrow + labeled fields (`Título`, `Descripción`, `Fecha (admite aproximada)`, `Autor o creador`…); interview adds participants + consent state chip · `apps/mobile/src/lib/FichaForm.svelte`, item screens.
- **Settings → Procesamiento** — segmented `Clásica / Inteligente / Avanzada` + toggles (`Orientación neuronal`, `Bordes de la página`) + `Gestionar modelos` · `apps/mobile/src/lib/SettingsScreen.svelte`.
- **Banners** — icon + text, four tones (info/warning/danger/success), never color-only · `apps/mobile/src/app.css` (`.banner*`).
- **Thumb zone** — sticky bottom primary action (56px) + centered hint · `apps/mobile/src/app.css`.
