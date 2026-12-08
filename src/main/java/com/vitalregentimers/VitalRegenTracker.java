package com.vitalregentimers;

import java.util.function.LongSupplier;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Actor;
import net.runelite.api.Client;
import net.runelite.api.EquipmentInventorySlot;
import net.runelite.api.GameState;
import net.runelite.api.Hitsplat;
import net.runelite.api.HitsplatID;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.Prayer;
import net.runelite.api.Skill;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.PostClientTick;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.gameval.ItemID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.eventbus.Subscribe;

/**
 * Tracks the hitpoints regeneration timer and the Prayer regeneration potion timer,
 * so they can be shown as a tick countdown.
 *
 * Hitpoints:
 * - Regenerates (or, when overhealed, decays) every 100 ticks (60 seconds).
 * - Rapid Heal, the Hitpoints cape and the max cape halve the interval to 50 ticks (they do not stack).
 * - Toggling Rapid Heal restarts the timer.
 * - The regen bracelet heals 2 hitpoints per regeneration instead of 1.
 * - The timer resyncs on the regenerations it sees and corrects for ticks the client processed
 *   together (loading, freezes), see {@link HpRegenClock} and {@link TickCompensator}.
 * The base timing (intervals, Rapid Heal restart and login offset) follows RuneLite's Regeneration Meter.
 *
 * Prayer:
 * - Prayer does not regenerate on its own. While a Prayer regeneration potion is active,
 *   1 prayer point is restored every 12 ticks (7.2 seconds).
 * - The timer resyncs every time the game updates the potion varbit (once per restored point),
 *   the same approach used by the Prayer Regeneration Helper plugin.
 * - Chambers of Xeric Prayer enhance restores 1 point every floor(500 / (floor(prayer level / 2) + 31))
 *   ticks. Its varbit holds the remaining cycles, so the time left is cycles * rate and the time to
 *   the next point is that modulo the rate. Timing taken from the Cox Additions plugin
 *   (https://github.com/MoreBuchus/buchus-plugins, BSD 2-Clause License).
 */
@Singleton
public class VitalRegenTracker
{
	/**
	 * Hitpoints regenerate 1 HP every 100 game ticks (60 seconds).
	 */
	public static final int HP_REGEN_TICKS = 100;

	/**
	 * Rapid Heal (or the Hitpoints cape perk) halves the hitpoints regeneration interval.
	 */
	public static final int RAPID_HEAL_REGEN_TICKS = HP_REGEN_TICKS / 2;

	/**
	 * A Prayer regeneration potion restores 1 prayer point every 12 game ticks.
	 */
	public static final int PRAYER_REGEN_POTION_TICKS = 12;

	/**
	 * After logging in or hopping the first regeneration comes this many ticks later than a full
	 * cycle, matching RuneLite's Regeneration Meter.
	 */
	private static final int LOGIN_OFFSET_TICKS = 2;

	/**
	 * A gap this long between client cycles means the client was frozen.
	 */
	private static final long FREEZE_NANOS = 400_000_000L;

	/**
	 * A game tick arriving this long after the previous one may contain more than one server tick.
	 */
	private static final long LONG_TICK_NANOS = 900_000_000L;

	/**
	 * A game tick arriving this soon after the previous one is part of a burst of queued ticks.
	 */
	private static final long BURST_TICK_NANOS = 250_000_000L;

	/**
	 * Tick windows longer than this are compensated, but the timing is no longer trusted.
	 */
	private static final int LONG_WINDOW_TICKS = 50;

	/**
	 * How strongly past late game ticks count when choosing between network delay and server lag.
	 */
	private static final int LATE_TICK_SCORE_LIMIT = 3;

	/**
	 * Value used when no Prayer regeneration potion is active.
	 */
	private static final int NO_PRAYER_REGEN = -1;

	/**
	 * Value used for "no varbit update received this tick".
	 */
	private static final int NO_UPDATE = Integer.MIN_VALUE;

