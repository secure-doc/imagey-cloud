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

import java.time.Clock;
import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Removes the accounts whose grace period is over (ADR 0024). Every step can be repeated, so a purge
 * that was interrupted is simply finished by the next sweep.
 */
@ApplicationScoped
public class AccountPurgeService {

    private static final Logger LOG = LogManager.getLogger(AccountPurgeService.class);

    @Inject
    private UserRepository userRepository;
    @Inject
    private UserMappingService userMappingService;
    @Inject
    private AccountService accountService;
    @Inject
    private Clock clock;

    /** Purges every account that is due. One failing account does not hold back the others. */
    public int purgeDue() {
        int purged = 0;
        for (User user : userRepository.findDueDeletions(clock.instant())) {
            try {
                purge(user);
                purged++;
            } catch (RuntimeException e) {
                LOG.error("Could not purge an account, will try again with the next sweep", e);
            }
        }
        return purged;
    }

    void purge(User user) {
        Optional<AccountDeletion> deletion = userRepository.findDeletion(user);
        if (deletion.isEmpty()) {
            // Cancelled in the meantime, or finished before an earlier run could remove its index entry.
            userRepository.deletePending(user);
            return;
        }
        LOG.info("Purging an account");
        userRepository.markPurging(user, deletion.get());
        accountService.clearCache();
        userRepository.deleteTree(user);
        userMappingService.deleteIndexEntry(deletion.get().emailIndexKey());
        userRepository.deleteMarker(user);
        userRepository.deletePending(user);
        accountService.clearCache();
    }
}
