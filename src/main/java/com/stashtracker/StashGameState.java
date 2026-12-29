package com.stashtracker;

import java.util.EnumSet;
import java.util.Set;
import net.runelite.api.Client;
import net.runelite.api.ScriptID;
import net.runelite.api.events.ScriptPreFired;
import net.runelite.api.gameval.InterfaceID;

/**
 * Asks the game itself which STASH units are built and filled.
 *
 * <p>Built states are always available. Filled states only reach the client when a STASH chart is
 * opened (the noticeboard in Watson's house or the chart in a player-owned house). Must be used on
 * the client thread, outside of any running script.</p>
 */
class StashGameState
{
	/** Draw the chart. Their three arguments carry the filled states the client can't look up. */
	private static final int CHART_OPEN_SCRIPT = 1475;
	private static final int CHART_REDRAW_SCRIPT = 1476;

	private final Client client;
	private int[] chartStates;

	StashGameState(Client client)
	{
		this.client = client;
	}

	boolean isChartScript(int scriptId)
	{
		return scriptId == CHART_OPEN_SCRIPT || scriptId == CHART_REDRAW_SCRIPT;
	}

	void onScriptPreFired(ScriptPreFired event)
	{
		if (!isChartScript(event.getScriptId()) || event.getScriptEvent() == null)
		{
			return;
		}

		// the first argument is the script itself
		final Object[] args = event.getScriptEvent().getArguments();
		if (args != null && args.length >= 4
			&& args[1] instanceof Integer && args[2] instanceof Integer && args[3] instanceof Integer)
		{
			chartStates = new int[]{(Integer) args[1], (Integer) args[2], (Integer) args[3]};
		}
	}

	/** Whether the chart is open and its filled states are known. */
	boolean isChartReadable()
	{
		return chartStates != null && client.getWidget(InterfaceID.HideyHoles.UNIVERSE) != null;
	}

	/** The units the open chart shows as filled. Only valid while {@link #isChartReadable()}. */
	Set<StashUnit> readFilled()
	{
		final Set<StashUnit> filled = EnumSet.noneOf(StashUnit.class);
		for (StashUnit unit : StashUnit.values())
		{
			if (check(unit, chartStates[0], chartStates[1], chartStates[2])[1] == 1)
			{
				filled.add(unit);
			}
		}
		return filled;
	}

	Set<StashUnit> readBuilt()
	{
		final Set<StashUnit> built = EnumSet.noneOf(StashUnit.class);
		for (StashUnit unit : StashUnit.values())
		{
			if (check(unit, 0, 0, 0)[0] == 1)
			{
				built.add(unit);
			}
		}
		return built;
	}

	/** Leaves whether the unit is built, then whether it is filled, on the int stack. */
	private int[] check(StashUnit unit, int states1, int states2, int states3)
	{
		client.runScript(ScriptID.WATSON_STASH_UNIT_CHECK, unit.getObjectId(), states1, states2, states3);
		return client.getIntStack();
	}
}