	private enum SessionStart
	{
		NONE,
		LOGIN,
		PLUGIN_START
	}

	private final Client client;

	private final HpRegenClock hpClock = new HpRegenClock();

	private final TickCompensator compensator = new TickCompensator();

	/**
	 * Time source, replaceable for tests.
	 */
	LongSupplier nanoTime = System::nanoTime;

	private SessionStart sessionStart = SessionStart.PLUGIN_START;

	/**
	 * Hitpoints at the previous game tick, -1 when unknown.
	 */
	private int lastHp = -1;
	private int lastRealHp = -1;

	/**
	 * Damage and heals shown on the player since the previous game tick, and whether a hitsplat was
	 * seen whose effect on hitpoints is unknown.
	 */
	private int damageOnPlayer;
	private int healOnPlayer;
	private boolean otherHitsplatOnPlayer;

	/**
	 * Things seen since the previous game tick that make hitpoint changes on this tick inconclusive.
	 */
	private boolean playerHitsplatOnOther;
	private boolean itemsChanged;

	/**
	 * Equipment that changes the hitpoints regeneration.
	 */
	private boolean equipmentKnown;
	private boolean hpCapePerk;
	private boolean regenBracelet;

	/**
	 * Timer updates from varbits received since the previous game tick, applied on the game tick.
	 */
	private boolean rapidHealToggled;
	private int prayerPotionUpdate = NO_UPDATE;
	private int prayerEnhanceUpdate = NO_UPDATE;

	/**
	 * Timer updates that were applied on a game tick that may have contained several server ticks.
	 */
	private boolean hpRestartInWindow;
	private boolean prayerPotionUpdateInWindow;
	private boolean prayerEnhanceUpdateInWindow;

	/**
	 * Whether late game ticks that come back on schedule were network delay (> 0: count the missed
	 * ticks) or server lag (<= 0: do not), learned from the regenerations seen afterwards.
	 */
	private int lateTickScore;

	/**
	 * First estimate of the ticks missed in the window that is still open, only used for display.
	 */
	private int provisionalMissed;

	/**
	 * Ticks reported missed by the last such window, waiting for a regeneration to show if they were
	 * (0 when nothing is waiting), and whether they were counted.
	 */
	private int lateTickCheckMissed;
	private boolean lateTickCheckApplied;

	/**
	 * Client cycle and game tick timing, used to notice ticks processed late.
	 */
	private long lastClientCycleNanos;
	private long maxClientCycleGapNanos;
	private long lastGameTickNanos;
	private boolean loadingSinceLastTick;

	/**
	 * Ticks left on the Chambers of Xeric Prayer enhance potion, counting down each game tick.
	 * -1 when no Prayer enhance is active.
	 */
	private int prayerEnhanceTicks = -1;

	/**
	 * Ticks until the next prayer point from a Prayer regeneration potion.
	 * Set to 12 whenever the potion varbit updates, then counts down each game tick.
	 */
	private int prayerTicksUntilRegen = NO_PRAYER_REGEN;

	@Inject
	public VitalRegenTracker(Client client)
	{
		this.client = client;
	}

	/**
	 * Resets all tracking state (plugin start).
	 */
	public void reset()
	{
		final GameState gameState = client.getGameState();
		sessionStart = gameState == GameState.LOGGED_IN || gameState == GameState.LOADING
			? SessionStart.PLUGIN_START : SessionStart.LOGIN;
		resetSession();
		equipmentKnown = false;
		hpCapePerk = false;
		regenBracelet = false;
		lastClientCycleNanos = 0;
		maxClientCycleGapNanos = 0;
		lastGameTickNanos = 0;
		hpClock.restart(HP_REGEN_TICKS, false);
	}

