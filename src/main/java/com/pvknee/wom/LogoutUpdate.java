package com.pvknee.wom;

import com.pvknee.DevLog;
import com.pvknee.PvKneeConfig;
import com.pvknee.player.PlayerInfo;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.WorldType;
import net.runelite.api.events.GameStateChanged;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.util.Text;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * When the member logs out with "Update Wise Old Man on logout" on, asks Wise Old Man to update the name they were
 * logged in as, so the challenge standings are up to date. Sent on every logout from a normal world after a session of
 * at least a minute, at most once a minute per name, even across restarts. A failed update is tried once more a few
 * seconds later, except when Wise Old Man says too many requests. The limits keep requests to Wise Old Man few: a
 * shorter session gains next to nothing, and its profile was often just updated at login by Wise Old Man's own plugin.
 */
@Singleton
public class LogoutUpdate
{
	private static final HttpUrl PLAYERS_URL = HttpUrl.get("https://api.wiseoldman.net/v2/players");
	private static final String USER_AGENT = "PvKnee-RuneLite-Plugin/1.2";
	/** The shortest time between two updates for the same name, so a quick relog doesn't send twice. */
	private static final Duration MIN_GAP = Duration.ofSeconds(60);
	/** Sessions shorter than this are not sent. */
	private static final Duration MIN_SESSION = Duration.ofSeconds(60);
	private static final Duration RETRY_DELAY = Duration.ofSeconds(5);
	private static final int TOO_MANY_REQUESTS = 429;
	/** Where the time of the last successful update for a name is kept in the plugin's config. */
	private static final String SENT_KEY_PREFIX = "womUpdatedAt_";
	/** Worlds whose progress Wise Old Man doesn't track. */
	private static final Set<WorldType> SKIPPED_WORLDS = EnumSet.of(WorldType.SEASONAL, WorldType.DEADMAN,
		WorldType.TOURNAMENT_WORLD, WorldType.BETA_WORLD, WorldType.FRESH_START_WORLD, WorldType.NOSAVE_MODE);

	private final Client client;
	private final ClientThread clientThread;
	private final EventBus eventBus;
	private final PlayerInfo playerInfo;
	private final OkHttpClient okHttpClient;
	private final PvKneeConfig config;
	private final ConfigManager configManager;
	private final ScheduledExecutorService executor;
	private final DevLog devLog;

	private boolean loggedIn;
	private boolean normalWorld;
	/** When this session started; the plugin's start time if it was turned on while logged in. */
	private Instant sessionStart;
	/** The pending second try after a failed update; null when there is none. */
	private volatile ScheduledFuture<?> retry;

	@Inject
	LogoutUpdate(Client client, ClientThread clientThread, EventBus eventBus, PlayerInfo playerInfo, OkHttpClient okHttpClient,
		PvKneeConfig config, ConfigManager configManager, ScheduledExecutorService executor, DevLog devLog)
	{
		this.client = client;
		this.clientThread = clientThread;
		this.eventBus = eventBus;
		this.playerInfo = playerInfo;
		this.okHttpClient = okHttpClient;
		this.config = config;
		this.configManager = configManager;
		this.executor = executor;
		this.devLog = devLog;
	}

	public void start()
	{
		eventBus.register(this);
		clientThread.invoke(() ->
		{
			if (client.getGameState() == GameState.LOGGED_IN)
			{
				startSession();
			}
		});
	}

	public void stop()
	{
		eventBus.unregister(this);
		loggedIn = false;
		ScheduledFuture<?> pending = retry;
		if (pending != null)
		{
			pending.cancel(false);
			retry = null;
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		if (event.getGameState() == GameState.LOGGED_IN)
		{
			// Loading a new area passes through LOGGED_IN again; only the first after the login screen starts a session.
			if (!loggedIn)
			{
				startSession();
			}
			normalWorld = isNormalWorld();
		}
		else if (event.getGameState() == GameState.LOGIN_SCREEN && loggedIn)
		{
			loggedIn = false;
			if (config.updateWomOnLogout())
			{
				update(playerInfo.lastName());
			}
		}
	}

	private void startSession()
	{
		loggedIn = true;
		sessionStart = Instant.now();
		normalWorld = isNormalWorld();
	}

	private boolean isNormalWorld()
	{
		return client.getWorldType().stream().noneMatch(SKIPPED_WORLDS::contains);
	}

	private void update(String name)
	{
		if (name == null)
		{
			return;
		}

		String player = Text.toJagexName(name);
		if (!normalWorld)
		{
			devLog.log("wom: not a normal world, skipped");
			return;
		}
		if (sessionStart != null && Instant.now().isBefore(sessionStart.plus(MIN_SESSION)))
		{
			devLog.log("wom: {} played less than a minute, skipped", player);
			return;
		}

		String key = SENT_KEY_PREFIX + Text.standardize(player).replace(' ', '_');
		Long last = configManager.getConfiguration(PvKneeConfig.GROUP, key, Long.class);
		if (last != null && Instant.now().isBefore(Instant.ofEpochMilli(last).plus(MIN_GAP)))
		{
			devLog.log("wom: {} was updated less than a minute ago, skipped", player);
			return;
		}
		send(player, key, true);
	}

	/**
	 * Sends the update and, once it succeeds, remembers when under {@code key}. With {@code mayRetry}, a failure other
	 * than too many requests is tried once more after a few seconds.
	 */
	private void send(String player, String key, boolean mayRetry)
	{
		devLog.log("wom: updating {}", player);
		Request request = new Request.Builder()
			.url(PLAYERS_URL.newBuilder().addPathSegment(player).build())
			.header("User-Agent", USER_AGENT)
			.post(RequestBody.create(null, new byte[0]))
			.build();

		okHttpClient.newCall(request).enqueue(new Callback()
		{
			@Override
			public void onFailure(Call call, IOException e)
			{
				devLog.log("wom: update for {} failed, {}", player, e.getMessage(), e);
				retryLater(player, key, mayRetry);
			}

			@Override
			public void onResponse(Call call, Response response)
			{
				response.close();
				if (response.isSuccessful())
				{
					configManager.setConfiguration(PvKneeConfig.GROUP, key, Instant.now().toEpochMilli());
					devLog.log("wom: {} updated", player);
				}
				else if (response.code() == TOO_MANY_REQUESTS)
				{
					devLog.log("wom: update for {} refused, too many requests, not retried", player);
				}
				else
				{
					devLog.log("wom: update for {} failed, response {}", player, response.code());
					retryLater(player, key, mayRetry);
				}
			}
		});
	}

	private void retryLater(String player, String key, boolean mayRetry)
	{
		if (!mayRetry)
		{
			return;
		}
		devLog.log("wom: retrying {} in {} seconds", player, RETRY_DELAY.getSeconds());
		retry = executor.schedule(() ->
		{
			retry = null;
			send(player, key, false);
		}, RETRY_DELAY.toMillis(), TimeUnit.MILLISECONDS);
	}
}
