package com.stashtracker;

import com.google.inject.Provides;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javax.inject.Inject;
import javax.swing.SwingUtilities;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameObjectSpawned;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.ScriptPostFired;
import net.runelite.api.events.ScriptPreFired;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.game.ItemVariationMapping;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.ui.overlay.worldmap.WorldMapPoint;
import net.runelite.client.ui.overlay.worldmap.WorldMapPointManager;
import net.runelite.client.util.ImageUtil;
import net.runelite.client.util.Text;

@Slf4j
@PluginDescriptor(
	name = "STASH Tracker",
	description = "Track which STASH units you have built and filled, grouped by clue tier",
	tags = {"clue", "stash", "treasure", "trail", "emote"}
)
public class StashTrackerPlugin extends Plugin
{
	/** How long after interacting with a STASH object we attribute a chat message to it. */
	private static final long INTERACTION_WINDOW_MS = 5000L;
	/** Fallback radius (tiles) for attributing a chat message to a STASH by player location. */
	private static final int PROXIMITY_TILES = 5;

	@Inject
	private Client client;

	@Inject
	private StashTrackerConfig config;

	@Inject
	private ConfigManager configManager;

	@Inject
	private ClientToolbar clientToolbar;

	@Inject
	private ClientThread clientThread;

	@Inject
	private OverlayManager overlayManager;

	@Inject
	private StashItemOverlay stashItemOverlay;

	@Inject
	private WorldMapPointManager worldMapPointManager;

	private StashTrackerPanel panel;
	private NavigationButton navButton;

	/** Needed item id -> tier colour for its marker. Membership doubles as the "highlight?" set. */
	private volatile Map<Integer, Color> neededItemColors = Collections.emptyMap();
	private final Map<StashUnit, WorldMapPoint> worldMapPoints = new EnumMap<>(StashUnit.class);
	/** Set when built states may have changed; they are checked once on the next game tick. */
	private volatile boolean needsBuiltCheck;
	private StashGameState gameState;
	/** Per-tier world map markers: solid disc = unfilled (to do), faded = filled (done). */
	private final Map<StashTier, BufferedImage> unfilledMarkers = new EnumMap<>(StashTier.class);
	private final Map<StashTier, BufferedImage> filledMarkers = new EnumMap<>(StashTier.class);

	/** Per-account state. Mutated on the client thread and the Swing EDT, so guarded by this lock. */
	private final Object lock = new Object();
	private final Set<StashUnit> built = EnumSet.noneOf(StashUnit.class);
	private final Set<StashUnit> filled = EnumSet.noneOf(StashUnit.class);

	private long accountHash = -1L;

	private StashUnit pendingStash;
	private long pendingStashTime;