	private void resetSession()
	{
		compensator.reset();
		lastHp = -1;
		lastRealHp = -1;
		clearTickEvidence();
		rapidHealToggled = false;
		prayerPotionUpdate = NO_UPDATE;
		prayerEnhanceUpdate = NO_UPDATE;
		hpRestartInWindow = false;
		prayerPotionUpdateInWindow = false;
		prayerEnhanceUpdateInWindow = false;
		loadingSinceLastTick = false;
		lateTickCheckMissed = 0;
		provisionalMissed = 0;
		prayerTicksUntilRegen = NO_PRAYER_REGEN;
		prayerEnhanceTicks = -1;
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		switch (event.getGameState())
		{
			case HOPPING:
			case LOGIN_SCREEN:
				// Logging out restarts the game's hitpoints timer
				sessionStart = SessionStart.LOGIN;
				resetSession();
				equipmentKnown = false;
				break;
			default:
				// Loading, connection lost or back to logged in: server ticks may have queued up
				loadingSinceLastTick = true;
				break;
		}
	}

	@Subscribe
	public void onPostClientTick(PostClientTick event)
	{
		final long now = nanoTime.getAsLong();
		if (lastClientCycleNanos != 0)
		{
			maxClientCycleGapNanos = Math.max(maxClientCycleGapNanos, now - lastClientCycleNanos);
		}
		lastClientCycleNanos = now;
	}

	@Subscribe
	public void onVarbitChanged(VarbitChanged event)
	{
		// Applied on the game tick, after any ticks that were processed late are accounted for
		if (event.getVarbitId() == VarbitID.PRAYER_RAPIDHEAL)
		{
			// Toggling Rapid Heal restarts the hitpoints timer
			rapidHealToggled = true;
		}
		else if (event.getVarbitId() == VarbitID.PRAYER_REGENERATION_POTION_TIMER)
		{
			// The game updates this varbit every time the potion restores a prayer point,
			// so every change > 0 marks the start of a new 12 tick cycle.
			// Same approach as the "Prayer Regeneration Helper" plugin.
			prayerPotionUpdate = event.getValue();
		}
		else if (event.getVarbitId() == VarbitID.RAIDS_PRAYERENHANCE_TIMER)
		{
			// The varbit holds the remaining Prayer enhance cycles and changes every time a point is
			// restored, so the countdown resyncs on every change (same as the Cox Additions plugin).
			prayerEnhanceUpdate = event.getValue();
		}
	}

	@Subscribe
	public void onHitsplatApplied(HitsplatApplied event)
	{
		final Actor actor = event.getActor();
		if (actor == null)
		{
			return;
		}
		if (actor == client.getLocalPlayer())
		{
			addHitsplatOnPlayer(event.getHitsplat());
		}
		else if (event.getHitsplat() != null && event.getHitsplat().isMine())
		{
			// Some weapons and spells heal the player when they hit
			playerHitsplatOnOther = true;
		}
	}

	@Subscribe
	public void onItemContainerChanged(ItemContainerChanged event)
	{
		if (event.getContainerId() == InventoryID.INV)
		{
			// Food and potions
			itemsChanged = true;
		}
		else if (event.getContainerId() == InventoryID.WORN)
		{
			itemsChanged = true;
			updateEquipment(event.getItemContainer());
		}
	}

