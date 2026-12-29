package com.stashtracker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public class StashWorldMapPointTest
{
	private final StashWorldMapPoint point = new StashWorldMapPoint(StashUnit.LIMESTONE_MINE, null);

	@Test
	public void visibleMarkerOnlyHasATooltip()
	{
		point.setDetails("Not built");
		assertEquals("Not built", point.getTooltip());
		assertFalse(point.isJumpOnClick());
	}

	@Test
	public void markerOnTheMapEdgeOnlyHasAClick()
	{
		point.setDetails("Not built");
		point.onEdgeSnap();
		assertTrue(point.isJumpOnClick());
		assertNull(point.getTooltip());

		point.setDetails("Filled");
		assertNull("an update must not bring the tooltip back", point.getTooltip());

		point.onEdgeUnsnap();
		assertFalse(point.isJumpOnClick());
		assertEquals("Filled", point.getTooltip());
	}

	@Test
	public void longItemListsAreSplitIntoLines()
	{
		assertEquals("Equip a pirate bandana, a dragonstone<br>necklace and a magic longbow.",
			StashTrackerPlugin.wrap("Equip a pirate bandana, a dragonstone necklace and a magic longbow."));
		assertEquals("Equip a whip.", StashTrackerPlugin.wrap("Equip a whip."));
	}
}
