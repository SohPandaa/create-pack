package dev.pandaa.dhleakfix.mixin;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.core.sql.repo.AbstractDhRepo", remap = false)
public abstract class AbstractDhRepoMixin {

    @Unique
    private static final Logger dhleakfix$LOGGER = LoggerFactory.getLogger("dhleakfix");

    /** Consecutive connection failures before a database is paused. */
    @Unique
    private static final int dhleakfix$FAILURE_LIMIT = 3;

    /** How long a failing database is left alone before one retry is allowed. */
    @Unique
    private static final long dhleakfix$PAUSE_MS = Long.getLong("dhleakfix.pauseMs", 60_000L);

    /** Connection opened by the current thread inside the getConnection lambda, until it returns or fails. */
    @Unique
    private static final ThreadLocal<Connection> dhleakfix$pending = new ThreadLocal<>();

    @Unique
    private int dhleakfix$failures;

    /** While System.currentTimeMillis() is below this, the database is paused. 0 = not paused. */
    @Unique
    private volatile long dhleakfix$pausedUntil;

    @Shadow
    private String getConnectionString() {
        throw new AssertionError();
    }

    // --- 1. Close the connection DH leaks when its setup PRAGMA fails ---

    @Redirect(method = "lambda$getConnection$0", require = 0,
            at = @At(value = "INVOKE", target = "Ljava/sql/DriverManager;getConnection(Ljava/lang/String;)Ljava/sql/Connection;"))
    private Connection dhleakfix$remember(final String url) throws SQLException {
        final Connection connection = DriverManager.getConnection(url);
        dhleakfix$pending.set(connection);
        return connection;
    }

    @Inject(method = "lambda$getConnection$0", at = @At("RETURN"), require = 0)
    private void dhleakfix$success(final CallbackInfoReturnable<Connection> cir) {
        dhleakfix$pending.remove();
        synchronized (this) {
            dhleakfix$failures = 0;
            dhleakfix$pausedUntil = 0L;
        }
    }

    /** Runs in the catch block, just before DH wraps the error in a RuntimeException and rethrows. */
    @Inject(method = "lambda$getConnection$0", require = 0,
            at = @At(value = "NEW", target = "java/lang/RuntimeException"))
    private void dhleakfix$closeOnFailure(final CallbackInfoReturnable<Connection> cir) {
        final Connection connection = dhleakfix$pending.get();
        dhleakfix$pending.remove();
        if (connection != null) {
            try {
                connection.close();
            } catch (final Exception ignored) {
            }
        }
        synchronized (this) {
            dhleakfix$failures++;
            if (dhleakfix$failures >= dhleakfix$FAILURE_LIMIT) {
                final boolean firstPause = dhleakfix$failures == dhleakfix$FAILURE_LIMIT;
                dhleakfix$pausedUntil = System.currentTimeMillis() + dhleakfix$PAUSE_MS;
                if (firstPause) {
                    dhleakfix$LOGGER.warn("Distant Horizons database keeps failing to open, pausing it and retrying once every {}s "
                            + "(one error per failed retry instead of several per second): {}", dhleakfix$PAUSE_MS / 1000, getConnectionString());
                }
            }
        }
    }

    // --- 2. While paused, behave like DH does for a closed repo: no connection, no statement, no log spam ---

    @Unique
    private boolean dhleakfix$isPaused() {
        final long until = dhleakfix$pausedUntil;
        if (until == 0L) {
            return false;
        }
        synchronized (this) {
            if (System.currentTimeMillis() < dhleakfix$pausedUntil) {
                return true;
            }
            // Pause over: let exactly one attempt through; if it fails, closeOnFailure pauses again.
            dhleakfix$pausedUntil = System.currentTimeMillis() + dhleakfix$PAUSE_MS;
            return false;
        }
    }

    // getConnection() itself is left alone: these two are its only per-query callers (DatabaseUpdater only uses it
    // once when the DB opens), and checking the pause in both layers could let one call through and block the other.

    @Inject(method = "queryDictionary(Ljava/lang/String;)Ljava/util/List;", at = @At("HEAD"), cancellable = true, require = 0)
    private void dhleakfix$pausedQuery(final CallbackInfoReturnable<List<Map<String, Object>>> cir) {
        if (dhleakfix$isPaused()) {
            cir.setReturnValue(new ArrayList<>());
        }
    }

    @Inject(method = "createPreparedStatement(Ljava/lang/String;)Ljava/sql/PreparedStatement;", at = @At("HEAD"),
            cancellable = true, require = 0)
    private void dhleakfix$pausedStatement(final CallbackInfoReturnable<PreparedStatement> cir) {
        if (dhleakfix$isPaused()) {
            cir.setReturnValue(null);
        }
    }
}