	@Subscribe
	public void onGameTick(GameTick event)
	{
		final long now = nanoTime.getAsLong();
		// The client was frozen at some point since the previous game tick (including right before this one)
		final long cycleGap = lastClientCycleNanos != 0
			? Math.max(maxClientCycleGapNanos, now - lastClientCycleNanos) : 0;
		final boolean frozen = cycleGap > FREEZE_NANOS;
		final boolean late = loadingSinceLastTick || frozen || client.getGameState() != GameState.LOGGED_IN;
		final boolean longGap = lastGameTickNanos != 0 && now - lastGameTickNanos > LONG_TICK_NANOS;
		final boolean burst = lastGameTickNanos != 0 && now - lastGameTickNanos < BURST_TICK_NANOS;
		lastGameTickNanos = now;
		loadingSinceLastTick = false;
		maxClientCycleGapNanos = 0;

		if (!equipmentKnown)
		{
			updateEquipment(client.getItemContainer(InventoryID.WORN));
		}

		if (sessionStart != SessionStart.NONE)
		{
			// The hitpoints timer starts when logging in. When the plugin starts mid-session the
			// timing is unknown until the first regeneration is seen.
			if (sessionStart == SessionStart.LOGIN)
			{
				hpClock.restart(getHpRegenCycleTicks() + LOGIN_OFFSET_TICKS, false);
			}
			else
			{
				hpClock.restart(getHpRegenCycleTicks(), false);
				hpClock.forget();
			}
			sessionStart = SessionStart.NONE;
			rapidHealToggled = false;
		}

		// 1. Server ticks that were processed together with an earlier game tick
		final boolean windowWasOpen = compensator.isWindowOpen();
		final int missed = compensator.onGameTick(now, lastClientCycleNanos != 0 ? lastClientCycleNanos : now,
			late ? TickCompensator.Timing.LATE
				: longGap ? TickCompensator.Timing.UNRELIABLE
				: burst ? TickCompensator.Timing.BURST
				: TickCompensator.Timing.NORMAL);
		final boolean inWindow = compensator.isWindowOpen();
		if (inWindow)
		{
			// Until a game tick arrives on time again, show the first estimate
			provisionalMissed = missed;
		}
		else
		{
			provisionalMissed = 0;
			if (windowWasOpen)
			{
				applyMissedTicks(missed);
			}
		}

		// 2. Timer updates the game sent this tick
		final boolean hpRestarted = rapidHealToggled;
		if (rapidHealToggled)
		{
			hpClock.gameRestart(getHpRegenCycleTicks());
			hpRestartInWindow |= inWindow;
			rapidHealToggled = false;
		}
		if (prayerPotionUpdate != NO_UPDATE)
		{
			prayerTicksUntilRegen = prayerPotionUpdate > 0 ? PRAYER_REGEN_POTION_TICKS : NO_PRAYER_REGEN;
			prayerPotionUpdateInWindow |= inWindow;
			prayerPotionUpdate = NO_UPDATE;
		}
		if (prayerEnhanceUpdate != NO_UPDATE)
		{
			prayerEnhanceTicks = prayerEnhanceUpdate > 0 ? prayerEnhanceUpdate * getPrayerEnhanceRate() : -1;
			prayerEnhanceUpdateInWindow |= inWindow;
			prayerEnhanceUpdate = NO_UPDATE;
		}

		// 3. Advance this tick. Hitpoint changes are only used on game ticks that are known to be a single
		// server tick, counted in the right place (no window waiting for missed ticks to be counted).
		final HpRegenClock.Evidence evidence = readHpEvidence(!late && !longGap && !burst && !inWindow && !hpRestarted);
		hpClock.tick(getHpRegenCycleTicks(), evidence);
		checkLateTickWindow(hpRestarted);

		if (prayerTicksUntilRegen >= 0)
		{
			prayerTicksUntilRegen--;
		}

		if (prayerEnhanceTicks >= 0)
		{
			prayerEnhanceTicks--;
		}

		clearTickEvidence();
	}

	private void clearTickEvidence()
	{
		damageOnPlayer = 0;
		healOnPlayer = 0;
		otherHitsplatOnPlayer = false;
		playerHitsplatOnOther = false;
		itemsChanged = false;
	}

