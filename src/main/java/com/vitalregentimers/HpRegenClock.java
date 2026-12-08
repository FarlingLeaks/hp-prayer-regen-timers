package com.vitalregentimers;

/**
 * Model of the game's hitpoints timer.
 *
 * The game runs one hitpoints timer per player. Every time it fires, hitpoints regenerate (or decay,
 * when overhealed). It fires every 100 ticks, or every 50 ticks with Rapid Heal or the Hitpoints cape
 * perk, and toggling Rapid Heal restarts it.
 *
 * Only counting game ticks drifts over time: the client sometimes processes several server ticks at
 * once and those only count as one game tick. So the clock also uses what actually happens to the
 * player's hitpoints. A regeneration (or decay) the caller saw on a tick (see {@link Evidence}) is
 * compared with the prediction:
 * <ul>
 * <li>On the predicted tick: the timing is confirmed.</li>
 * <li>While the timing is a pure guess (plugin started mid-session, after dying): the timer is moved onto it.</li>
 * <li>Shortly after a predicted regeneration that verifiably did not happen, or a few ticks after one
 * that could not be checked: the clock was early, so the timer is moved onto it.</li>
 * <li>Anywhere else, including a few ticks before the predicted tick: it is remembered, and only used
 * once the predicted regeneration turns out not to happen (or can not be checked, when it was just a
 * few ticks before it), or a second regeneration exactly one cycle later agrees with it while the
 * current timing has not been confirmed for a while. A single unexpected heal (food at one below
 * max, a small heal from a weapon) can therefore not move a correct timer.</li>
 * </ul>
 * After a Rapid Heal restart, the delay to the first regeneration is measured, so the restart timing
 * corrects itself if the game ever differs from the assumed timing.
 */
final class HpRegenClock
{
	/**
	 * What was seen of the player's hitpoints during one game tick.
	 */
	enum Evidence
	{
		/**
		 * A natural regeneration (or overheal decay) happened this tick.
		 */
		REGEN,
		/**
		 * Hitpoints were not full and did not change this tick, so the timer did not fire.
		 */
		NO_REGEN,
		/**
		 * Nothing can be concluded from this tick.
		 */
		UNKNOWN
	}

	/**
	 * How many ticks a regeneration may be away from the predicted one to be treated as drift.
	 */
	static final int NEAR_TICKS = 5;

	/**
	 * Smaller window for a regeneration right after the predicted one, used while the regeneration
	 * one cycle earlier was seen exactly where predicted.
	 */
	static final int NEAR_TICKS_CONFIRMED = 2;

	/**
	 * Returned by {@link #consumeShift()} when there is nothing to report or the shift is unknown.
	 */
	static final int NO_SHIFT = Integer.MIN_VALUE;

	/**
	 * Unconfirmed observations are forgotten after this many cycles.
	 */
	private static final int PENDING_CYCLES = 3;

	private static final long NONE = Long.MIN_VALUE;

	/**
	 * Index of the current tick, including ticks that were skipped.
	 */
	private long tick;

	/**
	 * Ticks until the timer fires next.
	 */
	private int ticksUntilRegen = 1;

	/**
	 * Whether the timer fired on the current tick (shown as 0).
	 */
	private boolean regenThisTick;

	/**
	 * Whether the timing is believed to be right.
	 */
	private boolean synced;

	/**
	 * Whether the timing is a pure guess (plugin started mid-session, or the timer may have been restarted
	 * by something unknown): the first regeneration seen is then used directly.
	 */
	private boolean guess;

	/**
	 * Last tick the model fired, and whether a regeneration was actually seen then.
	 */
	private long lastFireTick = NONE;
	private boolean lastFireConfirmed;

	/**
	 * Last tick a regeneration was seen where the model expected it.
	 */
	private long lastConfirmedTick = NONE;

	/**
	 * A regeneration seen away from the predicted tick, waiting for confirmation.
	 */
	private long pendingTick = NONE;
	private int pendingCycle;

	/**
	 * Extra ticks the game's timer takes after a restart (Rapid Heal toggle) compared to the assumed
	 * timing. Starts at 0 (same as RuneLite's Regeneration Meter) and is learned from the first
	 * regeneration seen after a restart, once two restarts in a row agree.
	 */
	private int restartOffset;
	private int lastRestartMeasurement = Integer.MIN_VALUE;

