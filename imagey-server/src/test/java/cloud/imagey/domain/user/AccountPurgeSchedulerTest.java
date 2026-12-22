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

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

// The schedule of the sweep that removes deleted accounts (ADR 0024), without a container.
public class AccountPurgeSchedulerTest {

    @Test
    @DisplayName("The sweep runs at startup and keeps going when a run fails; the shutdown stops it")
    void sweepsAndSurvivesFailures() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        AccountPurgeService service = new AccountPurgeService() {
            @Override
            public int purgeDue() {
                if (runs.incrementAndGet() == 1) {
                    throw new IllegalStateException("first run fails");
                }
                return 0;
            }
        };
        AccountPurgeScheduler scheduler = new AccountPurgeScheduler();
        set(scheduler, "purgeService", service);
        set(scheduler, "sweepInterval", "PT0.05S");

        scheduler.onStartup(new Object());
        long deadline = System.currentTimeMillis() + 5000;
        while (runs.get() < 3 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        scheduler.shutdown();

        assertThat(runs.get()).isGreaterThanOrEqualTo(3);
    }

    @Test
    @DisplayName("The contacts of a leaving account are told by a push of type account-deletion")
    void pushType() {
        assertThat(new cloud.imagey.domain.push.AccountDeletionPayload().type()).isEqualTo("account-deletion");
    }

    @Test
    @DisplayName("A scheduler that never started can be shut down")
    void shutdownWithoutStart() {
        new AccountPurgeScheduler().shutdown();
    }

    private static void set(Object target, String field, Object value) throws ReflectiveOperationException {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
