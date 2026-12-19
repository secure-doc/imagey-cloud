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

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Registration settings: {@code registration.mode} is {@code open}, {@code invite} (the default) or
 * {@code closed}, see {@link RegistrationMode}, in any letter case. An unknown value stops the
 * server at startup, it does not silently fall back to the default. The default lives in the
 * annotation, not in the main {@code microprofile-config.properties}, because a value there would
 * compete with the one of the test configuration.
 */
@ApplicationScoped
public class RegistrationSettings {

    @Inject
    @ConfigProperty(name = "registration.mode", defaultValue = "invite")
    private String configuredMode;
    // volatile: a test switches the mode on one thread, the requests read it on others.
    private volatile RegistrationMode mode;

    public RegistrationSettings() {
    }

    public RegistrationSettings(RegistrationMode mode) {
        this.mode = mode;
    }

    @PostConstruct
    void parse() {
        mode = RegistrationMode.parse(configuredMode);
    }

    // The bean is created lazily: touch it when the application starts, so an invalid value stops the server.
    void validateAtStartup(@Observes @Initialized(ApplicationScoped.class) Object event) {
        mode();
    }

    public RegistrationMode mode() {
        return mode;
    }

    /** Test hook: lets a test (or a Pact provider state) switch the mode of the running server. */
    public void useMode(RegistrationMode newMode) {
        this.mode = newMode;
    }

    public boolean allowsSelfRegistration() {
        return mode.allowsSelfRegistration();
    }

    public boolean allowsInvitations() {
        return mode.allowsInvitations();
    }
}