	/**
	 * Tick of the last restart whose first regeneration has not been seen yet, and its cycle.
	 */
	private long restartTick = NONE;
	private int restartCycle;

	/**
	 * Tick a predicted regeneration verifiably did not happen, with nothing seen before it.
	 */
	private long missedFireTick = NONE;

	/**
	 * How many ticks the timing moved at the last sync (positive: the clock was late), for the caller to learn from.
	 */
	private int shift = NO_SHIFT;

	/**
	 * Starts counting from scratch.
	 *
	 * @param ticksUntilRegen ticks until the timer is expected to fire
	 * @param synced whether this timing is known to be right
	 */
	void restart(int ticksUntilRegen, boolean synced)
	{
		this.ticksUntilRegen = Math.max(1, ticksUntilRegen);
		this.synced = synced;
		guess = false;
		regenThisTick = false;
		lastFireTick = NONE;
		lastConfirmedTick = NONE;
		pendingTick = NONE;
		restartTick = NONE;
		missedFireTick = NONE;
		shift = NO_SHIFT;
	}

	/**
	 * The game restarted the timer at the start of the coming tick (Rapid Heal toggled).
	 */
	void gameRestart(int cycle)
	{
		restart(cycle + restartOffset, true);
		restartTick = tick + 1;
		restartCycle = cycle;
	}

	/**
	 * Marks the timing as uncertain (something may have moved the game's timer), so two regenerations
	 * a cycle apart are enough to move the timer.
	 */
	void desync()
	{
		synced = false;
		lastConfirmedTick = NONE;
	}

	/**
	 * Marks the timing as a pure guess, so the first regeneration seen is used directly.
	 */
	void forget()
	{
		desync();
		guess = true;
	}

	/**
	 * Advances over ticks that could not be observed (processed together with another tick).
	 */
	void skip(int ticks, int cycle)
	{
		// The first regeneration after a restart can no longer be timed exactly
		restartTick = NONE;
		for (int i = 0; i < ticks; i++)
		{
			tick++;
			if (--ticksUntilRegen <= 0)
			{
				ticksUntilRegen = cycle;
				lastFireTick = tick;
				lastFireConfirmed = false;
			}
		}
		regenThisTick = false;
	}


	/**
	 * Advances one game tick.
	 *
	 * @param cycle current timer interval in ticks
	 * @param evidence what was seen of the player's hitpoints this tick
	 */
	void tick(int cycle, Evidence evidence)
	{
		tick++;
		final boolean predicted = --ticksUntilRegen <= 0;
		if (predicted)
		{
			ticksUntilRegen = cycle;
			lastFireTick = tick;
			lastFireConfirmed = false;
		}
		regenThisTick = predicted;

		if (pendingTick != NONE && (pendingCycle != cycle || tick - pendingTick > (long) PENDING_CYCLES * cycle))
		{
			pendingTick = NONE;
		}

		if (restartTick != NONE && (restartCycle != cycle || tick - restartTick > 2L * cycle))
		{
			restartTick = NONE;
		}

		switch (evidence)
		{
			case REGEN:
				if (predicted)
				{
					// Seen where expected
					lastFireConfirmed = true;
					lastConfirmedTick = tick;
					synced = true;
					guess = false;
					pendingTick = NONE;
					shift = 0;
					measureRestart(tick);
				}
				else if (guess)
				{
					syncHere(cycle, NO_SHIFT);
				}
				else if (missedFireTick != NONE && tick - missedFireTick < cycle / 2)
				{
					// The predicted regeneration did not happen a little earlier: this is the real one
					syncHere(cycle, (int) (missedFireTick - tick));
				}
				else if (isRightAfterUncheckedFire(cycle))
				{
					// The clock fired a few ticks too early
					syncHere(cycle, (int) (lastFireTick - tick));
				}
				else if (pendingTick != NONE && (tick - pendingTick) % cycle == 0
					&& (lastConfirmedTick == NONE || tick - lastConfirmedTick > 2L * cycle + NEAR_TICKS))
				{
					// Two regenerations exactly a cycle apart, while the current timing has not been
					// confirmed for a while (otherwise wait for the predicted regeneration to fail first)
					final int late = ticksUntilRegen % cycle;
					syncHere(cycle, late > cycle / 2 ? late - cycle : late);
				}
				else
				{
					// Wait for the predicted tick (or a second regeneration) before trusting it
					pendingTick = tick;
					pendingCycle = cycle;
				}
				break;
			case NO_REGEN:
				if (predicted)
				{
					// The timer did not fire when expected, so the timing is wrong
					regenThisTick = false;
					lastFireTick = NONE;
					if (pendingTick != NONE && (tick - pendingTick) % cycle != 0)
					{
						// Follow the regeneration that was seen earlier instead
						adoptPending(cycle);
					}
					else
					{
						synced = false;
						pendingTick = NONE;
						missedFireTick = tick;
					}
				}
				break;
			default:
				if (predicted && pendingTick != NONE && tick - pendingTick <= NEAR_TICKS)
				{
					// The predicted tick can not be checked, but a regeneration was seen just before it
					regenThisTick = false;
					lastFireTick = NONE;
					adoptPending(cycle);
				}
				break;
		}
	}

