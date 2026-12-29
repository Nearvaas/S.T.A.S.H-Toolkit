package com.stashtracker;

import java.awt.image.BufferedImage;
import net.runelite.client.ui.overlay.worldmap.WorldMapPoint;

/**
 * A STASH marker with either a tooltip or a "Focus on" click, never both: the Mouse Tooltips plugin
 * shows the click action at the cursor, on top of the marker's own tooltip.
 *
 * <p>Jumping to a marker is only useful while it is pinned to the edge of the map, and that is also
 * when its tooltip would be drawn out of view.</p>
 */
class StashWorldMapPoint extends WorldMapPoint
{
	private String details;

	StashWorldMapPoint(StashUnit unit, BufferedImage image)
	{
		super(unit.getWorldPoints()[0], image);
		setName(unit.getDisplayName());
		setSnapToEdge(true);
	}

	void setDetails(String details)
	{
		this.details = details;
		setTooltip(isJumpOnClick() ? null : details);
	}

	@Override
	public void onEdgeSnap()
	{
		setJumpOnClick(true);
		setTooltip(null);
	}

	@Override
	public void onEdgeUnsnap()
	{
		setJumpOnClick(false);
		setTooltip(details);
	}
}
