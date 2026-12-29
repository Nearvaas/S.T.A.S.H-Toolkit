package com.stashtracker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import java.lang.reflect.Proxy;
import java.util.EnumSet;
import java.util.Set;
import net.runelite.api.Client;
import net.runelite.api.ScriptEvent;
import net.runelite.api.ScriptID;
import net.runelite.api.events.ScriptPreFired;
import net.runelite.api.widgets.Widget;
import org.junit.Test;

public class StashGameStateTest
{
	private final Set<StashUnit> built = EnumSet.of(StashUnit.LIMESTONE_MINE, StashUnit.MUDSKIPPER_POINT);
	private final Set<StashUnit> filled = EnumSet.of(StashUnit.MUDSKIPPER_POINT);
	private boolean chartOpen;
	private final StashGameState state = new StashGameState(client());

	@Test
	public void builtStatesNeedNoChart()
	{
		assertEquals(built, state.readBuilt());
	}

	@Test
	public void chartIsUnreadableUntilItIsOpen()
	{
		assertFalse(state.isChartReadable());
		state.onScriptPreFired(event(1475, 1475, 11, 22, 33));
		assertFalse("the chart was closed again", state.isChartReadable());
		chartOpen = true;
		assertTrue(state.isChartReadable());
	}

	@Test
	public void unexpectedScriptsAndArgumentsAreIgnored()
	{
		chartOpen = true;
		state.onScriptPreFired(event(1479, 1479, 11, 22, 33));
		state.onScriptPreFired(event(1475, 1475, 11));
		state.onScriptPreFired(event(1475, 1475, "a", 22, 33));
		state.onScriptPreFired(new ScriptPreFired(1475));
		assertFalse(state.isChartReadable());
	}

	@Test
	public void filledStatesComeFromTheChartArguments()
	{
		chartOpen = true;
		state.onScriptPreFired(event(1476, 1476, 11, 22, 33));
		assertEquals(filled, state.readFilled());
	}

	private static ScriptPreFired event(int script, Object... arguments)
	{
		final ScriptPreFired event = new ScriptPreFired(script);
		event.setScriptEvent((ScriptEvent) Proxy.newProxyInstance(StashGameStateTest.class.getClassLoader(),
			new Class<?>[]{ScriptEvent.class}, (proxy, method, args) ->
				"getArguments".equals(method.getName()) ? arguments : null));
		return event;
	}

	/** Answers the game's own check; units only count as filled when the chart's arguments are passed on. */
	private Client client()
	{
		final int[] stack = new int[2];
		final Object widget = Proxy.newProxyInstance(getClass().getClassLoader(),
			new Class<?>[]{Widget.class}, (proxy, method, args) -> null);
		return (Client) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Client.class},
			(proxy, method, args) ->
			{
				switch (method.getName())
				{
					case "getWidget":
						return chartOpen ? widget : null;
					case "runScript":
						final Object[] call = (Object[]) args[0];
						assertEquals(ScriptID.WATSON_STASH_UNIT_CHECK, call[0]);
						final StashUnit unit = StashUnit.forObjectId((Integer) call[1]);
						final boolean chart = call[2].equals(11) && call[3].equals(22) && call[4].equals(33);
						stack[0] = built.contains(unit) ? 1 : 0;
						stack[1] = chart && filled.contains(unit) ? 1 : 0;
						return null;
					case "getIntStack":
						return stack;
					default:
						throw new UnsupportedOperationException(method.getName());
				}
			});
	}
}
