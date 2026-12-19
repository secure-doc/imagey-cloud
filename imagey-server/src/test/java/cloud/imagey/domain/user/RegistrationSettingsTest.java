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

import static cloud.imagey.domain.user.RegistrationMode.CLOSED;
import static cloud.imagey.domain.user.RegistrationMode.INVITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;

import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class RegistrationSettingsTest {

    @Test
    @DisplayName("Without configuration the mode is invite: the default of the annotation")
    void defaultIsInvite() throws ReflectiveOperationException {
        String annotationDefault = RegistrationSettings.class.getDeclaredField("configuredMode")
            .getAnnotation(ConfigProperty.class).defaultValue();
        RegistrationSettings unconfigured = withConfiguredMode(annotationDefault);

        assertThat(unconfigured.mode()).isEqualTo(INVITE);
        assertThat(unconfigured.allowsSelfRegistration()).isFalse();
        assertThat(unconfigured.allowsInvitations()).isTrue();
    }

    @Test
    @DisplayName("The value is read in any letter case")
    void anyLetterCase() throws ReflectiveOperationException {
        assertThat(withConfiguredMode("Closed").mode()).isEqualTo(CLOSED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"maybe", "", "open,closed"})
    @DisplayName("An invalid value stops the server at startup")
    void invalidValue(String value) {
        assertThatThrownBy(() -> withConfiguredMode(value))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("registration.mode");
    }

    @Test
    @DisplayName("The start of the application takes the parsed mode")
    void validatedAtStartup() {
        RegistrationSettings settings = new RegistrationSettings(CLOSED);

        settings.validateAtStartup(new Object());

        assertThat(settings.mode()).isEqualTo(CLOSED);
    }

    // What the container does: inject the configured text, then run @PostConstruct.
    private static RegistrationSettings withConfiguredMode(String value) throws ReflectiveOperationException {
        RegistrationSettings settings = new RegistrationSettings();
        Field field = RegistrationSettings.class.getDeclaredField("configuredMode");
        field.setAccessible(true);
        field.set(settings, value);
        settings.parse();
        return settings;
    }
}
