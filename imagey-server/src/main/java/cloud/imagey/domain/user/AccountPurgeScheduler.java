/*
 * This file is part of Imagey.
 *
 * Imagey is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Imagey is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Imagey.  If not, see <http://www.gnu.org/licenses/>.
 */
package cloud.imagey.domain.user;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Starts the sweep that purges the accounts whose grace period is over (ADR 0024): once at startup,
 * then every {@code account.deletion.sweep-interval}.
 */
@ApplicationScoped
public class AccountPurgeScheduler {

    private static final Logger LOG = LogManager.getLogger(AccountPurgeScheduler.class);

    @Inject
    private AccountPurgeService purgeService;
    @Inject
    @ConfigProperty(name = "account.deletion.sweep-interval", defaultValue = "PT1H")
    private String sweepInterval;

    private ScheduledExecutorService executor;

    // The bean is created lazily, so the start of the application creates it through this observer.
    void onStartup(@Observes @Initialized(ApplicationScoped.class) Object event) {
        Duration interval = Duration.parse(sweepInterval);
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "account-purge");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::sweep, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    void sweep() {
        try {
            purgeService.purgeDue();
        } catch (RuntimeException e) {
            // A failing sweep must not stop the schedule.
            LOG.error("Sweep of the deleted accounts failed", e);
        }
    }

    @PreDestroy
    void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }
}