	/**
	 * @return whether the current regeneration came a few ticks after a predicted regeneration that could not be checked
	 */
	private boolean isRightAfterUncheckedFire(int cycle)
	{
		if (lastFireTick == NONE || lastFireConfirmed)
		{
			return false;
		}
		final boolean recentlyConfirmed = lastConfirmedTick != NONE && tick - lastConfirmedTick <= cycle + NEAR_TICKS;
		return tick - lastFireTick <= (recentlyConfirmed ? NEAR_TICKS_CONFIRMED : NEAR_TICKS);
	}

	/**
	 * Moves the timer onto the regeneration that is pending.
	 */
	private void adoptPending(int cycle)
	{
		final int since = (int) ((tick - pendingTick) % cycle);
		ticksUntilRegen = cycle - since;
		synced = true;
		guess = false;
		lastFireTick = tick - since;
		lastFireConfirmed = true;
		lastConfirmedTick = lastFireTick;
		shift = since;
		measureRestart(pendingTick);
		pendingTick = NONE;
		missedFireTick = NONE;
	}

	/**
	 * Learns how long the timer really takes after a restart from the first regeneration after it.
	 *
	 * @param regenTick tick the regeneration was seen on
	 */
	private void measureRestart(long regenTick)
	{
		if (restartTick == NONE)
		{
			return;
		}

		// With no offset the first regeneration comes cycle - 1 ticks after the restart tick
		final long measured = regenTick - restartTick - (restartCycle - 1);
		restartTick = NONE;
		if (Math.abs(measured) > 2)
		{
			// Too far off to be about the restart timing
			return;
		}

		if (measured == lastRestartMeasurement)
		{
			restartOffset = (int) measured;
		}
		lastRestartMeasurement = (int) measured;
	}

	private void syncHere(int cycle, int shift)
	{
		ticksUntilRegen = cycle;
		regenThisTick = true;
		synced = true;
		guess = false;
		lastFireTick = tick;
		lastFireConfirmed = true;
		lastConfirmedTick = tick;
		pendingTick = NONE;
		missedFireTick = NONE;
		this.shift = shift;
		measureRestart(tick);
	}

	/**
	 * @return how many ticks the timing moved at the last sync since the previous call (positive: the clock
	 * was late, 0: confirmed), or {@link #NO_SHIFT}
	 */
	int consumeShift()
	{
		final int s = shift;
		shift = NO_SHIFT;
		return s;
	}

	/**
	 * @return ticks until the next regeneration, 0 on the tick it happens
	 */
	int getTicksRemaining()
	{
		return regenThisTick ? 0 : ticksUntilRegen;
	}

	/**
	 * @param extraTicks ticks that (probably) passed but have not been counted yet
	 * @return ticks until the next regeneration if those ticks had been counted, 0 on the tick it happens
	 */
	int getTicksRemaining(int extraTicks, int cycle)
	{
		if (extraTicks <= 0)
		{
			return getTicksRemaining();
		}
		final long left = (long) ticksUntilRegen - extraTicks;
		return left >= 1 ? (int) left : (int) Math.floorMod(left, (long) cycle);
	}

	boolean isSynced()
	{
		return synced;
	}
}
