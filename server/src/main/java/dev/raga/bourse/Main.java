package dev.raga.bourse;

import dev.raga.bourse.bots.BotFleet;
import dev.raga.bourse.db.Ledger;
import dev.raga.bourse.engine.EngineProcess;
import dev.raga.bourse.http.ApiServer;

import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class Main {
    private static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? def : v;
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(env("PORT", "8080"));
        String db = env("BOURSE_DB", "bourse.db");
        Path sql = Path.of(env("BOURSE_SQL", "../sql"));
        Path web = Path.of(env("BOURSE_WEB", "web"));
        String enginePath = env("BOURSE_ENGINE", "../engine/build/bourse-engine");
        boolean bots = !"off".equals(env("BOURSE_BOTS", "on"));
        long botMs = Long.parseLong(env("BOURSE_BOT_MS", "450"));

        Ledger ledger = new Ledger(db, sql);
        EngineProcess engine = new EngineProcess(enginePath);
        Exchange ex = new Exchange(ledger, engine);
        System.out.printf("[bourse] ledger %s, engine %s, %d open orders replayed%n", db, enginePath,
                ex.replayedOnStart());

        ApiServer api = new ApiServer(ex, web, port);
        api.start();
        System.out.printf("[bourse] listening on :%d%n", api.port());

        BotFleet fleet = new BotFleet(ex, System.nanoTime());
        if (bots) fleet.start(botMs);

        ScheduledExecutorService upkeep = Executors.newSingleThreadScheduledExecutor();
        upkeep.scheduleAtFixedRate(() -> {
            try {
                ledger.pruneEngineLog(20_000);
                ledger.pruneHistory(6, 30);
            } catch (Exception e) {
                System.err.println("[upkeep] " + e);
            }
        }, 1, 5, TimeUnit.MINUTES);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            fleet.close();
            upkeep.shutdownNow();
            api.stop();
            ex.close();
            try { ledger.close(); } catch (Exception ignored) { }
            System.out.println("[bourse] stopped");
        }));
    }
}