	private void addHitsplatOnPlayer(Hitsplat hitsplat)
	{
		if (hitsplat == null)
		{
			otherHitsplatOnPlayer = true;
			return;
		}

		switch (hitsplat.getHitsplatType())
		{
			case HitsplatID.BLOCK_ME:
			case HitsplatID.BLOCK_OTHER:
			case HitsplatID.DAMAGE_ME:
			case HitsplatID.DAMAGE_OTHER:
			case HitsplatID.DAMAGE_ME_CYAN:
			case HitsplatID.DAMAGE_OTHER_CYAN:
			case HitsplatID.DAMAGE_ME_ORANGE:
			case HitsplatID.DAMAGE_OTHER_ORANGE:
			case HitsplatID.DAMAGE_ME_YELLOW:
			case HitsplatID.DAMAGE_OTHER_YELLOW:
			case HitsplatID.DAMAGE_ME_WHITE:
			case HitsplatID.DAMAGE_OTHER_WHITE:
			case HitsplatID.DAMAGE_MAX_ME:
			case HitsplatID.DAMAGE_MAX_ME_CYAN:
			case HitsplatID.DAMAGE_MAX_ME_ORANGE:
			case HitsplatID.DAMAGE_MAX_ME_YELLOW:
			case HitsplatID.DAMAGE_MAX_ME_WHITE:
			case HitsplatID.DAMAGE_ME_POISE:
			case HitsplatID.DAMAGE_OTHER_POISE:
			case HitsplatID.DAMAGE_MAX_ME_POISE:
			case HitsplatID.POISON:
			case HitsplatID.VENOM:
				damageOnPlayer += hitsplat.getAmount();
				break;
			case HitsplatID.HEAL:
				healOnPlayer += hitsplat.getAmount();
				break;
			default:
				// Not known to change hitpoints by its amount
				otherHitsplatOnPlayer = true;
				break;
		}
	}

	/**
	 * Learns from the first regeneration after an ambiguous window whether such windows missed ticks.
	 */
	private void checkLateTickWindow(boolean hpRestarted)
	{
		final int shift = hpClock.consumeShift();
		if (lateTickCheckMissed <= 0)
		{
			return;
		}

		if (hpRestarted)
		{
			// The timer restarted before a regeneration could show anything
			lateTickCheckMissed = 0;
			return;
		}

		if (shift == HpRegenClock.NO_SHIFT)
		{
			return;
		}

		// shift > 0: the clock was late by that many ticks, < 0: early, 0: on time
		final int m = lateTickCheckMissed;
		final int ifCompensated = lateTickCheckApplied ? shift : shift - m;
		if (ifCompensated == 0)
		{
			// Counting the missed ticks was (or would have been) right
			lateTickScore = Math.min(LATE_TICK_SCORE_LIMIT, lateTickScore + 1);
		}
		else if (ifCompensated == -m)
		{
			// No ticks were missed: the server lagged
			lateTickScore = Math.max(-LATE_TICK_SCORE_LIMIT, lateTickScore - 1);
		}
		lateTickCheckMissed = 0;
	}

	/**
	 * Accounts for server ticks that were processed together with an earlier game tick.
	 */
	private void applyMissedTicks(int missed)
	{
		if (missed == TickCompensator.UNKNOWN || compensator.isLastWindowUncertain())
		{
			hpClock.desync();
		}

		// Late game ticks without the client being busy: network delay (ticks were missed) and server lag
		// followed by catching up (no ticks missed) look the same. Use what the next regenerations showed
		// for earlier such windows, and remember this one to check it against the next regeneration.
		lateTickCheckMissed = 0;
		if (compensator.isWindowAmbiguous() && missed > 0)
		{
			lateTickCheckMissed = missed;
			lateTickCheckApplied = lateTickScore > 0;
			if (!lateTickCheckApplied)
			{
				missed = 0;
			}
		}

		if (missed > 0)
		{
			// A timer restart received among those ticks could have been on any of them
			if (hpRestartInWindow)
			{
				hpClock.desync();
			}
			else
			{
				hpClock.skip(missed, getHpRegenCycleTicks());
			}

			if (compensator.getLastWindowTicks() > LONG_WINDOW_TICKS)
			{
				hpClock.desync();
			}

			if (!prayerPotionUpdateInWindow && prayerTicksUntilRegen >= 0)
			{
				prayerTicksUntilRegen = Math.max(0, prayerTicksUntilRegen - missed);
			}

			if (!prayerEnhanceUpdateInWindow && prayerEnhanceTicks >= 0)
			{
				prayerEnhanceTicks = Math.max(0, prayerEnhanceTicks - missed);
			}
		}

		hpRestartInWindow = false;
		prayerPotionUpdateInWindow = false;
		prayerEnhanceUpdateInWindow = false;
	}

