package com.vitalregentimers;

/**
 * Works out how many server ticks passed without a game tick of their own.
 *
 * RuneLite posts at most one GameTick per client cycle. When server ticks queue up (the client is
 * loading or frozen, or the network delivers several ticks at once) they are processed together and
 * only count as one game tick. Server ticks follow a fixed 600 ms schedule, so the time since the
 * last game tick that was processed on time shows how many ticks really passed: a first estimate on
 * the late game tick itself, and an exact count once a game tick is processed on time again.
 *
 * A game tick that arrives late without the client being busy can also be server lag, where the
 * schedule itself moves. Such a window is only counted when the game ticks afterwards are back on the
 * old 600 ms schedule, and the caller decides whether to trust it (see {@link #isWindowAmbiguous()}).
 */
final class TickCompensator
{
	static final long TICK_NANOS = 600_000_000L;

	/**
	 * How far (in nanoseconds) a game tick may be off the old schedule to count as being on it.
	 */
	static final long PHASE_TOLERANCE_NANOS = 120_000_000L;

	/**
	 * Allowance for network jitter when estimating how many queued ticks have been processed.
	 */
	private static final long ESTIMATE_MARGIN_NANOS = 40_000_000L;

	/**
	 * Returned when ticks may have been missed but how many is unknown.
	 */
	static final int UNKNOWN = -1;

	/**
	 * Windows longer than this are not trusted.
	 */
	private static final int MAX_MISSED_TICKS = 500;

	/**
	 * Game ticks on time but off the old schedule after which the schedule is taken to have moved.
	 */
	private static final int MAX_OFF_SCHEDULE_TICKS = 3;

	enum Timing
	{
		/**
		 * Processed on time.
		 */
		NORMAL,
		/**
		 * Processed late because the client was busy (loading, freeze): may include several server ticks.
		 */
		LATE,
		/**
		 * Arrived late without the client being busy (network or server): may include several
		 * server ticks, or the server schedule moved.
		 */
		UNRELIABLE,
		/**
		 * Arrived right after the previous game tick: part of a burst of queued ticks, so its timing
		 * says nothing about the schedule.
		 */
		BURST
	}

	/**
	 * Time of the last game tick that was processed on time, or -1, and the time its packets were processed.
	 */
	private long anchorNanos = -1;
	private long anchorProcessedNanos;

	/**
	 * Game ticks counted since the anchor.
	 */
	private int ticksSinceAnchor;

	/**
	 * Whether a late game tick happened since the anchor.
	 */
	private boolean windowOpen;

	/**
	 * Game ticks on time but off the old schedule in the open window.
	 */
	private int offScheduleTicks;

	/**
	 * Whether the open (or just closed) window includes a late game tick the client was not busy for.
	 */
	private boolean windowAmbiguous;

	/**
	 * Length in ticks of the last closed window, and whether its result is uncertain.
	 */
	private int lastWindowTicks;
	private boolean lastWindowUncertain;

	void reset()
	{
		anchorNanos = -1;
		ticksSinceAnchor = 0;
		offScheduleTicks = 0;
		windowOpen = false;
		windowAmbiguous = false;
	}

	boolean isWindowOpen()
	{
		return windowOpen;
	}

	/**
	 * @return whether the current window (or the one closed by the last game tick) had game ticks
	 * arriving late without the client being busy: its missed ticks were missed if the delay was the
	 * network, but not if the server lagged and then caught up with its schedule
	 */
	boolean isWindowAmbiguous()
	{
		return windowAmbiguous;
	}

	int getLastWindowTicks()
	{
		return lastWindowTicks;
	}

	boolean isLastWindowUncertain()
	{
		return lastWindowUncertain;
	}

	/**
	 * @param nowNanos time of this game tick
	 * @param processedNanos time the client last processed packets. RuneLite posts the GameTick at the
	 * start of a client cycle, for the packets processed in the previous one.
	 * @return the number of server ticks missed so far in the current window: a first estimate while
	 * game ticks are late, and the final count on the game tick on time that closes the window
	 * ({@link #UNKNOWN} if it can not be trusted). 0 outside windows.
	 */
	int onGameTick(long nowNanos, long processedNanos, Timing timing)
	{
		if (timing == Timing.BURST)
		{
			if (!windowOpen)
			{
				timing = Timing.NORMAL;
			}
			else
			{
				ticksSinceAnchor++;
				return windowAmbiguous ? 0 : estimateMissed(processedNanos);
			}
		}

		if (timing != Timing.NORMAL)
		{
			if (anchorNanos < 0)
			{
				return 0;
			}
			if (!windowOpen)
			{
				windowAmbiguous = false;
				offScheduleTicks = 0;
			}
			windowOpen = true;
			windowAmbiguous |= timing == Timing.UNRELIABLE;
			ticksSinceAnchor++;
			// Late without the client being busy: the server may not have sent the ticks yet
			return windowAmbiguous ? 0 : estimateMissed(processedNanos);
		}

		int missed = 0;
		if (windowOpen)
		{
			ticksSinceAnchor++;
			final double exact = (double) (nowNanos - anchorNanos) / TICK_NANOS;
			final long elapsed = Math.round(exact);
			final boolean onSchedule = Math.abs(exact - elapsed) * TICK_NANOS <= PHASE_TOLERANCE_NANOS;
			final long extra = elapsed - ticksSinceAnchor;

			if (!onSchedule && ++offScheduleTicks < MAX_OFF_SCHEDULE_TICKS)
			{
				// Still catching up (queued ticks processed one cycle apart): wait for a game tick back on schedule
				return windowAmbiguous ? 0 : (int) Math.max(0, Math.min(MAX_MISSED_TICKS, extra));
			}

			lastWindowTicks = (int) Math.min(Integer.MAX_VALUE, elapsed);
			lastWindowUncertain = false;

			if (extra > MAX_MISSED_TICKS)
			{
				missed = UNKNOWN;
			}
			else if (onSchedule)
			{
				missed = (int) Math.max(0, extra);
			}
			else if (windowAmbiguous)
			{
				// The schedule moved: server lag, during which no ticks were missed
				missed = 0;
			}
			else
			{
				// The client was busy, but the schedule moved too: best guess
				missed = (int) Math.max(0, extra);
				lastWindowUncertain = true;
			}
		}
		else
		{
			windowAmbiguous = false;
		}

		anchorNanos = nowNanos;
		anchorProcessedNanos = processedNanos;
		ticksSinceAnchor = 0;
		offScheduleTicks = 0;
		windowOpen = false;
		return missed;
	}

	/**
	 * @return server ticks that queued up while the client was busy and have been processed by the
	 * time the client last processed packets, minus the game ticks counted for them
	 */
	private int estimateMissed(long processedNanos)
	{
		final long sent = Math.max(0, processedNanos - anchorProcessedNanos + ESTIMATE_MARGIN_NANOS) / TICK_NANOS;
		return (int) Math.max(0, Math.min(MAX_MISSED_TICKS, sent - ticksSinceAnchor));
	}
}