	@Provides
	StashTrackerConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(StashTrackerConfig.class);
	}

	@Override
	protected void startUp()
	{
		for (StashTier tier : StashTier.values())
		{
			unfilledMarkers.put(tier, createMarker(tier.getColor(), false));
			filledMarkers.put(tier, createMarker(tier.getColor(), true));
		}

		gameState = new StashGameState(client);
		panel = new StashTrackerPanel(this, config);

		final BufferedImage icon = ImageUtil.loadImageResource(StashTrackerPlugin.class, "icon.png");
		navButton = NavigationButton.builder()
			.tooltip("STASH Tracker")
			.icon(icon)
			.priority(7)
			.panel(panel)
			.build();
		clientToolbar.addNavigation(navButton);
		overlayManager.add(stashItemOverlay);

		if (client.getGameState() == GameState.LOGGED_IN)
		{
			syncAccount();
		}
		else
		{
			refresh();
		}
	}

	@Override
	protected void shutDown()
	{
		clientToolbar.removeNavigation(navButton);
		overlayManager.remove(stashItemOverlay);
		clearWorldMapPoints();
		navButton = null;
		panel = null;
		neededItemColors = Collections.emptyMap();
		synchronized (lock)
		{
			built.clear();
			filled.clear();
			accountHash = -1L;
			pendingStash = null;
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		if (event.getGameState() == GameState.LOGGED_IN)
		{
			syncAccount();
		}
	}

	/** Reloads stored state when the logged-in account changes. */
	private void syncAccount()
	{
		final long hash = client.getAccountHash();
		synchronized (lock)
		{
			if (hash == accountHash)
			{
				return;
			}
			accountHash = hash;
			built.clear();
			filled.clear();
			built.addAll(loadSet("built"));
			filled.addAll(loadSet("filled"));
		}
		needsBuiltCheck = true;
		refresh();
	}

	/**
	 * The object of a STASH unit also spawns when the unit isn't built, so it's only a hint that the
	 * game should be asked again.
	 */
	@Subscribe
	public void onGameObjectSpawned(GameObjectSpawned event)
	{
		if (StashUnit.forObjectId(event.getGameObject().getId()) != null)
		{
			// A single teleport spawns a whole scene of objects at once, so check once per tick.
			needsBuiltCheck = true;
		}
	}

	@Subscribe
	public void onGameTick(GameTick tick)
	{
		if (needsBuiltCheck && config.autoDetect())
		{
			needsBuiltCheck = false;
			final Set<StashUnit> nowBuilt = gameState.readBuilt();
			synchronized (lock)
			{
				nowBuilt.addAll(filled); // a filled unit is necessarily built
			}
			replaceState(nowBuilt, null);
		}
	}

	@Subscribe
	public void onScriptPreFired(ScriptPreFired event)
	{
		gameState.onScriptPreFired(event);
	}

	/** Opening a STASH chart is the only time the game tells the client which units are filled. */
	@Subscribe
	public void onScriptPostFired(ScriptPostFired event)
	{
		if (gameState.isChartScript(event.getScriptId()) && config.autoDetect())
		{
			// scripts can't be run from within a script event
			clientThread.invokeLater(this::readChart);
		}
	}

	private void readChart()
	{
		if (!gameState.isChartReadable())
		{
			return;
		}

		final Set<StashUnit> nowFilled = gameState.readFilled();
		synchronized (lock)
		{
			// The game never ticks this unit on the chart, so keep what is known about it.
			if (filled.contains(StashUnit.BRITTLE_ISLE))
			{
				nowFilled.add(StashUnit.BRITTLE_ISLE);
			}
		}
		final Set<StashUnit> nowBuilt = gameState.readBuilt();
		nowBuilt.addAll(nowFilled);
		log.debug("STASH chart read: {} built, {} filled", nowBuilt.size(), nowFilled.size());
		replaceState(nowBuilt, nowFilled);
	}

	/** Stores new states if they differ; a null filled set leaves the filled states alone. */
	private void replaceState(Set<StashUnit> nowBuilt, Set<StashUnit> nowFilled)
	{
		synchronized (lock)
		{
			if (built.equals(nowBuilt) && (nowFilled == null || filled.equals(nowFilled)))
			{
				return;
			}
			built.clear();
			built.addAll(nowBuilt);
			if (nowFilled != null)
			{
				filled.clear();
				filled.addAll(nowFilled);
			}
		}
		saveSet("built", built);
		saveSet("filled", filled);
		refresh();
	}

	/** Remember which built STASH the player just interacted with, to attribute the next message. */
	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked event)
	{
		if (!config.autoDetect())
		{
			return;
		}

		final StashUnit unit = StashUnit.forObjectId(event.getId());
		if (unit != null)
		{
			pendingStash = unit;
			pendingStashTime = System.currentTimeMillis();
		}
	}

	@Subscribe
	public void onChatMessage(ChatMessage event)
	{
		if (!config.autoDetect())
		{
			return;
		}

		final ChatMessageType type = event.getType();
		if (type != ChatMessageType.GAMEMESSAGE && type != ChatMessageType.SPAM && type != ChatMessageType.MESBOX)
		{
			return;
		}

		final String message = Text.removeTags(event.getMessage()).toLowerCase();
		if (!message.contains("stash"))
		{
			return;
		}

		// Decide what happened. Messages are matched loosely so wording tweaks don't break detection.
		final Boolean fill;     // true = now filled, false = now empty, null = no fill change
		final Boolean isBuilt;  // true = now built, false = now removed, null = no build change
		if (message.contains("deposit") || message.contains("store") || message.contains("fill"))
		{
			fill = Boolean.TRUE;
			isBuilt = Boolean.TRUE;
		}
		else if (message.contains("withdraw") || message.contains("take") || message.contains("took")
			|| message.contains("retrieve") || message.contains("empt"))
		{
			fill = Boolean.FALSE;
			isBuilt = Boolean.TRUE;
		}
		else if (message.contains("remove") || message.contains("dismantle"))
		{
			fill = Boolean.FALSE;
			isBuilt = Boolean.FALSE;
		}
		else if (message.contains("build") || message.contains("construct"))
		{
			fill = null;
			isBuilt = Boolean.TRUE;
		}
		else
		{
			return;
		}

		final StashUnit unit = resolveStash();
		if (unit == null)
		{
			return;
		}

		boolean changed = false;
		synchronized (lock)
		{
			if (isBuilt != null)
			{
				changed |= isBuilt ? built.add(unit) : built.remove(unit);
			}
			if (fill != null)
			{
				changed |= fill ? filled.add(unit) : filled.remove(unit);
			}
		}

		if (changed)
		{
			saveSet("built", built);
			saveSet("filled", filled);
			refresh();
		}
		pendingStash = null;
	}

	/**
	 * Attribute an action to a STASH unit: prefer the one the player just clicked, otherwise the
	 * closest one to the player (covers instances where the object click already identified it).
	 */
	private StashUnit resolveStash()
	{
		if (pendingStash != null && System.currentTimeMillis() - pendingStashTime <= INTERACTION_WINDOW_MS)
		{
			return pendingStash;
		}

		final WorldPoint location = client.getLocalPlayer() != null
			? client.getLocalPlayer().getWorldLocation()
			: null;
		return StashUnit.nearest(location, PROXIMITY_TILES);
	}

	/** Called by the panel when the user manually toggles a unit's filled state. */
	public void toggleFilledManually(StashUnit unit)
	{
		if (!config.allowManualToggle())
		{
			return;
		}

		synchronized (lock)
		{
			if (!filled.remove(unit))
			{
				filled.add(unit);
				built.add(unit); // a filled unit is necessarily built
			}
		}
		saveSet("built", built);
		saveSet("filled", filled);
		refresh();
	}

	/** Resets all tracked state for the current account. */
	public void resetCurrentAccount()
	{
		synchronized (lock)
		{
			built.clear();
			filled.clear();
		}
		saveSet("built", built);
		saveSet("filled", filled);
		refresh();
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		if (StashTrackerConfig.GROUP.equals(event.getGroup()))
		{
			refresh();
		}
	}

	/** Recomputes derived state (needed items, world map, panel) from the current built/filled sets. */
	private void refresh()
	{
		final Set<StashUnit> builtCopy;
		final Set<StashUnit> filledCopy;
		synchronized (lock)
		{
			builtCopy = built.isEmpty() ? EnumSet.noneOf(StashUnit.class) : EnumSet.copyOf(built);
			filledCopy = filled.isEmpty() ? EnumSet.noneOf(StashUnit.class) : EnumSet.copyOf(filled);
		}

		neededItemColors = computeNeededItemColors(filledCopy);

		final StashTrackerPanel p = panel;
		if (p != null)
		{
			SwingUtilities.invokeLater(() -> p.update(builtCopy, filledCopy));
		}

		clientThread.invokeLater(() -> updateWorldMap(builtCopy, filledCopy));
	}

	/** The tier colour to draw an item's marker in, or null if it isn't owed to any unfilled STASH. */
	Color neededItemColor(int itemId)
	{
		return neededItemColors.get(itemId);
	}

	private Map<Integer, Color> computeNeededItemColors(Set<StashUnit> filledUnits)
	{
		final Map<Integer, Color> colors = new HashMap<>();
		for (StashUnit unit : StashUnit.values())
		{
			if (filledUnits.contains(unit))
			{
				continue;
			}
			final StashRequirements.Requirement req = StashRequirements.get(unit);
			if (req == null)
			{
				continue;
			}
			final Color color = unit.getTier().getColor();
			for (int id : req.getItemIds())
			{
				// first (lowest-tier) STASH needing an item wins its colour
				colors.putIfAbsent(id, color);
				// also match charged / degraded / trimmed variants of the canonical item
				for (int variant : ItemVariationMapping.getVariations(ItemVariationMapping.map(id)))
				{
					colors.putIfAbsent(variant, color);
				}
			}
		}
		return colors;
	}

	/**
	 * Updates the world map markers in place: existing points just have their image/tooltip changed
	 * (a cheap field set), and points are only added to / removed from the manager when their
	 * visibility actually changes. This avoids destroying and recreating all ~119 points — and the
	 * allocation churn that came with it — every time built/filled state changes.
	 */
	private void updateWorldMap(Set<StashUnit> builtUnits, Set<StashUnit> filledUnits)
	{
		if (!config.showWorldMapMarkers())
		{
			clearWorldMapPoints();
			return;
		}

		final boolean onlyUnfilled = config.worldMapOnlyUnfilled();
		for (StashUnit unit : StashUnit.values())
		{
			final boolean isFilled = filledUnits.contains(unit);
			final boolean isBuilt = builtUnits.contains(unit);
			final boolean shouldShow = !(onlyUnfilled && isFilled);

			WorldMapPoint point = worldMapPoints.get(unit);
			if (!shouldShow)
			{
				if (point != null)
				{
					worldMapPointManager.remove(point);
					worldMapPoints.remove(unit);
				}
				continue;
			}

			final BufferedImage image = (isFilled ? filledMarkers : unfilledMarkers).get(unit.getTier());
			if (point == null)
			{
				point = new WorldMapPoint(unit.getWorldPoints()[0], image);
				point.setName(unit.getDisplayName());
				point.setSnapToEdge(true);
				point.setJumpOnClick(true);
				point.setTooltip(mapTooltip(unit, isFilled, isBuilt));
				worldMapPointManager.add(point);
				worldMapPoints.put(unit, point);
			}
			else
			{
				point.setImage(image);
				point.setTooltip(mapTooltip(unit, isFilled, isBuilt));
			}
		}
	}

	private void clearWorldMapPoints()
	{
		for (WorldMapPoint point : worldMapPoints.values())
		{
			worldMapPointManager.remove(point);
		}
		worldMapPoints.clear();
	}

	private static String mapTooltip(StashUnit unit, boolean isFilled, boolean isBuilt)
	{
		final String status = isFilled ? "Filled" : (isBuilt ? "Built, empty" : "Not built");
		final StashRequirements.Requirement req = StashRequirements.get(unit);
		final String items = req != null ? " | " + req.getDescription() : "";
		return unit.getDisplayName() + " (" + unit.getTier().getDisplayName() + ") - " + status + items;
	}

	/**
	 * A round world map marker in the given tier colour. Unfilled STASHes get a solid, prominent
	 * disc (still to do); filled ones get a faded disc (done) so completed markers recede.
	 */
	private static BufferedImage createMarker(Color color, boolean filled)
	{
		final BufferedImage image = new BufferedImage(12, 12, BufferedImage.TYPE_INT_ARGB);
		final Graphics2D g = image.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		final Color fill = filled
			? new Color(color.getRed(), color.getGreen(), color.getBlue(), 60)
			: color;
		g.setColor(fill);
		g.fillOval(1, 1, 9, 9);
		g.setColor(new Color(0, 0, 0, filled ? 70 : 210));
		g.drawOval(1, 1, 9, 9);
		g.dispose();
		return image;
	}

	// ---- persistence (per-account, comma-separated enum names) ----

	private String key(String prefix)
	{
		return prefix + "." + accountHash;
	}

	private void saveSet(String prefix, Set<StashUnit> set)
	{
		if (accountHash == -1L)
		{
			return;
		}

		final String csv;
		synchronized (lock)
		{
			csv = set.stream().map(Enum::name).collect(Collectors.joining(","));
		}

		if (csv.isEmpty())
		{
			configManager.unsetConfiguration(StashTrackerConfig.GROUP, key(prefix));
		}
		else
		{
			configManager.setConfiguration(StashTrackerConfig.GROUP, key(prefix), csv);
		}
	}

	private Set<StashUnit> loadSet(String prefix)
	{
		final Set<StashUnit> result = EnumSet.noneOf(StashUnit.class);
		if (accountHash == -1L)
		{
			return result;
		}

		final String csv = configManager.getConfiguration(StashTrackerConfig.GROUP, key(prefix));
		if (csv == null || csv.isEmpty())
		{
			return result;
		}

		Arrays.stream(csv.split(","))
			.map(String::trim)
			.filter(s -> !s.isEmpty())
			.forEach(name ->
			{
				try
				{
					result.add(StashUnit.valueOf(name));
				}
				catch (IllegalArgumentException ex)
				{
					// stored name no longer exists (renamed enum constant); ignore
					log.debug("Ignoring unknown stored STASH unit: {}", name);
				}
			});
		return result;
	}
}