	/**
	 * Looks at how the player's hitpoints changed since the previous game tick.
	 *
	 * @param usable false when this tick can not be used (it may contain several server ticks,
	 * or the timer was just restarted)
	 */
	private HpRegenClock.Evidence readHpEvidence(boolean usable)
	{
		final int hp = client.getBoostedSkillLevel(Skill.HITPOINTS);
		final int real = client.getRealSkillLevel(Skill.HITPOINTS);
		final int prevHp = lastHp;
		final int prevReal = lastRealHp;
		lastHp = hp;
		lastRealHp = real;

		if (hp <= 0 && prevHp > 0)
		{
			// Dying may restart the timer
			hpClock.forget();
		}

		if (!usable || prevHp <= 0 || hp <= 0 || real != prevReal
			|| otherHitsplatOnPlayer || playerHitsplatOnOther || itemsChanged)
		{
			return HpRegenClock.Evidence.UNKNOWN;
		}

		final int change = hp - prevHp;
		final int regenAmount = regenBracelet ? 2 : 1;

		if (damageOnPlayer == 0 && healOnPlayer == 0 && prevHp < real)
		{
			// Only the timer can have changed hitpoints
			return classify(change, Math.min(regenAmount, real - prevHp));
		}

		// Damage and heals shown by hitsplats happen in the same tick as the timer, in an unknown order.
		// Only conclude something when the order can not matter: no hitpoint cap or death in any order.
		final int lowest = prevHp - damageOnPlayer;
		final int highest = prevHp + healOnPlayer;
		final int changeWithoutTimer = healOnPlayer - damageOnPlayer;
		if (lowest < 1)
		{
			return HpRegenClock.Evidence.UNKNOWN;
		}

		if (highest + regenAmount <= real)
		{
			// Below max in every order: the timer regenerates
			return classify(change - changeWithoutTimer, regenAmount);
		}

		if (lowest > real)
		{
			// Overhealed in every order: the timer decays 1 hitpoint
			return classify(change - changeWithoutTimer, -1);
		}

		// At (or around) full hitpoints the timer firing can not be seen
		return HpRegenClock.Evidence.UNKNOWN;
	}

	/**
	 * @param timerChange hitpoint change not explained by damage or heals
	 * @param regenChange hitpoint change when the timer fires
	 */
	private static HpRegenClock.Evidence classify(int timerChange, int regenChange)
	{
		if (timerChange == regenChange)
		{
			return HpRegenClock.Evidence.REGEN;
		}
		return timerChange == 0 ? HpRegenClock.Evidence.NO_REGEN : HpRegenClock.Evidence.UNKNOWN;
	}

	private void updateEquipment(ItemContainer equipment)
	{
		if (equipment == null)
		{
			return;
		}

		final Item cape = equipment.getItem(EquipmentInventorySlot.CAPE.getSlotIdx());
		final Item hands = equipment.getItem(EquipmentInventorySlot.GLOVES.getSlotIdx());
		final boolean capePerk = cape != null && isHitpointsCapePerk(cape.getId());

		if (equipmentKnown && capePerk != hpCapePerk)
		{
			// Unknown if swapping the cape restarts the timer, so take the next regeneration seen
			hpClock.desync();
		}

		hpCapePerk = capePerk;
		regenBracelet = hands != null && hands.getId() == ItemID.JEWL_BRACELET_REGEN;
		equipmentKnown = true;
	}

