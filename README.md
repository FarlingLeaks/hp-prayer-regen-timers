# HP & Prayer Regen Timers

Tick countdowns for your hitpoints and prayer regeneration.

![Hitpoints regen timer on the hitpoints orb](screenshot.png)

*Hitpoints regen timer (in ticks) placed on the hitpoints orb with Transparent Infobox.*

## Hitpoints Regen Timer
- Counts down to your next hitpoint: 100 ticks, or 50 ticks with Rapid Heal, the Hitpoints cape or the max cape. The regen bracelet is supported too.
- Toggling Rapid Heal resets the timer (same timing as RuneLite's Regeneration Meter).
- Stays in sync: it corrects itself every time it sees your hitpoints regenerate (also on ticks where you take damage), and counts the ticks the client skips while loading (for example between Theatre of Blood rooms), freezing or lagging. A single unexpected heal can't throw it off.
- When overhealed it counts down to the next 1 HP decay instead, in a separate color. Useful for flicking Rapid Heal to keep overheal.
- Can keep showing at full HP (on by default).
- Optional: only show the timer while Rapid Heal is active.

## Prayer Regen Timer
- Prayer doesn't regenerate on its own, so this only shows while a Prayer regeneration potion or a Chambers of Xeric Prayer enhance is active.
- Prayer regeneration potion: counts down the 12 tick restore cycle and resyncs every time the potion restores a point.
- Prayer enhance (Chambers of Xeric): counts down to the next restored point. The interval depends on your Prayer level.

## Display
- Normal infobox with the HP orb / Prayer regeneration potion icon, or
- **Transparent Infobox**: only the number. Hold Alt and drag it onto the orb.
- Transparent Infobox text can use its own font (family, size, bold, italic) and outline, shadow or no outline.
- Ticks, Seconds or Decimals, and a configurable color for each timer.

## Credits
- **[Special Attack Timers](https://github.com/AnuVen/special-attack-timers)** by AnuVen (BSD 2-Clause): this plugin is based on its infobox/transparent overlay design, display formats and config layout.
- **Regeneration Meter** from [RuneLite](https://github.com/runelite/runelite) (BSD 2-Clause): the hitpoints regen timing (100/50 ticks, Rapid Heal reset and the login/hop offset) follows this core plugin.
- **[Prayer Regeneration Helper](https://github.com/Supalosa/prayer-regeneration-timer)** by Supalosa (BSD 2-Clause): the prayer timer resyncs on the Prayer regeneration potion varbit using the same approach.
- **[Cox Additions](https://github.com/MoreBuchus/buchus-plugins)** by Buchus (BSD 2-Clause): the Prayer enhance restore interval and countdown use the same formula as its "Regen Cycle" Prayer enhance timer.
