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
package cloud.imagey.application.authentication;

import static cloud.imagey.domain.token.TokenService.ONE_HOUR;
import static jakarta.servlet.http.HttpServletResponse.SC_FORBIDDEN;
import static java.net.URLEncoder.encode;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebFilter;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cloud.imagey.domain.mail.Email;
import cloud.imagey.domain.token.DecodedToken;
import cloud.imagey.domain.token.Token;
import cloud.imagey.domain.token.TokenService;
import cloud.imagey.domain.token.TokenService.TokenType;
import cloud.imagey.domain.user.RegistrationSettings;
import cloud.imagey.domain.user.User;
import cloud.imagey.domain.user.UserId;
import cloud.imagey.domain.user.UserMappingService;
import cloud.imagey.domain.user.UserService;

@ApplicationScoped
@WebFilter(urlPatterns = "/registrations/*")
public class RegistrationFilter extends HttpFilter {

    private static final Logger LOG = LogManager.getLogger(RegistrationFilter.class);
    @Inject
    private TokenService tokenService;
    @Inject
    private UserService userService;
    @Inject
    private RegistrationSettings registrationSettings;
    @Inject
    private UserMappingService userMappingService;

    @Override
    public void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!registrationSettings.allowsSelfRegistration()) {
            LOG.warn("Self-registration is off");
            // The link comes from a mail: show a page of the app, not the container's error page.
            response.sendRedirect("/join#error=registration-closed");
            return;
        }
        LOG.info("Registration started");
        Token registrationToken = extractToken(request.getRequestURI());
        Optional<DecodedToken> decoded = tokenService.decode(registrationToken);
        if (decoded.isEmpty() || !decoded.get().isOfType(TokenType.REGISTRATION)) {
            LOG.warn("Invalid registration token");
            response.sendError(SC_FORBIDDEN);
            return;
        }
        Email email = new Email(decoded.get().jwt().getSubject());
        UserId userId = userMappingService.registerUser(email);
        User user = new User(userId);
        userService.create(user);
        Token authenticationToken = tokenService.generateAuthenticationToken(user, ONE_HOUR);
        response.setHeader("Set-Cookie", tokenService.sessionAuthenticationCookie(authenticationToken));
        response.sendRedirect("/?email=" + encode(email.address(), UTF_8) + "&userId=" + userId.id());
        LOG.info("User registered");
    }

    private Token extractToken(String requestUri) {
        String registrationPart = "/registrations/";
        return new Token(requestUri.substring(requestUri.indexOf(registrationPart) + registrationPart.length()));
    }
}