	/**
	 * @return whether the cape has the Hitpoints cape perk (doubled regeneration). The max cape has all
	 * skillcape perks, but the max capes combined with other capes lose them.
	 */
	private static boolean isHitpointsCapePerk(int itemId)
	{
		switch (itemId)
		{
			case ItemID.SKILLCAPE_HITPOINTS:
			case ItemID.SKILLCAPE_HITPOINTS_TRIMMED:
			case ItemID.SKILLCAPE_MAX:
			case ItemID.SKILLCAPE_MAX_WORN:
				return true;
			default:
				return false;
		}
	}

	/**
	 * @return ticks between Prayer enhance restores for the current prayer level
	 */
	private int getPrayerEnhanceRate()
	{
		return 500 / (client.getRealSkillLevel(Skill.PRAYER) / 2 + 31);
	}

	/**
	 * @return current hitpoints regeneration interval in ticks (100, or 50 with Rapid Heal or the Hitpoints cape perk)
	 */
	public int getHpRegenCycleTicks()
	{
		return isRapidHealActive() || hpCapePerk ? RAPID_HEAL_REGEN_TICKS : HP_REGEN_TICKS;
	}

	/**
	 * @return game ticks until the next hitpoint regenerates (or decays when overhealed)
	 */
	public int getHpTicksRemaining()
	{
		if (hpRestartInWindow)
		{
			return hpClock.getTicksRemaining();
		}
		return hpClock.getTicksRemaining(provisionalMissed, getHpRegenCycleTicks());
	}

	/**
	 * @return whether the hitpoints timer is synced to a regeneration that was seen (or a known restart)
	 */
	public boolean isHpTimerSynced()
	{
		return hpClock.isSynced();
	}

	/**
	 * @return game ticks until the next prayer point is restored by a Prayer regeneration potion
	 */
	public int getPrayerTicksRemaining()
	{
		if (prayerTicksUntilRegen < 0 && isPrayerEnhanceActive())
		{
			// Counts rate -> 1, like the Cox Additions "Regen Cycle" timer
			return prayerEnhanceTicks % getPrayerEnhanceRate() + 1;
		}
		// Counts 12 -> 1 (like Prayer Regeneration Helper) instead of 11 -> 0
		return prayerTicksUntilRegen + 1;
	}

	/**
	 * @return true while the Rapid Heal prayer is active
	 */
	public boolean isRapidHealActive()
	{
		return client.isPrayerActive(Prayer.RAPID_HEAL);
	}

	/**
	 * @return true while a Prayer regeneration potion is active
	 */
	public boolean isPrayerRegenActive()
	{
		return prayerTicksUntilRegen >= 0 || isPrayerEnhanceActive();
	}

	/**
	 * @return true while a Chambers of Xeric Prayer enhance potion is active
	 */
	public boolean isPrayerEnhanceActive()
	{
		return prayerEnhanceTicks >= 0;
	}

	/**
	 * @return true if current hitpoints are above the real hitpoints level (overheal decays instead of regenerating)
	 */
	public boolean isOverhealed()
	{
		return client.getBoostedSkillLevel(Skill.HITPOINTS) > client.getRealSkillLevel(Skill.HITPOINTS);
	}

	/**
	 * @return true if hitpoints are exactly at the real level, meaning the timer has no visible effect
	 */
	public boolean isHpFull()
	{
		return client.getBoostedSkillLevel(Skill.HITPOINTS) == client.getRealSkillLevel(Skill.HITPOINTS);
	}

	/**
	 * Formats a tick count using the configured display format.
	 */
	public static String format(int ticks, VitalRegenTimersConfig.DisplayFormat format)
	{
		switch (format)
		{
			case SECONDS:
				return String.valueOf((int) Math.ceil(ticks * 0.6));
			case DECIMALS:
				return String.format("%.1fs", ticks * 0.6);
			case TICKS:
			default:
				return String.valueOf(ticks);
		}
	}
}
