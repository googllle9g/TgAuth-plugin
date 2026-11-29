package net.millyland.auth;

import net.millyland.auth.admin.AdminPinService;
import net.millyland.auth.api.TgAuthAPI;
import net.millyland.auth.auth.AuthManager;
import net.millyland.auth.internal.AddonCleanupListener;
import net.millyland.auth.internal.TgAuthApiImpl;
import net.millyland.auth.command.TgAuthCommand;
import net.millyland.auth.command.TgChooseCommand;
import net.millyland.auth.command.TgCodeCommand;
import net.millyland.auth.config.Config;
import net.millyland.auth.hook.FastLoginHook;
import net.millyland.auth.hook.LuckPermsHook;
import net.millyland.auth.lang.Lang;
import net.millyland.auth.listener.PlayerJoinQuitListener;
import net.millyland.auth.listener.PlayerProtectListener;
import net.millyland.auth.listener.UuidMigrationListener;
import net.millyland.auth.storage.Database;
import net.millyland.auth.telegram.TelegramService;
import net.millyland.auth.update.UpdateChecker;
import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;

public class TgAuthPlugin extends JavaPlugin {

    private Config config;
    private Lang lang;
    private Database database;
    private AuthManager authManager;
    private AdminPinService adminPinService;
    private net.millyland.auth.admin.AdminActions adminActions;
    private UpdateChecker updateChecker;
    private FastLoginHook fastLoginHook;
    private LuckPermsHook luckPermsHook;
    private volatile TelegramService telegramService;
    private volatile boolean telegramWanted;
    private final long startedAt = System.currentTimeMillis();
    private net.millyland.auth.proxy.ProxyManager proxyManager;
    private TgAuthApiImpl api;
    private File primaryWorldContainer;

    @Override
    public void onEnable() {
        this.config = new Config(this);
        this.lang = new Lang(this);

        this.database = new Database(this);
        try {
            database.connect();
        } catch (Exception e) {
            getLogger().severe("Could not connect to the database, disabling plugin: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.proxyManager = new net.millyland.auth.proxy.ProxyManager(this);
        this.api = new TgAuthApiImpl(this);
        this.authManager = new AuthManager(this);
        this.adminPinService = new AdminPinService(this);
        this.adminActions = new net.millyland.auth.admin.AdminActions(this);
        this.updateChecker = new UpdateChecker(this);
        this.fastLoginHook = new FastLoginHook(this);
        this.luckPermsHook = new LuckPermsHook(this);

        if (config.botToken() == null || config.botToken().isBlank()
                || config.botToken().equals("PUT_YOUR_BOT_TOKEN_HERE")) {
            if (config.telegramAuthEnabled()) {
                getLogger().severe("Telegram bot token is not configured in config.yml! The plugin will not work until you set telegram.bot-token.");
            } else {
                getLogger().info("No Telegram bot token set: running without the bot (telegram.auth-enabled is false).");
            }
        } else {
            this.telegramWanted = true;
            // Started at the end of the server startup (all addons, and so any ProxyProvider, are enabled by then) and
            // the startup waits a little for the first connection, so the bot is ready when players can join.
            // The first tick is the fallback for a plugin that is enabled later (/reload, a plugin manager).
            getServer().getPluginManager().registerEvents(new org.bukkit.event.Listener() {
                @org.bukkit.event.EventHandler
                public void onServerLoad(org.bukkit.event.server.ServerLoadEvent event) {
                    if (event.getType() != org.bukkit.event.server.ServerLoadEvent.LoadType.STARTUP) return;
                    if (startTelegramOnce()) awaitTelegramFirstAttempt();
                }
            }, this);
            getServer().getScheduler().runTask(this, this::startTelegramOnce);
        }

        getServer().getPluginManager().registerEvents(new PlayerJoinQuitListener(this), this);
        getServer().getPluginManager().registerEvents(new PlayerProtectListener(this), this);
        getServer().getPluginManager().registerEvents(new UuidMigrationListener(this), this);
        getServer().getPluginManager().registerEvents(new AddonCleanupListener(api), this);
        getServer().getServicesManager().register(TgAuthAPI.class, api, this, ServicePriority.Normal);

        this.primaryWorldContainer = Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0).getWorldFolder();
        if (primaryWorldContainer == null) {
            getLogger().warning("No world was loaded at plugin startup - cracked/premium player data migration "
                    + "will not work until the server is restarted with a world present.");
        }

        TgAuthCommand tgAuthCommand = new TgAuthCommand(this);
        getCommand("tgauth").setExecutor(tgAuthCommand);
        getCommand("tgauth").setTabCompleter(tgAuthCommand);
        getCommand("tgcode").setExecutor(new TgCodeCommand(this));
        getCommand("tgchoose").setExecutor(new TgChooseCommand(this));

        if (config.migrateLinkByUsername()) {
            getLogger().info("auth.migrate-link-by-username is enabled - cracked/premium UUID switches for the "
                    + "same username will re-link automatically. This requires FastLogin's own premiumUuid: true "
                    + "AND secondAttemptCracked: true settings to be enabled to work correctly and safely - run "
                    + "/tgauth fastlogin to check them. See config.yml for details.");

            if (config.migrationOverwriteExistingData()) {
                getLogger().info("auth.migration-overwrite-existing-data is enabled (default) - migrations will "
                        + "overwrite any playerdata/advancements/stats already present for the destination UUID. "
                        + "Safe on a fresh server or one where TgAuth/FastLogin were set up from the start. If "
                        + "you added this setup to an ALREADY-RUNNING server with real players who had progress "
                        + "under their own premium UUID before this existed, turn this off in config.yml.");
            }
        }

        updateChecker.start();

        if (!config.telegramAuthEnabled()) {
            // Runs on the first tick, after every plugin had the chance to register its login provider.
            getServer().getScheduler().runTask(this, () -> {
                if (api.providerCount() == 0) {
                    getLogger().severe("telegram.auth-enabled is false but NO login provider is registered. "
                            + "Telegram login is off, so nobody (except players with tgauth.bypass) can log in. "
                            + "Install an addon that adds a login method (for example DiscordTgAuth-addon) or set "
                            + "telegram.auth-enabled back to true.");
                } else {
                    getLogger().info("Telegram login is off; login providers: " + api.providerCount() + ".");
                }
            });
        }

        getLogger().info("TgAuth enabled.");
    }

    private net.millyland.auth.command.AddAuthMethodCommand addMethodCommand;

    /**
     * Registers {@code /add-auth-method} while at least one login provider exists and removes it when the last
     * one is gone. Safe to call from any thread.
     */
    public void refreshAddMethodCommand() {
        if (!Bukkit.isPrimaryThread()) {
            if (isEnabled()) Bukkit.getScheduler().runTask(this, this::refreshAddMethodCommand);
            return;
        }
        boolean want = api.providerCount() > 0 && isEnabled();
        var map = Bukkit.getCommandMap();
        if (want && addMethodCommand == null) {
            addMethodCommand = new net.millyland.auth.command.AddAuthMethodCommand(this);
            map.register("tgauth", addMethodCommand);
        } else if (!want && addMethodCommand != null) {
            addMethodCommand.unregister(map);
            map.getKnownCommands().values().removeIf(c -> c == addMethodCommand);
            addMethodCommand = null;
        } else {
            return;
        }
        syncCommandTree();
    }

    /** Makes the server and the connected clients pick up the added/removed command. */
    private void syncCommandTree() {
        try {
            Bukkit.getServer().getClass().getMethod("syncCommands").invoke(Bukkit.getServer());
        } catch (Throwable ignored) {
            // not available on this server: the command still runs through the Bukkit command map
        }
        for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) p.updateCommands();
    }

