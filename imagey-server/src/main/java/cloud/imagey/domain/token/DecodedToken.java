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
package cloud.imagey.domain.token;

import java.text.ParseException;
import java.time.Instant;
import java.util.Optional;

import com.nimbusds.jwt.JWTClaimsSet;

import cloud.imagey.domain.token.TokenService.TokenType;
import cloud.imagey.domain.user.DeviceId;

public record DecodedToken(JWTClaimsSet jwt) {

    /** The token's declared {@link TokenType}, or empty if it carries no / an unknown type claim. */
    public Optional<TokenType> type() {
        try {
            return Optional.ofNullable(jwt.getStringClaim(TokenService.TYPE_CLAIM)).map(TokenType::valueOf);
        } catch (ParseException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** Whether this token is of the expected {@link TokenType}. */
    public boolean isOfType(TokenType expected) {
        return type().filter(expected::equals).isPresent();
    }

    /**
     * The device this session is bound to (ADR 0018), or empty for a session that comes from an
     * emailed link. A missing or non-string claim counts as unbound.
     */
    public Optional<DeviceId> device() {
        try {
            return Optional.ofNullable(jwt.getStringClaim(TokenService.DEVICE_CLAIM)).map(DeviceId::new);
        } catch (ParseException e) {
            return Optional.empty();
        }
    }

    /**
     * Whether this token carries a {@code true} {@link TokenService#TRUSTED_CLAIM} - i.e. it backs a
     * "keep me logged in" session. Missing or non-boolean claim counts as not trusted.
     */
    public boolean isTrusted() {
        try {
            return Boolean.TRUE.equals(jwt.getBooleanClaim(TokenService.TRUSTED_CLAIM));
        } catch (ParseException e) {
            return false;
        }
    }

    /** When a device challenge was last answered for this session (ADR 0024), if ever. */
    public Optional<Instant> authTime() {
        try {
            return Optional.ofNullable(jwt.getLongClaim(TokenService.AUTH_TIME_CLAIM)).map(Instant::ofEpochMilli);
        } catch (ParseException e) {
            return Optional.empty();
        }
    }

    /** The home domain of a guest session (ADR 0013 A4), empty for a local session. */
    public Optional<String> guestDomain() {
        try {
            return Optional.ofNullable(jwt.getStringClaim(TokenService.GUEST_CLAIM));
        } catch (ParseException e) {
            return Optional.empty();
        }
    }

    public boolean isGuest() {
        return guestDomain().isPresent();
    }
}