    private final java.util.concurrent.atomic.AtomicBoolean telegramStartRequested =
            new java.util.concurrent.atomic.AtomicBoolean();
    private volatile java.util.concurrent.CountDownLatch telegramFirstAttempt;

    /** The first start of the bot (later restarts for a proxy change use {@link #startTelegram()}). */
    private boolean startTelegramOnce() {
        if (!telegramStartRequested.compareAndSet(false, true)) return false;
        startTelegram();
        return true;
    }

    /** Main thread, during the server startup: waits (at most telegram.startup-wait-seconds) for the first connection. */
    private void awaitTelegramFirstAttempt() {
        int wait = config.telegramStartupWaitSeconds();
        java.util.concurrent.CountDownLatch latch = telegramFirstAttempt;
        if (wait <= 0 || latch == null) return;
        try {
            if (!latch.await(wait, java.util.concurrent.TimeUnit.SECONDS)) {
                getLogger().info("The Telegram bot is still connecting after " + wait
                        + " s - the server start continues, the bot will be ready as soon as it connects.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Main thread: resolves the proxy and starts a new bot instance through it. */
    private void startTelegram() {
        if (!isEnabled()) return;
        net.millyland.auth.proxy.ProxyManager.Resolved proxy = proxyManager.resolve();
        net.millyland.auth.proxy.ProxyManager.useCredentialsFor(proxy == null ? null : proxy.proxy());
        if (proxy != null) {
            getLogger().info("The Telegram bot connects through the proxy " + proxy.proxy()
                    + " (from " + (proxy.provider() == null ? "config.yml" : "the addon provider \"" + proxy.source() + "\"") + ").");
        }
        this.telegramProxy = proxy;
        this.telegramService = new TelegramService(this, proxy == null ? null : proxy.proxy());
        startTelegramWithRetry(proxy);
    }

    private volatile net.millyland.auth.proxy.ProxyManager.Resolved telegramProxy;

    /**
     * Re-resolves the proxy (a provider appeared, went away or changed its answer) and reconnects the bot through the
     * new one if it differs from the proxy in use. Safe to call from any thread.
     */
    public void refreshProxy() {
        if (!Bukkit.isPrimaryThread()) {
            if (isEnabled()) Bukkit.getScheduler().runTask(this, this::refreshProxy);
            return;
        }
        if (!telegramWanted || telegramService == null) return; // not started yet: the first start resolves anyway
        net.millyland.auth.proxy.ProxyManager.Resolved now = proxyManager.resolve();
        if (net.millyland.auth.proxy.ProxyManager.same(now, telegramProxy)) return;
        getLogger().info("The proxy changed - reconnecting the Telegram bot"
                + (now == null ? " directly." : " through " + now.proxy() + "."));
        final TelegramService old = telegramService;
        stopTelegram(old, 0);
        startTelegram();
    }

    public net.millyland.auth.proxy.ProxyManager proxies() {
        return proxyManager;
    }

    /** The proxy TgAuth would use right now (null = direct). */
    public net.millyland.auth.proxy.ProxyManager.Resolved activeProxy() {
        return proxyManager.resolve();
    }

    /**
     * Starts the bot off the main thread and keeps retrying (every 30 s) if Telegram can't be
     * reached or rejects the token, logging the real cause instead of just "Error removing old webhook".
     * A proxy provider is told about each failure so it can rotate to another proxy.
     */
    private void startTelegramWithRetry(net.millyland.auth.proxy.ProxyManager.Resolved proxy) {
        final TelegramService service = this.telegramService;
        final java.util.concurrent.CountDownLatch first = new java.util.concurrent.CountDownLatch(1);
        this.telegramFirstAttempt = first;
        // A dedicated DAEMON thread, not a Bukkit async worker: the start can block on the network for a long time
        // and must never keep the server from stopping.
        Thread starter = new Thread(() -> {
            int attempt = 0;
            while (isEnabled() && service == this.telegramService) {
                attempt++;
                try {
                    service.start();
                    first.countDown();
                    if (!isEnabled() || service != this.telegramService) {
                        service.shutdown(); // the plugin was disabled or the proxy switched while we were connecting
                        return;
                    }
                    getLogger().info("Telegram bot started.");
                    return;
                } catch (Throwable e) {
                    first.countDown(); // the first attempt is over (failed): the server start must not wait for retries
                    Throwable root = e;
                    while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                    getLogger().severe("Failed to start Telegram bot (attempt " + attempt + "): " + e.getMessage()
                            + " | cause: " + root.getClass().getSimpleName() + ": " + root.getMessage()
                            + " | Check telegram.bot-token, that api.telegram.org is reachable from this server "
                            + "(firewall/DNS/proxy), and that no other program is polling this bot. Retrying in 30 s.");
                    proxyManager.reportFailure(proxy, e);
                }
                if (service != this.telegramService) return; // a provider switched the proxy in onFailure
                try {
                    // sleep in short steps so a disable or a proxy change is noticed within a second
                    for (int i = 0; i < 30 && isEnabled() && service == this.telegramService; i++) {
                        Thread.sleep(1_000L);
                    }
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }, "TgAuth-telegram-start");
        starter.setDaemon(true);
        starter.start();
    }

    /**
     * Stops a Telegram session on a daemon thread and waits at most {@code waitMillis} for it (0 = do not wait), so a
     * stuck connection can never block the caller or the server shutdown.
     */
    private void stopTelegram(TelegramService service, long waitMillis) {
        if (service == null) return;
        Thread stopper = new Thread(() -> {
            try {
                service.shutdown();
            } catch (Throwable ignored) {
            }
        }, "TgAuth-telegram-stop");
        stopper.setDaemon(true);
        stopper.start();
        if (waitMillis > 0) {
            try {
                stopper.join(waitMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void onDisable() {
        if (addMethodCommand != null) {
            try {
                var map = Bukkit.getCommandMap();
                addMethodCommand.unregister(map);
                map.getKnownCommands().values().removeIf(c -> c == addMethodCommand);
            } catch (Throwable ignored) {
            }
            addMethodCommand = null;
        }
        getServer().getServicesManager().unregisterAll(this);
        if (updateChecker != null) {
            updateChecker.stop();
        }
        // Clearing the field first ends the start/retry thread; the session is stopped with a time limit.
        final TelegramService service = telegramService;
        telegramService = null;
        telegramWanted = false;
        stopTelegram(service, 3_000L);
        net.millyland.auth.proxy.ProxyManager.releaseCredentials();
        if (database != null) {
            database.close();
        }
    }

    public Config cfg() {
        return config;
    }

    public Lang lang() {
        return lang;
    }

    public Database database() {
        return database;
    }

    public AuthManager authManager() {
        return authManager;
    }

    public net.millyland.auth.admin.AdminActions adminActions() {
        return adminActions;
    }

    public AdminPinService adminPin() {
        return adminPinService;
    }

    public UpdateChecker updateChecker() {
        return updateChecker;
    }

    public FastLoginHook fastLoginHook() {
        return fastLoginHook;
    }

    public LuckPermsHook luckPermsHook() {
        return luckPermsHook;
    }

    /** Internal implementation of the public {@link TgAuthAPI}. */
    public TgAuthApiImpl api() {
        return api;
    }

    public TelegramService telegram() {
        return telegramService;
    }

    /** When this plugin was created (server start); the startup wait for addon methods counts from here. */
    public long startedAt() {
        return startedAt;
    }

    public File primaryWorldContainer() {
        return primaryWorldContainer;
    }
}
